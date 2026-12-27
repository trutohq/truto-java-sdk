package one.truto.sdk;

import static one.truto.sdk.CountingServer.hangUp;
import static one.truto.sdk.CountingServer.json;
import static one.truto.sdk.UnclearWriteTest.MAY_EXIST;
import static one.truto.sdk.UnclearWriteTest.NEW_KEY;
import static one.truto.sdk.UnclearWriteTest.join;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import one.truto.sdk.CountingServer.Reply;
import one.truto.sdk.UnclearWriteTest.Mode;
import one.truto.sdk.UnclearWriteTest.Send;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/** The caller's own say on what may go out twice, and what the error reports. */
class SafeToRetryTest {
    private static final Map<String, Object> ACME = Collections.singletonMap("name", "Acme");
    private static final Reply OK = json(200, "{\"id\":\"1\"}");
    private static final Reply MARKED = json(400, "{\"message\":\"nope\",\"truto_write_result\":\"unclear\"}");

    private CountingServer server;

    @BeforeEach
    void start() throws IOException {
        server = new CountingServer();
    }

    @AfterEach
    void stop() throws IOException {
        server.close();
    }

    private TrutoClient.Builder client() {
        return TrutoClient.builder().token("t").baseUrl(server.url()).maxRetries(1);
    }

    private static RequestOptions safe(boolean value) {
        return RequestOptions.builder().safeToRetry(value).build();
    }

    private static RequestOptions safeWithKey() {
        return RequestOptions.builder().safeToRetry(true).header("Idempotency-Key", "k1").build();
    }

    private static Object send(TrutoClient c, Mode mode, String method, String path, Object body, RequestOptions o) {
        if (mode == Mode.SYNC) {
            return c.http().send(method, path, null, body, o);
        }
        return join(c.http().sendAsync(method, path, null, body, o));
    }

    private static TrutoException fails(TrutoClient c, Mode mode, String method, String path, Object body,
            RequestOptions o) {
        return assertThrows(TrutoException.class, () -> send(c, mode, method, path, body, o));
    }

