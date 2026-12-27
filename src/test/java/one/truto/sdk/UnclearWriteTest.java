package one.truto.sdk;

import static one.truto.sdk.CountingServer.hangUp;
import static one.truto.sdk.CountingServer.json;
import static one.truto.sdk.CountingServer.silent;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import one.truto.sdk.CountingServer.Reply;
import one.truto.sdk.models.IntegratedAccountMcpCreateRequest;
import one.truto.sdk.models.ObservabilityDestinationTestRequest;
import one.truto.sdk.models.TrutoRecord;
import one.truto.sdk.models.WebhookTestRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * What goes out again after a failed call, counted at the server. These tests use only what version
 * 0.1.0 already had, so they also run on it.
 */
class UnclearWriteTest {
    static final String MAY_EXIST =
            "This write may have gone through, so the record may already exist. Check before you send it again.";
    static final String NEW_KEY =
            " Then use a new Idempotency-Key: the old one can return this error again for 24 hours.";
    private static final Map<String, Object> ACME = Collections.singletonMap("name", "Acme");
    private static final String MARKED = "{\"message\":\"nope\",\"truto_write_result\":\"unclear\"}";

    /** Both ways to send, so that every rule is checked in each. */
    enum Mode { SYNC, ASYNC }

    /** One call through the client. */
    interface Send {
        Object with(TrutoClient client, RequestOptions options);
    }

    private CountingServer server;
    private TrutoClient client;

    @BeforeEach
    void start() throws IOException {
        server = new CountingServer();
        client = client().build();
    }

    @AfterEach
    void stop() throws IOException {
        server.close();
    }

    private TrutoClient.Builder client() {
        return TrutoClient.builder().token("t").baseUrl(server.url()).maxRetries(1);
    }

    static RequestOptions key() {
        return RequestOptions.builder().header("idempotency-key", "k1").build();
    }

    private Object send(Mode mode, String method, String path, Object body, RequestOptions options) {
        if (mode == Mode.SYNC) {
            return client.http().send(method, path, null, body, options);
        }
        return join(client.http().sendAsync(method, path, null, body, options));
    }

    static <T> T join(CompletableFuture<T> f) {
        try {
            return f.join();
        } catch (CompletionException e) {
            throw (RuntimeException) e.getCause();
        }
    }

    private TrutoException fails(Mode mode, String method, String path, Object body, RequestOptions options) {
        return assertThrows(TrutoException.class, () -> send(mode, method, path, body, options));
    }

    static Stream<Arguments> unclearAnswers() {
        List<Arguments> all = new ArrayList<>();
        for (Mode mode : Mode.values()) {
            for (int status : new int[] {408, 502, 503, 504}) {
                all.add(Arguments.of(mode, String.valueOf(status), json(status, "{\"message\":\"gone\"}")));
            }
            all.add(Arguments.of(mode, "broken connection", hangUp()));
        }
        return all.stream();
    }

