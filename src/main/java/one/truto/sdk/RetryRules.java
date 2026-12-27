package one.truto.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * What a call does, as far as its method, path and body show: whether it only reads, whether the
 * API honours an {@code Idempotency-Key} on it, and whether it must never go out twice.
 */
final class RetryRules {
    private static final Set<String> READ_METHODS =
            Collections.unmodifiableSet(new HashSet<>(Arrays.asList("list", "get", "download")));
    private static final Set<String> MCP_READS =
            Collections.unmodifiableSet(new HashSet<>(Arrays.asList("initialize", "tools/list")));

    /** The call only reads, so it is safe to send again. */
    final boolean read;
    /** The API keeps the first answer to this call for its {@code Idempotency-Key}. */
    final boolean keyed;
    /** Sent once, whatever the answer and whatever the caller allows. */
    final boolean once;
    /** The call makes no record, so its error does not speak of one. */
    final boolean noRecord;

    private RetryRules(boolean read, boolean keyed, boolean once, boolean noRecord) {
        this.read = read;
        this.keyed = keyed;
        this.once = once;
        this.noRecord = noRecord;
    }

    /**
     * Reads the rules off a request.
     *
     * @param method HTTP method
     * @param path path relative to the base URL; may have a leading slash and a query string
     * @param body the JSON body, or null for none
     * @param hasKey whether the request has a non-empty {@code Idempotency-Key} header
     */
    static RetryRules of(String method, String path, byte[] body, boolean hasKey) {
        String verb = method.toUpperCase(Locale.ROOT);
        String[] s = segments(path);
        boolean post = verb.equals("POST");
        boolean postRead = post && (isReadMethod(s) || isMcpRead(s, body));
        boolean read = postRead || verb.equals("GET") || verb.equals("HEAD") || verb.equals("OPTIONS");
        boolean data = s.length > 1 && (s[0].equals("unified") || s[0].equals("proxy"));
        boolean batch = s.length == 1 && s[0].equals("batch-request");
        boolean keyed = hasKey && !postRead
                && ((data && (post || verb.equals("PATCH"))) || (batch && post));
        boolean test = post && ((s.length == 2 && s[0].equals("webhook") && s[1].equals("test"))
                || (s.length == 3 && s[0].equals("observability-destination") && s[2].equals("test")));
        boolean mcpServer = post && s.length == 3 && s[0].equals("integrated-account") && s[2].equals("mcp");
        return new RetryRules(read, keyed, test || mcpServer, test);
    }

    /**
     * A custom method named list, get or download. The number of segments has to match exactly:
     * {@code POST proxy/list} creates a record of a resource that is named "list".
     */
    private static boolean isReadMethod(String[] s) {
        int length = s[0].equals("proxy") ? 3 : s[0].equals("unified") ? 4 : -1;
        return s.length == length && READ_METHODS.contains(s[length - 1]);
    }

    /** One JSON-RPC object. A JSON-RPC batch can hold a tool call, so it counts as a write. */
    private static boolean isMcpRead(String[] s, byte[] body) {
        if (s.length != 2 || !s[0].equals("mcp") || body == null) {
            return false;
        }
        JsonNode rpc = Json.readTree(body);
        JsonNode method = rpc.isObject() ? rpc.get("method") : null;
        return method != null && method.isTextual() && MCP_READS.contains(method.asText());
    }

    /** The path's segments, without the query; none that match when one of them is empty. */
    private static String[] segments(String path) {
        String p = path.startsWith("/") ? path.substring(1) : path;
        String[] s = p.split("[?#]", 2)[0].split("/", -1);
        return Arrays.asList(s).contains("") ? new String[] {""} : s;
    }
}