    @Test
    void unsetIsNull() {
        assertNull(RequestOptions.none().safeToRetry());
        assertEquals(Boolean.FALSE, safe(false).safeToRetry());
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void trueRepeatsAWriteAfterAnUnclearAnswer(Mode mode) {
        for (Reply first : new Reply[] {json(502, "{}"), hangUp(), MARKED}) {
            RequestOptions o = RequestOptions.builder().safeToRetry(true).retryStatusCodes(400).build();
            server.script(first, OK);
            send(client().build(), mode, "POST", "proxy/contacts", ACME, o);
            assertEquals(2, server.count());
            server.script(first, OK);
            send(client().build(), mode, "POST", "batch-request", ACME, o);
            assertEquals(2, server.count());
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void falseMakesAReadCountAsAWrite(Mode mode) {
        server.script(json(502, "{}"));
        for (String[] call : new String[][] {{"GET", "custom/run"}, {"POST", "proxy/contacts/list"}}) {
            server.script(json(502, "{}"));
            TrutoException e = fails(client().build(), mode, call[0], call[1], null, safe(false));
            assertEquals(1, server.count());
            assertTrue(e.isUnclearWrite());
            assertTrue(e.getMessage().endsWith(MAY_EXIST), e.getMessage());
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void theClientSetsItForEveryCallAndACallOverridesIt(Mode mode) {
        TrutoClient yes = client().safeToRetry(true).build();
        TrutoClient no = client().safeToRetry(false).build();
        server.script(json(502, "{}"), OK);
        send(yes, mode, "POST", "proxy/contacts", ACME, null);
        assertEquals(2, server.count());
        server.script(json(502, "{}"));
        fails(yes, mode, "POST", "proxy/contacts", ACME, safe(false));
        assertEquals(1, server.count());
        server.script(json(502, "{}"));
        fails(no, mode, "GET", "proxy/contacts", null, null);
        assertEquals(1, server.count());
        server.script(json(502, "{}"), OK);
        send(no, mode, "GET", "proxy/contacts", null, safe(true));
        assertEquals(2, server.count());
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aRepeatedWriteThatRunsOutOfTriesHasTheTextOnlyWithAKey(Mode mode) {
        server.script(json(502, "{\"message\":\"gone\"}"));
        TrutoException with = fails(client().build(), mode, "POST", "proxy/contacts", ACME, safeWithKey());
        assertEquals(2, server.count());
        assertTrue(with.getMessage().endsWith(MAY_EXIST + NEW_KEY), with.getMessage());
        server.script(json(502, "{\"message\":\"gone\"}"));
        TrutoException without = fails(client().build(), mode, "POST", "proxy/contacts", ACME, safe(true));
        assertEquals(2, server.count());
        assertFalse(without.isUnclearWrite());
        assertFalse(without.getMessage().contains(MAY_EXIST), without.getMessage());
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aMarkedAnswerToAReadIsRepeatedOnlyWhenTheCallerAllowsIt(Mode mode) {
        Reply marked = json(502, "{\"truto_write_result\":\"unclear\"}");
        server.script(marked, OK);
        TrutoException e = fails(client().build(), mode, "GET", "proxy/contacts", null, null);
        assertEquals(1, server.count());
        assertTrue(e.isUnclearWrite());
        server.script(marked, OK);
        send(client().build(), mode, "GET", "proxy/contacts", null, safe(true));
        assertEquals(2, server.count());
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void noRetryWins(Mode mode) {
        server.script(json(502, "{}"));
        RequestOptions o = RequestOptions.builder().safeToRetry(true).noRetry(true).build();
        fails(client().build(), mode, "POST", "proxy/contacts", ACME, o);
        assertEquals(1, server.count());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("one.truto.sdk.UnclearWriteTest#once")
    void aCallThatIsNeverRepeatedIgnoresIt(String name, Send call, boolean makesARecord) throws IOException {
        TrutoClient c = client().safeToRetry(true).build();
        List<Reply> answers = new ArrayList<>(List.of(hangUp()));
        for (int status : new int[] {429, 425, 409, 502}) {
            answers.add(json(status, "{}", "Retry-After: 0"));
        }
        for (Reply answer : answers) {
            server.script(answer);
            assertThrows(TrutoException.class, () -> call.with(c, safe(true)));
            assertEquals(1, server.count(), name);
        }
        TrutoException last = assertThrows(TrutoException.class, () -> call.with(c, null));
        assertEquals(makesARecord, last.isUnclearWrite());

        List<Integer> retries = new ArrayList<>();
        TrutoClient nobody = client().baseUrl("http://127.0.0.1:" + closedPort()).safeToRetry(true)
                .onRetry((n, s) -> retries.add(n)).build();
        TrutoException refused = assertThrows(TrutoException.class, () -> call.with(nobody, safe(true)));
        assertEquals(List.of(), retries);
        assertFalse(refused.isUnclearWrite());
    }

    @Test
    void cancellingSendAsyncStopsTheRetries() throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        server.script(json(429, "{}", "Retry-After: 1"), OK);
        TrutoClient c = client().onRateLimited((s, n) -> waiting.countDown()).build();
        CompletableFuture<RawResponse> f = c.http().sendAsync("GET", "proxy/contacts", null, null, null);
        assertTrue(waiting.await(20, TimeUnit.SECONDS));
        f.cancel(true);
        Thread.sleep(1500); // past the wait that Retry-After asked for
        assertEquals(1, server.count());
    }

    // ------------------------------------------------------------ writes without a body

    private static int closedPort() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return s.getLocalPort();
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aWriteWithoutABodyThatWasRedirectedToADeadAddressIsNotRepeated(Mode mode) throws IOException {
        for (String method : new String[] {"DELETE", "POST"}) {
            server.script(json(307, "", "Location: http://127.0.0.1:" + closedPort() + "/x"));
            TrutoException e = fails(client().build(), mode, method, "proxy/contacts/1", null, null);
            assertEquals(1, server.count(), method);
            assertTrue(e.isUnclearWrite(), method);
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aWriteWithoutABodyThatReachedNobodyIsRepeated(Mode mode) throws IOException {
        for (String method : new String[] {"DELETE", "POST"}) {
            List<Integer> retries = new ArrayList<>();
            TrutoClient c = client().baseUrl("http://127.0.0.1:" + closedPort())
                    .onRetry((n, s) -> retries.add(n)).build();
            assertFalse(fails(c, mode, method, "proxy/contacts/1", null, null).isUnclearWrite(), method);
            assertEquals(List.of(1), retries, method);
        }
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aCallWithoutABodySendsNoChunkedBody(Mode mode) {
        for (String method : new String[] {"GET", "DELETE", "POST"}) {
            server.script(OK);
            send(client().build(), mode, method, "proxy/contacts/1", null, null);
            CountingServer.Arrival a = server.arrivals().get(0);
            assertNull(a.header("Transfer-Encoding"), method);
            assertTrue(a.header("Content-Length") == null || a.header("Content-Length").equals("0"), method);
        }
    }
}