    // ------------------------------------------------------------ writes

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("unclearAnswers")
    void aCreateGoesOutOnceAfterAnUnclearAnswer(Mode mode, String name, Reply answer) {
        server.script(answer);
        TrutoException e = assertThrows(TrutoException.class, () -> {
            if (mode == Mode.SYNC) {
                client.unifiedApi().create("crm", "contacts", "acc", ACME);
            } else {
                join(client.unifiedApi().createAsync("crm", "contacts", "acc", ACME, null, null));
            }
        });
        assertEquals(1, server.count());
        assertTrue(e.getMessage().endsWith(". " + MAY_EXIST), e.getMessage());
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("unclearAnswers")
    void anIdempotencyKeyChangesTheTextNotTheCount(Mode mode, String name, Reply answer) {
        server.script(answer);
        TrutoException e = fails(mode, "POST", "proxy/contacts", ACME, key());
        assertEquals(1, server.count());
        assertTrue(e.getMessage().endsWith(MAY_EXIST + NEW_KEY), e.getMessage());
    }

    static Stream<Arguments> writes() {
        return Stream.of(
                write("PATCH", "unified/crm/contacts/1"),
                write("PUT", "custom/things/1"),
                write("DELETE", "unified/crm/contacts/1"),
                write("POST", "proxy/contacts/merge"),
                write("POST", "unified/crm/contacts/merge"),
                write("POST", "batch-request"),
                write("POST", "sync-job"),
                write("POST", "datastore/1/test/write"),
                Arguments.of("POST", "mcp/tok", rpc("tools/call")),
                // A resource, not a method, is named like a read here.
                write("POST", "proxy/list"),
                write("POST", "/proxy/get"),
                write("POST", "proxy/download?integrated_account_id=a/b/list"),
                write("POST", "unified/crm/list"),
                write("POST", "/unified/crm/get?x=y/list"),
                // A custom path may end in anything.
                write("POST", "custom/things/list"),
                write("POST", "custom/proxy/things/list"),
                write("POST", "proxy/contacts/a/list"),
                write("POST", "proxy/contacts/listing"),
                write("PATCH", "proxy/contacts/list"),
                write("DELETE", "proxy/contacts/get"),
                write("POST", "proxy//list"),
                // Only one JSON-RPC object can be a read.
                Arguments.of("POST", "mcp/tok", Collections.singletonList(rpc("tools/list"))),
                Arguments.of("POST", "mcp/tok/more", rpc("tools/list")),
                Arguments.of("POST", "mcp/tok", Collections.singletonMap("method", 1)),
                Arguments.of("POST", "mcp/tok", null));
    }

    private static Arguments write(String method, String path) {
        return Arguments.of(method, path, "DELETE".equals(method) ? null : ACME);
    }

    private static Map<String, Object> rpc(String method) {
        return Map.of("jsonrpc", "2.0", "id", 1, "method", method);
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("writes")
    void everyOtherWriteGoesOutOnceToo(String method, String path, Object body) {
        for (Mode mode : Mode.values()) {
            server.script(json(502, ""));
            TrutoException e = fails(mode, method, path, body, null);
            assertEquals(1, server.count());
            assertEquals("Truto API error: 502 Bad Gateway. " + MAY_EXIST, e.getMessage());
        }
    }

    @Test
    void aCustomMethodAndACustomApiCallGoOutOnce() {
        server.script(json(502, "{}"));
        assertThrows(TrutoException.class,
                () -> client.unifiedApi().customMethod("crm", "contacts", "acc", "merge", ACME));
        assertEquals(1, server.count());
        server.script(json(502, "{}"));
        assertThrows(TrutoException.class,
                () -> client.customApi().request("POST", "/things/list", "acc", ACME, null, null, TrutoRecord.class));
        assertEquals(1, server.count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SYNC", "ASYNC"})
    void aWriteOnAReusedConnectionThatBreaksGoesOutOnce(Mode mode) {
        server.script(json(200, "{}"), hangUp());
        send(mode, "GET", "me", null, null);
        TrutoException e = fails(mode, "POST", "proxy/contacts", ACME, null);
        assertEquals(2, server.count(), "one read, one write");
        assertInstanceOf(TrutoTransportException.class, e);
        assertTrue(e.getMessage().endsWith(MAY_EXIST), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SYNC", "ASYNC"})
    void aStatusTheCallerAddedDoesNotRepeatAWrite(Mode mode) {
        RequestOptions add = RequestOptions.builder().retryStatusCodes(500, 422).build();
        server.script(json(500, "{}"));
        assertTrue(fails(mode, "POST", "proxy/contacts", ACME, add).getMessage().endsWith(MAY_EXIST));
        assertEquals(1, server.count());
        // A 422 is a clear answer, so the caller's own rule still holds.
        server.script(json(422, "{}"));
        assertFalse(fails(mode, "POST", "proxy/contacts", ACME, add).getMessage().contains(MAY_EXIST));
        assertEquals(2, server.count());
        server.script(json(500, "{}"));
        assertFalse(fails(mode, "GET", "proxy/contacts", null, add).getMessage().contains(MAY_EXIST));
        assertEquals(2, server.count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SYNC", "ASYNC"})
    void a500IsNotRepeatedAndSaysTheRecordMayExist(Mode mode) {
        server.script(json(500, "{\"message\":\"Boom!\"}"));
        assertEquals("Truto API error: 500 Internal Server Error: Boom! " + MAY_EXIST,
                fails(mode, "POST", "proxy/contacts", ACME, null).getMessage());
        assertEquals(1, server.count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SYNC", "ASYNC"})
    void aClearRefusalHasNoText(Mode mode) {
        for (int status : new int[] {400, 401, 404, 422}) {
            server.script(json(status, "{}"));
            TrutoException e = fails(mode, "POST", "proxy/contacts", ACME, key());
            assertEquals(1, server.count());
            assertFalse(e.getMessage().contains(MAY_EXIST), e.getMessage());
        }
    }

    // ------------------------------------------------------------ reads

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("unclearAnswers")
    void aReadGoesOutAgainAfterAnUnclearAnswer(Mode mode, String name, Reply answer) {
        server.script(answer, json(200, "{\"result\":[]}"));
        assertDoesNotThrow(() -> send(mode, "GET", "unified/crm/contacts", null, null));
        assertEquals(2, server.count());
    }

    static Stream<Arguments> postReads() {
        return Stream.of(
                Arguments.of("proxy/contacts/list", ACME),
                Arguments.of("proxy/contacts/get", ACME),
                Arguments.of("/proxy/files/download?integrated_account_id=a", null),
                Arguments.of("unified/crm/contacts/list", ACME),
                Arguments.of("unified/crm/contacts/get", ACME),
                Arguments.of("unified/crm/files/download", ACME),
                Arguments.of("mcp/tok", rpc("initialize")),
                Arguments.of("/mcp/tok?x=1", rpc("tools/list")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("postReads")
    void aPostThatOnlyReadsGoesOutAgain(String path, Object body) {
        for (Mode mode : Mode.values()) {
            server.script(json(502, ""), json(200, "{}"));
            assertDoesNotThrow(() -> send(mode, "POST", path, body, null));
            assertEquals(2, server.count());
            server.script(json(502, ""));
            assertEquals("Truto API error: 502 Bad Gateway",
                    fails(mode, "POST", path, body, key()).getMessage());
        }
    }

    // ------------------------------------------------------------ answers that say "try again"

    @ParameterizedTest
    @ValueSource(strings = {"SYNC", "ASYNC"})
    void a429A425AndA409AreRepeatedForBoth(Mode mode) {
        for (int status : new int[] {429, 425, 409}) {
            for (String method : new String[] {"GET", "POST"}) {
                server.script(json(status, "{}", "Retry-After: 0"), json(200, "{}"));
                assertDoesNotThrow(() -> send(mode, method, "proxy/contacts",
                        "GET".equals(method) ? null : ACME, null));
                assertEquals(2, server.count(), method + " " + status);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SYNC", "ASYNC"})
    void a425WaitsForRetryAfterAndDoesNotCallTheRateLimitHook(Mode mode) {
        List<Integer> limited = new ArrayList<>();
        RequestOptions o = RequestOptions.builder().onRateLimited((s, n) -> limited.add(n)).build();
        server.script(json(425, "{}", "Retry-After: 1"), json(200, "{}"));
        long from = System.nanoTime();
        send(mode, "POST", "proxy/contacts", ACME, o);
        assertTrue(System.nanoTime() - from >= Duration.ofMillis(990).toNanos(), "sent before Retry-After");
        assertTrue(limited.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SYNC", "ASYNC"})
    void anUnclearAnswerAfterA429StopsTheWrite(Mode mode) {
        server.script(json(429, "{}", "Retry-After: 0"), json(502, "{}"));
        RequestOptions three = RequestOptions.builder().maxRetries(3).build();
        assertTrue(fails(mode, "POST", "proxy/contacts", ACME, three).getMessage().endsWith(MAY_EXIST));
        assertEquals(2, server.count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SYNC", "ASYNC"})
    void aMarkedAnswerIsUnclearWhateverItsStatus(Mode mode) {
        for (int status : new int[] {429, 425, 409, 400}) {
            List<Integer> limited = new ArrayList<>();
            RequestOptions o = RequestOptions.builder().onRateLimited((s, n) -> limited.add(n)).build();
            server.script(json(status, MARKED, "Retry-After: 0"));
            TrutoException e = fails(mode, "POST", "proxy/contacts", ACME, o);
            assertEquals(1, server.count());
            assertEquals(status, e.getStatusCode());
            assertTrue(e.getMessage().endsWith("nope. " + MAY_EXIST), e.getMessage());
            assertTrue(limited.isEmpty(), "nothing waits, so the hook is not called");
        }
        // A read that says so wrote something after all.
        for (int status : new int[] {429, 502}) {
            server.script(json(status, MARKED, "Retry-After: 0"));
            TrutoException e = fails(mode, "GET", "proxy/contacts", null, null);
            assertEquals(1, server.count());
            assertTrue(e.getMessage().endsWith(MAY_EXIST), e.getMessage());
        }
    }

    // ------------------------------------------------------------ nothing was sent

    private static int closedPort() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return s.getLocalPort();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SYNC", "ASYNC"})
    void aRefusedConnectionIsRepeatedAndHasNoText(Mode mode) throws IOException {
        List<Integer> retries = new ArrayList<>();
        client = client().baseUrl("http://127.0.0.1:" + closedPort()).onRetry((n, s) -> retries.add(n)).build();
        TrutoException e = fails(mode, "POST", "proxy/contacts", ACME, key());
        assertInstanceOf(TrutoTransportException.class, e);
        assertEquals(List.of(1), retries);
        assertFalse(e.getMessage().contains(MAY_EXIST), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SYNC", "ASYNC"})
    void a429ThenARefusedConnectionIsRepeatedAndHasNoText(Mode mode) {
        List<Integer> statuses = new ArrayList<>();
        // The server goes away while the SDK waits, so the next tries reach nobody.
        RequestOptions o = RequestOptions.builder().maxRetries(2)
                .onRateLimited((s, n) -> {
                    try {
                        server.close();
                    } catch (IOException e) {
                        throw new AssertionError(e);
                    }
                })
                .onRetry((n, s) -> statuses.add(s)).build();
        server.script(json(429, "{}", "Retry-After: 0", "Connection: close"));
        TrutoException e = fails(mode, "POST", "proxy/contacts", ACME, o);
        assertInstanceOf(TrutoTransportException.class, e);
        assertEquals(List.of(429, 0), statuses);
        assertFalse(e.getMessage().contains(MAY_EXIST), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SYNC", "ASYNC"})
    void aWriteThatArrivedAndWasRedirectedToADeadAddressIsNotRepeated(Mode mode) throws IOException {
        server.script(json(307, "", "Location: http://127.0.0.1:" + closedPort() + "/x"));
        TrutoException e = fails(mode, "POST", "proxy/contacts", ACME, null);
        assertEquals(1, server.count());
        assertTrue(e.getMessage().endsWith(MAY_EXIST), e.getMessage());
    }

    // ------------------------------------------------------------ the SDK gives up by itself

    @ParameterizedTest
    @ValueSource(strings = {"SYNC", "ASYNC"})
    void aTimeoutIsFinalAndSaysSoOnAWriteOnly(Mode mode) {
        RequestOptions quick = RequestOptions.builder().timeout(Duration.ofMillis(300)).build();
        server.script(silent());
        TrutoException write = fails(mode, "POST", "proxy/contacts", ACME, quick);
        assertInstanceOf(TrutoTimeoutException.class, write);
        assertEquals("request timed out: POST /proxy/contacts. " + MAY_EXIST, write.getMessage());
        assertEquals(1, server.count());
        server.script(silent());
        TrutoException read = fails(mode, "GET", "proxy/contacts", null, quick);
        assertEquals("request timed out: GET /proxy/contacts", read.getMessage());
        assertEquals(1, server.count());
    }

    @Test
    void anInterruptedWriteSaysSo() throws Exception {
        server.script(silent());
        AtomicReference<Throwable> seen = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                client.http().send("POST", "proxy/contacts", null, ACME, null);
            } catch (TrutoException e) {
                seen.set(e);
            }
        });
        t.start();
        while (server.count() == 0) {
            Thread.sleep(5);
        }
        t.interrupt();
        t.join();
        assertEquals("interrupted while sending request. " + MAY_EXIST, seen.get().getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SYNC", "ASYNC"})
    void aSuccessThatCannotBeReadSaysSoOnAWriteOnly(Mode mode) {
        for (String method : new String[] {"POST", "GET"}) {
            server.script(json(200, "{oops"));
            Object body = "GET".equals(method) ? null : ACME;
            TrutoException e = assertThrows(TrutoDecodeException.class, () -> {
                if (mode == Mode.SYNC) {
                    client.http().request(method, "proxy/contacts", null, body, null, TrutoRecord.class);
                } else {
                    join(client.http().requestAsync(method, "proxy/contacts", null, body, null, TrutoRecord.class));
                }
            });
            assertEquals(1, server.count());
            assertEquals("POST".equals(method), e.getMessage().endsWith(MAY_EXIST), e.getMessage());
        }
    }

    // ------------------------------------------------------------ never repeated

    static Stream<Arguments> once() {
        Send webhook = (c, o) -> c.webhooks().test(new WebhookTestRequest(), null, o);
        Send log = (c, o) -> c.observabilityDestinations().test("d1", new ObservabilityDestinationTestRequest(), null, o);
        Send mcp = (c, o) -> c.integratedAccounts().createMcpServer("a1", new IntegratedAccountMcpCreateRequest(), null, o);
        return Stream.of(Arguments.of("webhooks().test", webhook, false),
                Arguments.of("observabilityDestinations().test", log, false),
                Arguments.of("createMcpServer", mcp, true));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("once")
    void aTestCallAndAnMcpServerGoOutOnceWhateverTheAnswer(String name, Send call, boolean makesARecord) {
        RequestOptions add = RequestOptions.builder().retryStatusCodes(500).build();
        for (int status : new int[] {429, 425, 409, 408, 500, 502, 503, 504}) {
            server.script(json(status, "{}", "Retry-After: 0"));
            TrutoException e = assertThrows(TrutoException.class, () -> call.with(client, add));
            assertEquals(1, server.count(), name + " after a " + status);
            boolean unclear = status == 408 || status >= 500;
            assertEquals(makesARecord && unclear, e.getMessage().contains(MAY_EXIST), e.getMessage());
        }
    }

    // ------------------------------------------------------------ unchanged

    @ParameterizedTest
    @ValueSource(strings = {"SYNC", "ASYNC"})
    void theBodyKeepsItsLengthOnEveryTry(Mode mode) {
        server.script(json(429, "{}", "Retry-After: 0"), json(200, "{}"));
        send(mode, "POST", "proxy/contacts", ACME, null);
        assertEquals(2, server.count());
        for (CountingServer.Arrival a : server.arrivals()) {
            assertEquals("{\"name\":\"Acme\"}", a.body);
            assertEquals("15", a.header("Content-Length"));
            assertEquals("application/json", a.header("Content-Type"));
        }
    }

    @Test
    void theHookIsNotCalledForAWriteThatIsNotRepeated() {
        List<Integer> retries = new ArrayList<>();
        RequestOptions o = RequestOptions.builder().onRetry((n, s) -> retries.add(s)).build();
        server.script(json(502, "{}"));
        fails(Mode.SYNC, "POST", "proxy/contacts", ACME, o);
        assertTrue(retries.isEmpty());
    }
}
