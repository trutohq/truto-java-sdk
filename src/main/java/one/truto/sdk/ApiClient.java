package one.truto.sdk;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import one.truto.sdk.models.TrutoRecord;

/**
 * The HTTP layer behind every resource: builds URLs, sends requests, retries, and decodes
 * responses. Obtain it from {@link TrutoClient#http()} to call endpoints the SDK does not wrap.
 * Thread-safe.
 */
public final class ApiClient {
    static final Set<Integer> DEFAULT_RETRY_STATUS_CODES =
            Collections.unmodifiableSet(new HashSet<>(Arrays.asList(408, 409, 425, 429, 502, 503, 504)));
    private static final long BACKOFF_BASE_MS = 500;
    private static final long BACKOFF_CAP_MS = 10_000;

    private final String baseUrl;
    private final String token;
    private final HttpClient http;
    private final Duration timeout;
    private final int maxRetries;
    private final Boolean safeToRetry;
    private final Duration defaultRetryAfter;
    private final RetryListener onRetry;
    private final RateLimitListener onRateLimited;

    ApiClient(String baseUrl, String token, HttpClient http, Duration timeout, int maxRetries,
            Boolean safeToRetry, Duration defaultRetryAfter, RetryListener onRetry, RateLimitListener onRateLimited) {
        this.baseUrl = baseUrl;
        this.token = token;
        this.http = http;
        this.timeout = timeout;
        this.maxRetries = maxRetries;
        this.safeToRetry = safeToRetry;
        this.defaultRetryAfter = defaultRetryAfter;
        this.onRetry = onRetry;
        this.onRateLimited = onRateLimited;
    }

    /**
     * The base URL requests are sent to (no trailing slash).
     *
     * @return the base URL
     */
    public String baseUrl() {
        return baseUrl;
    }

    // ---------------------------------------------------------------- paths

    /**
     * Joins path segments, percent-encoding each one (so IDs containing {@code /} or {@code ?}
     * stay inside their segment).
     *
     * @param segments the segments
     * @return the path, without a leading slash
     * @throws IllegalArgumentException if a segment is null or empty
     */
    public static String path(String... segments) {
        StringBuilder sb = new StringBuilder();
        for (String s : segments) {
            if (s == null || s.isEmpty()) {
                throw new IllegalArgumentException("path parameter must not be null or empty");
            }
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(QueryString.encodeComponent(s));
        }
        return sb.toString();
    }

    /**
     * Encodes a caller-supplied multi-segment path (custom API). Slashes are kept; each segment
     * is percent-encoded, but existing {@code %XX} escapes are left alone.
     *
     * @param raw the path, with or without a leading slash
     * @return the encoded path without a leading slash
     */
    public static String rawPath(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("path must not be null");
        }
        String p = raw;
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        StringBuilder sb = new StringBuilder();
        String keep = "-_.~!$&'()*+,;=:@";
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            boolean escape = c == '%' && i + 2 < p.length() && isHex(p.charAt(i + 1)) && isHex(p.charAt(i + 2));
            if (c == '/' || escape || (c < 128 && (Character.isLetterOrDigit(c) || keep.indexOf(c) >= 0))) {
                sb.append(c);
            } else {
                int end = i + 1;
                if (Character.isHighSurrogate(c) && end < p.length()) {
                    end++;
                }
                sb.append(QueryString.encodeComponent(p.substring(i, end)));
                i = end - 1;
            }
        }
        return sb.toString();
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    // ---------------------------------------------------------------- typed helpers

    /**
     * Sends a request and decodes the JSON response.
     *
     * @param method HTTP method
     * @param path path relative to the base URL
     * @param query query parameters, may be null
     * @param body JSON body, or null for none
     * @param options per-request options, may be null
     * @param type the response type ({@code Void.class} to ignore the body)
     * @param <T> the response type
     * @return the decoded response; null for an empty body (an empty {@link TrutoRecord} when
     *     {@code type} is TrutoRecord)
     */
    public <T> T request(String method, String path, Map<String, ?> query, Object body,
            RequestOptions options, Class<T> type) {
        JavaType jt = Json.shared().constructType(type);
        return run(new Call(method, path, query, body, options), r -> decode(r, jt));
    }

    /**
     * Async form of {@link #request}.
     *
     * @param method HTTP method
     * @param path path relative to the base URL
     * @param query query parameters, may be null
     * @param body JSON body, or null for none
     * @param options per-request options, may be null
     * @param type the response type
     * @param <T> the response type
     * @return a future of the decoded response
     */
    public <T> CompletableFuture<T> requestAsync(String method, String path, Map<String, ?> query,
            Object body, RequestOptions options, Class<T> type) {
        JavaType jt = Json.shared().constructType(type);
        return runAsync(() -> new Call(method, path, query, body, options), r -> decode(r, jt));
    }

    /**
     * Fetches one page of a list endpoint.
     *
     * @param path path relative to the base URL
     * @param query query parameters, may be null
     * @param options per-request options, may be null
     * @param itemType the item type
     * @param <T> the item type
     * @return the page
     */
    public <T> Page<T> page(String path, Map<String, ?> query, RequestOptions options, Class<T> itemType) {
        return run(new Call("GET", path, query, null, options), r -> decodePage(r, itemType));
    }

    /**
     * Async form of {@link #page}.
     *
     * @param path path relative to the base URL
     * @param query query parameters, may be null
     * @param options per-request options, may be null
     * @param itemType the item type
     * @param <T> the item type
     * @return a future of the page
     */
    public <T> CompletableFuture<Page<T>> pageAsync(String path, Map<String, ?> query,
            RequestOptions options, Class<T> itemType) {
        return runAsync(() -> new Call("GET", path, query, null, options), r -> decodePage(r, itemType));
    }

    /**
     * A lazy pager over a list endpoint.
     *
     * @param path path relative to the base URL
     * @param query query parameters (copied), may be null
     * @param options per-request options, may be null
     * @param itemType the item type
     * @param <T> the item type
     * @return the pager
     */
    public <T> Pager<T> pager(String path, Map<String, ?> query, RequestOptions options, Class<T> itemType) {
        return new Pager<>(query, q -> page(path, q, options, itemType));
    }

    <T> T decode(RawResponse r, JavaType type) {
        Class<?> raw = type.getRawClass();
        if (raw == Void.class || raw == void.class) {
            return null;
        }
        if (raw == RawResponse.class) {
            @SuppressWarnings("unchecked")
            T same = (T) r;
            return same;
        }
        if (r.statusCode() == 204 || r.bodyUnsafe().length == 0) {
            if (raw == TrutoRecord.class) {
                @SuppressWarnings("unchecked")
                T empty = (T) new TrutoRecord();
                return empty;
            }
            return null;
        }
        if (!r.isJson()) {
            throw new TrutoDecodeException("expected a JSON response but got content-type "
                    + r.contentType(), r, null);
        }
        try {
            return Json.read(r.bodyUnsafe(), type);
        } catch (TrutoDecodeException e) {
            throw new TrutoDecodeException(e.getMessage(), r, e.getCause());
        }
    }

    <T> Page<T> decodePage(RawResponse r, Class<T> itemType) {
        if (r.statusCode() == 204 || r.bodyUnsafe().length == 0) {
            return new Page<>(Collections.emptyList(), null, null);
        }
        if (!r.isJson()) {
            throw new TrutoDecodeException("expected a JSON response but got content-type "
                    + r.contentType(), r, null);
        }
        JsonNode tree;
        try {
            tree = Json.readTree(r.bodyUnsafe());
        } catch (TrutoDecodeException e) {
            throw new TrutoDecodeException(e.getMessage(), r, e.getCause());
        }
        JsonNode arr = tree.get("result");
        if (arr == null || arr.isNull()) {
            arr = tree.get("results");
        }
        List<T> items = new ArrayList<>();
        if (arr != null && arr.isArray()) {
            for (JsonNode item : arr) {
                try {
                    items.add(Json.fromTree(item, itemType));
                } catch (TrutoDecodeException e) {
                    throw new TrutoDecodeException(e.getMessage(), r, e.getCause());
                }
            }
        }
        JsonNode nc = tree.get("next_cursor");
        String cursor = nc == null || nc.isNull() ? null : nc.asText();
        return new Page<>(items, cursor, tree);
    }

    // ---------------------------------------------------------------- transport

    private <T> T run(Call call, Function<RawResponse, T> decode) {
        return call.decoded(send(call), decode);
    }

    private <T> CompletableFuture<T> runAsync(Supplier<Call> make, Function<RawResponse, T> decode) {
        Call call;
        try {
            call = make.get();
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
        return sendAsync(call).thenApply(r -> call.decoded(r, decode));
    }

    /** One logical call: its settings, and what is known about it across its tries. */
    private final class Call {
        final RetryRules rules;
        final boolean noRetry;
        final int maxRetries;
        final Set<Integer> retryStatusCodes;
        final RetryListener onRetry;
        final RateLimitListener onRateLimited;
        /** The caller's choice; null when there is none, or when the call goes out once anyway. */
        final Boolean safeToRetry;
        final boolean read;
        /** "POST /unified/crm/contacts", for messages. */
        final String name;
        private final String method;
        private final HttpRequest.Builder builder;
        private final HttpRequest.BodyPublisher body;
        /** A try of this call may have written something. It stays true for the tries after it. */
        private volatile boolean unclearWrite;

        Call(String method, String path, Map<String, ?> query, Object body, RequestOptions o) {
            RequestOptions opts = o == null ? RequestOptions.none() : o;
            String qs = QueryString.encode(query);
            String p = path.startsWith("/") ? path.substring(1) : path;
            String url = baseUrl + "/" + p + (qs.isEmpty() ? "" : "?" + qs);
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(opts.timeout() != null ? opts.timeout() : timeout)
                    .setHeader("Authorization", "Bearer " + token)
                    .setHeader("Accept", "application/json")
                    .setHeader("User-Agent", "truto-java-sdk/" + TrutoClient.VERSION);
            HttpRequest.BodyPublisher publisher = HttpRequest.BodyPublishers.noBody();
            byte[] json = null;
            if (body != null) {
                b.setHeader("Content-Type", "application/json");
                json = Json.toJsonBytes(body);
                publisher = HttpRequest.BodyPublishers.ofByteArray(json);
            }
            for (Map.Entry<String, String> h : opts.headers().entrySet()) {
                b.setHeader(h.getKey(), h.getValue());
            }
            HttpRequest built = b.method(method, publisher).build();
            boolean hasKey = !built.headers().firstValue("Idempotency-Key").orElse("").trim().isEmpty();
            this.method = method;
            this.builder = b;
            this.body = publisher;
            this.name = method + " " + built.uri().getPath();
            this.rules = RetryRules.of(method, p, json, hasKey);
            Boolean safe = opts.safeToRetry() != null ? opts.safeToRetry() : ApiClient.this.safeToRetry;
            this.safeToRetry = rules.once ? null : safe;
            this.read = safeToRetry != null ? safeToRetry : rules.read;
            this.maxRetries = opts.maxRetries() != null ? opts.maxRetries() : ApiClient.this.maxRetries;
            this.noRetry = opts.noRetry() || rules.once;
            Set<Integer> codes = new HashSet<>(DEFAULT_RETRY_STATUS_CODES);
            codes.addAll(opts.retryStatusCodes());
            this.retryStatusCodes = codes;
            this.onRetry = opts.onRetry() != null ? opts.onRetry() : ApiClient.this.onRetry;
            this.onRateLimited = opts.onRateLimited() != null ? opts.onRateLimited() : ApiClient.this.onRateLimited;
        }

        boolean canRetry(int retries) {
            return !noRetry && retries < maxRetries;
        }

        /**
         * Takes note of a failed try and says whether the rules allow another one. After an
         * unclear answer the call may have run, so only a read, or a call the caller allows,
         * goes out again.
         *
         * @param status the status, or 0 for no answer
         * @param marked whether the answer itself says that something may have been written
         */
        private boolean mayRepeat(int status, boolean marked) {
            boolean unclear = marked || status == 0 || status == 408 || status >= 500;
            if (!unclear) {
                return true;
            }
            boolean allowed = Boolean.TRUE.equals(safeToRetry);
            if (!read || marked || (allowed && rules.keyed)) {
                unclearWrite = true;
            }
            return allowed || (read && !marked);
        }

        /** Milliseconds to wait before retrying this response, or -1 to give up. */
        long retryDelay(RawResponse r, TrutoException error, int retries) {
            int status = r.statusCode();
            if (!mayRepeat(status, isMarkedUnclear(error)) || !canRetry(retries)
                    || !retryStatusCodes.contains(status)) {
                return -1;
            }
            if (status == 429) {
                long seconds = parseRetryAfter(r.header("retry-after"));
                if (seconds < 0) {
                    seconds = Math.max(0, (defaultRetryAfter.toMillis() + 999) / 1000);
                }
                if (onRateLimited != null) {
                    onRateLimited.onRateLimited(seconds, retries);
                }
                return seconds * 1000;
            }
            if (status == 425) {
                long seconds = parseRetryAfter(r.header("retry-after"));
                if (seconds >= 0) {
                    return seconds * 1000;
                }
            }
            return backoff(retries + 1);
        }

        /** Milliseconds to wait before retrying a try that got no answer, or -1 to give up. */
        long retryDelay(IOException failure, Attempt attempt, int retries) {
            boolean allowed = attempt.nothingSent(failure) || mayRepeat(0, false);
            if (!allowed || failure instanceof HttpTimeoutException || !canRetry(retries)) {
                return -1;
            }
            return backoff(retries + 1);
        }

        void beforeRetry(int retryCount, int status) {
            if (onRetry != null) {
                onRetry.onRetry(retryCount, status);
            }
        }

        /** The error the caller gets, which says so when a write may have gone through. */
        <E extends TrutoException> E failed(E error) {
            if (unclearWrite && !rules.noRecord) {
                error.markUnclearWrite(rules.keyed);
            }
            return error;
        }

        TrutoException failed(IOException e) {
            return failed(e instanceof HttpTimeoutException
                    ? new TrutoTimeoutException("request timed out: " + name, e)
                    : new TrutoTransportException("request failed: " + name + ": " + e, e));
        }

        /** Decodes a successful answer. The call ran, also when its answer cannot be read. */
        <T> T decoded(RawResponse r, Function<RawResponse, T> decode) {
            try {
                return decode.apply(r);
            } catch (TrutoDecodeException e) {
                mayRepeat(0, false);
                throw failed(e);
            }
        }

        void sleep(long ms) {
            if (ms <= 0) {
                return;
            }
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw failed(new TrutoTransportException("interrupted while waiting to retry", e));
            }
        }
    }

    /** One try of a call. It knows whether the HTTP client got as far as writing the request. */
    private static final class Attempt implements HttpRequest.BodyPublisher {
        final HttpRequest request;
        private final HttpRequest.BodyPublisher body;
        private volatile boolean started;

        Attempt(Call call) {
            this.body = call.body;
            this.request = call.builder.copy().method(call.method, this).build();
        }

        /**
         * Whether the server got nothing. A refused connection alone does not show it: the
         * request may have arrived somewhere that then redirected it to a dead address.
         */
        boolean nothingSent(IOException e) {
            return !started && (e instanceof ConnectException || e instanceof HttpConnectTimeoutException);
        }

        // The client needs the length for the headers, so it asks for it before it writes them.
        @Override
        public long contentLength() {
            started = true;
            return body.contentLength();
        }

        @Override
        public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
            started = true;
            body.subscribe(subscriber);
        }
    }

    private static boolean isMarkedUnclear(TrutoException error) {
        JsonNode body = error.getJsonBody();
        JsonNode mark = body == null ? null : body.get("truto_write_result");
        return mark != null && mark.isTextual() && mark.asText().equals("unclear");
    }

    /** The header's whole seconds, or -1. */
    private static long parseRetryAfter(String header) {
        if (header != null) {
            try {
                return Math.max(-1, Long.parseLong(header.trim()));
            } catch (NumberFormatException ignored) {
                // not whole seconds
            }
        }
        return -1;
    }

    private static long backoff(int attempt) {
        long ceiling = Math.min(BACKOFF_CAP_MS, BACKOFF_BASE_MS << Math.min(attempt - 1, 20));
        return ThreadLocalRandom.current().nextLong(ceiling + 1);
    }

    /**
     * Sends a request with retries and returns the raw 2xx response. A write is not sent again
     * after an answer that leaves open whether it went through; see
     * {@link RequestOptions.Builder#safeToRetry}.
     *
     * @param method HTTP method
     * @param path path relative to the base URL
     * @param query query parameters, may be null
     * @param body JSON body, or null for none
     * @param options per-request options, may be null
     * @return the response
     * @throws TrutoException for a non-2xx response after retries
     * @throws TrutoTimeoutException when the request times out
     * @throws TrutoTransportException when no response could be obtained
     */
    public RawResponse send(String method, String path, Map<String, ?> query, Object body, RequestOptions options) {
        return send(new Call(method, path, query, body, options));
    }

    private RawResponse send(Call call) {
        int retries = 0;
        while (true) {
            Attempt attempt = new Attempt(call);
            long delay;
            int status = 0;
            try {
                RawResponse raw = toRaw(http.send(attempt.request, HttpResponse.BodyHandlers.ofByteArray()));
                status = raw.statusCode();
                if (status >= 200 && status < 300) {
                    return raw;
                }
                TrutoException error = errorFor(raw);
                delay = call.retryDelay(raw, error, retries);
                if (delay < 0) {
                    throw call.failed(error);
                }
            } catch (IOException e) {
                delay = call.retryDelay(e, attempt, retries);
                if (delay < 0) {
                    throw call.failed(e);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                call.mayRepeat(0, false);
                throw call.failed(new TrutoTransportException("interrupted while sending request", e));
            }
            call.sleep(delay);
            retries++;
            call.beforeRetry(retries, status);
        }
    }

    /**
     * Async form of {@link #send}. Cancelling the returned future stops further retries. A write
     * that is cancelled after it was sent may still have gone through.
     *
     * @param method HTTP method
     * @param path path relative to the base URL
     * @param query query parameters, may be null
     * @param body JSON body, or null for none
     * @param options per-request options, may be null
     * @return a future of the response
     */
    public CompletableFuture<RawResponse> sendAsync(String method, String path, Map<String, ?> query,
            Object body, RequestOptions options) {
        Call call;
        try {
            call = new Call(method, path, query, body, options);
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
        return sendAsync(call); // not a future derived from it, because cancelling that one stops nothing
    }

    private CompletableFuture<RawResponse> sendAsync(Call call) {
        CompletableFuture<RawResponse> result = new CompletableFuture<>();
        attempt(call, 0, result);
        return result;
    }

    private void attempt(Call call, int retries, CompletableFuture<RawResponse> result) {
        if (result.isDone()) {
            return;
        }
        Attempt attempt = new Attempt(call);
        CompletableFuture<HttpResponse<byte[]>> f =
                http.sendAsync(attempt.request, HttpResponse.BodyHandlers.ofByteArray());
        result.whenComplete((r, e) -> {
            if (result.isCancelled()) {
                f.cancel(true);
            }
        });
        f.whenComplete((resp, err) -> {
            try {
                long delay;
                int status = 0;
                if (err != null) {
                    Throwable c = unwrap(err);
                    if (!(c instanceof IOException)) {
                        result.completeExceptionally(c);
                        return;
                    }
                    delay = call.retryDelay((IOException) c, attempt, retries);
                    if (delay < 0) {
                        result.completeExceptionally(call.failed((IOException) c));
                        return;
                    }
                } else {
                    RawResponse raw = toRaw(resp);
                    status = raw.statusCode();
                    if (status >= 200 && status < 300) {
                        result.complete(raw);
                        return;
                    }
                    TrutoException error = errorFor(raw);
                    delay = call.retryDelay(raw, error, retries);
                    if (delay < 0) {
                        result.completeExceptionally(call.failed(error));
                        return;
                    }
                }
                int seen = status;
                later(delay, result, () -> {
                    call.beforeRetry(retries + 1, seen);
                    attempt(call, retries + 1, result);
                });
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
    }

    private static void later(long delayMs, CompletableFuture<RawResponse> result, Runnable task) {
        CompletableFuture.runAsync(() -> {
            if (result.isDone()) {
                return;
            }
            try {
                task.run();
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        }, CompletableFuture.delayedExecutor(delayMs, TimeUnit.MILLISECONDS));
    }

    private static Throwable unwrap(Throwable t) {
        Throwable c = t;
        while ((c instanceof CompletionException || c instanceof ExecutionException) && c.getCause() != null) {
            c = c.getCause();
        }
        return c;
    }

    private static RawResponse toRaw(HttpResponse<byte[]> resp) {
        return new RawResponse(resp.statusCode(), resp.headers().map(), resp.body());
    }

    static TrutoException errorFor(RawResponse r) {
        Object body = null;
        if (r.bodyUnsafe().length > 0) {
            if (r.isJson()) {
                try {
                    body = Json.readTree(r.bodyUnsafe());
                } catch (TrutoDecodeException e) {
                    body = r.bodyAsString();
                }
            } else {
                body = r.bodyAsString();
            }
        }
        String reason = HttpStatus.reason(r.statusCode());
        StringBuilder msg = new StringBuilder("Truto API error: ").append(r.statusCode());
        if (!reason.isEmpty()) {
            msg.append(' ').append(reason);
        }
        String detail = null;
        if (body instanceof JsonNode) {
            JsonNode n = (JsonNode) body;
            for (String k : new String[] {"message", "error", "detail"}) {
                if (n.hasNonNull(k) && n.get(k).isTextual()) {
                    detail = n.get(k).asText();
                    break;
                }
            }
        } else if (body instanceof String && ((String) body).length() <= 200) {
            detail = (String) body;
        }
        if (detail != null && !detail.isEmpty()) {
            msg.append(": ").append(detail);
        }
        return new TrutoException(msg.toString(), r.statusCode(), reason, body, r.headers(), null);
    }
}
