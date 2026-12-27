# Truto Java SDK

Java client for the [Truto](https://truto.one) REST API: integrated accounts,
integrations, sync jobs and the rest of the admin API, plus the unified,
proxy, custom and MCP data-plane APIs.

- Java 11+, one runtime dependency (Jackson databind), HTTP via `java.net.http`.
- Immutable, thread-safe client with retries, timeouts and cursor pagination.
- Typed models generated from Truto's OpenAPI spec; dynamic `TrutoRecord`s
  for integration-specific payloads.

## Install

Maven:

```xml
<dependency>
  <groupId>one.truto</groupId>
  <artifactId>truto-java-sdk</artifactId>
  <version>0.2.0</version>
</dependency>
```

Gradle:

```kotlin
implementation("one.truto:truto-java-sdk:0.2.0")
```

Requires Java 11 or later. The only runtime dependency is Jackson.

Guide: <https://truto.one/docs/sdks/java>.

## Quick start

```java
import one.truto.sdk.TrutoClient;
import one.truto.sdk.models.IntegratedAccountResponse;

TrutoClient truto = TrutoClient.builder()
    .token(System.getenv("TRUTO_API_TOKEN"))
    .build();

for (IntegratedAccountResponse account : truto.integratedAccounts().list()) {
    System.out.println(account.getId() + " " + account.getStatus());
}
```

Create one client and share it; it is safe to use from many threads.

### Client options

```java
TrutoClient truto = TrutoClient.builder()
    .token(token)                              // required
    .baseUrl("https://api.truto.one")          // default
    .timeout(Duration.ofSeconds(30))           // default, per request
    .maxRetries(3)                             // default
    .defaultRetryAfter(Duration.ofSeconds(10)) // 429 without Retry-After
    .httpClient(myHttpClient)                  // optional custom java.net.http.HttpClient
    // .safeToRetry(true)                      // can make a record twice: set it per call instead
    .onRetry((retry, status) -> log.warn("retry {} after {}", retry, status))
    .onRateLimited((seconds, retries) -> log.warn("rate limited for {}s", seconds))
    .build();
```

## Resources

Each resource is an accessor on the client: `truto.integratedAccounts()`,
`truto.integrations()`, `truto.tenants()`, `truto.syncJobs()`,
`truto.webhooks()`, `truto.logs()`, `truto.analytics()`, ... Standard methods
are `list`, `get`, `create`, `update` (PATCH) and `delete`; resources add their
own (`integratedAccounts().refreshCredentials(id)`,
`integrations().install(id)`, `syncJobCronTriggers().schedule(id)`, ...).

Every method has a short form and a long form taking a query map and
`RequestOptions`:

```java
truto.integratedAccounts().get(id);
truto.integratedAccounts().get(id, Query.of("expand", "integration"), RequestOptions.builder().maxRetries(0).build());
```

Query maps are plain `Map<String, Object>`; `Query` is a small builder that is
itself a map. Nested maps and lists are encoded the way Truto expects
(`filter[status]=open`, `ids[0]=a`).

`truto.logs().list(...)` needs a `log_type` query parameter (the server rejects
requests without it).

## Pagination

`list` methods return a `Pager<T>`. Nothing is fetched until you use it.

```java
Pager<IntegratedAccountResponse> accounts = truto.integratedAccounts().list(Query.of("limit", 100));

for (IntegratedAccountResponse a : accounts) { ... }        // lazy, all pages
List<IntegratedAccountResponse> all = accounts.toList();   // everything
Optional<IntegratedAccountResponse> one = accounts.first();
accounts.stream().filter(...).limit(10).forEach(...);       // lazy stream

while (accounts.hasNextPage()) {                            // page by page
    Page<IntegratedAccountResponse> page = accounts.nextPage();
    page.items(); page.nextCursor();
}
```

Your query map is copied, never modified.

## Unified API with pagination

```java
Pager<TrutoRecord> contacts = truto.unifiedApi()
    .list("crm", "contacts", integratedAccountId, Query.of("limit", 50));

for (TrutoRecord contact : contacts) {
    System.out.println(contact.getString("first_name"));
}

TrutoRecord created = truto.unifiedApi().create("crm", "contacts", integratedAccountId,
    new TrutoRecord().with("first_name", "Ada").with("last_name", "Lovelace"));
```

The integrated account ID is sent as `integrated_account_id`. Also available:
`get`, `update`, `delete`, `customMethod`, `meta`, `modelMeta`, and async
variants (`getAsync`, `createAsync`, `updateAsync`, `deleteAsync`,
`customMethodAsync`, `listPageAsync`) that return `CompletableFuture`.

## Proxy and custom APIs

```java
TrutoRecord ticket = truto.proxyApi().get("tickets", integratedAccountId, "123");

TrutoRecord result = truto.customApi().post("reports/run", integratedAccountId, Map.of("year", 2026));

// Non-JSON responses (files): use the raw variant.
RawResponse file = truto.customApi().requestRaw("GET", "files/42/download", integratedAccountId, null, null, null);
byte[] bytes = file.body();
```

`customApi().request(method, path, accountId, body, query, options, JsonNode.class)`
handles endpoints that return a JSON array.

## Typed decode

Data-plane calls return `TrutoRecord` (a `Map<String, Object>`). Decode into
your own types with a `Class<T>` overload, `TrutoRecord.as`, or `Pager.map`:

```java
public class Contact {
    public String id;
    @JsonProperty("first_name") public String firstName;
}

Contact c = truto.unifiedApi().get("crm", "contacts", accountId, "c1", null, null, Contact.class);
Pager<Contact> all = truto.unifiedApi().list("crm", "contacts", accountId, null, null, Contact.class);
Contact again = record.as(Contact.class);
```

Generated models decode leniently: unknown fields are ignored, missing fields
stay `null`, and enum values the SDK does not know are kept (`status.value()`,
`status.isKnown()`). Union types (`IntegrationPagination`, `Log`, ...) wrap
the raw JSON and decode on demand: `pagination.asIntegrationPagePagination()`.

## Errors

Invalid arguments, such as an empty ID or a missing token, throw
`IllegalArgumentException`. Every API and network failure is a
`TrutoException` (unchecked):

```java
try {
    truto.integratedAccounts().get("missing");
} catch (TrutoTimeoutException e) {        // status 408, never retried
} catch (TrutoTransportException e) {      // no response (connection refused, ...)
} catch (TrutoDecodeException e) {         // 2xx body did not fit the type
} catch (TrutoException e) {
    e.isUnclearWrite(); // a write that may have gone through: check first
    e.getStatusCode();  e.getStatusText();
    e.getBody();        // JsonNode for JSON bodies, String otherwise
    e.getJsonBody();    e.getHeaders();
    e.isNotFound();     e.isRateLimited();  e.isUnauthorized();
}
```

`isUnclearWrite()` works on all of these types; see
[Retries and timeouts](#retries-and-timeouts).

Async methods complete exceptionally with the same exceptions (wrapped in
`CompletionException` by `join()`).

## Retries and timeouts

What the SDK does after a failed call depends on the answer, and on whether
the call reads or writes:

| Answer | A read | A write |
|---|---|---|
| 429, 425 | repeated after `Retry-After` | repeated after `Retry-After`, with the limit below |
| 409 | repeated | repeated |
| 408, 502, 503, 504, a broken connection | repeated | not repeated |
| Nothing was sent (the connection was refused) | repeated | repeated |
| The SDK's own timeout, a 2xx it cannot read | not repeated | not repeated |

After an answer of the third row, a write may have gone through and only its
answer was lost. Sending it again can make the record twice. So the SDK
throws, `isUnclearWrite()` is true, and the message says "This write may have
gone through, so the record may already exist. Check before you send it
again." The same goes for any other 5xx, the SDK's own timeout and a 2xx it
cannot read.

A read is a `GET`, `HEAD` or `OPTIONS`, a unified or proxy method named
`list`, `get` or `download`, and the MCP calls `initialize` and `tools/list`.
Every other call is a write, also a batch request or a `POST` that only
searches. Set `safeToRetry(true)` on a call that is safe to send twice:

```java
RequestOptions search = RequestOptions.builder()
    .safeToRetry(true)
    .build();
```

- **`safeToRetry(true)` on a create can make the record twice.** The client
  builder has the option too, for every call. Prefer the single call: on the
  client, `true` covers creates as well. Without an `Idempotency-Key` that the
  API reads for that call, such a write counts as a read: when it fails,
  `isUnclearWrite()` is false and the message has no warning, unless the
  answer itself has `"truto_write_result": "unclear"`.
- `safeToRetry(false)` makes a call count as a write. A `list`, `get` or
  `download` that an override points at an address that writes still counts as
  a read, because the SDK sees only its name. Set `safeToRetry(false)` or
  `noRetry()` on it.
- **The limit of a repeat after a 429 or 425:** some writes make several
  requests to the app. Such a call can get a 429 for a later request, after an
  earlier one already wrote. The API does not say so yet, so the SDK repeats
  the whole call, and the first part can be written twice. If that would do
  harm, set `noRetry()` on the call.
- An error answer that has `"truto_write_result": "unclear"` in its body is
  not repeated, whatever its status, unless you set `safeToRetry(true)`.
- `webhooks().test`, `observabilityDestinations().test` and
  `integratedAccounts().createMcpServer` are sent once, whatever the answer.
- The JDK's own `HttpClient` can also send a request again. Do not set the
  system property `jdk.httpclient.enableAllMethodRetry`: it makes the JDK
  repeat writes on a broken connection, and the SDK cannot see that.

A 429 waits for `Retry-After` seconds, or the default retry-after without the
header. A 425 waits for `Retry-After` when it has one. Everything else uses
exponential backoff with full jitter (500 ms base, 10 s cap). Per request:

```java
RequestOptions opts = RequestOptions.builder()
    .timeout(Duration.ofSeconds(5))
    .maxRetries(1)
    .retryStatusCodes(500)          // in addition to the defaults; a 5xx repeats reads only
    .noRetry()                      // or disable retries entirely
    .header("X-Request-Id", "abc")
    .onRetry((retry, status) -> {})
    .onRateLimited((seconds, retries) -> {})
    .build();
```

### Idempotency keys

A write with an `Idempotency-Key` header is also sent once after an unclear
answer. To repeat it, set `safeToRetry(true)` with the key. The API reads the
key on creates, updates and custom methods of the unified and proxy APIs and on
batch requests, and ignores it elsewhere (deletes, the custom API, webhooks).

A key makes a second record less likely. It does not rule one out:

- For 24 hours, a call with the same key gets the stored first answer, errors
  too: a stored 502 comes back.
- A repeat that is sent while the first call still runs, or soon after it, may
  run again.

After an unclear answer, look the record up first. If it is not there, send the
call with a new key.

### Cancelling

Cancelling the future of `truto.http().sendAsync` stops any further retries.
Cancelling the future of another async method does not: its call goes on. A
write you cancel may still go through.

## Endpoints the SDK does not wrap

```java
TrutoRecord r = truto.http().request("GET", "some/new-endpoint", query, null, null, TrutoRecord.class);
```

## Regenerating models

Models in `src/main/java/one/truto/sdk/models` are generated from
`spec/openapi.json` (files with a `DO NOT EDIT` header; `TrutoRecord` is
hand-written). After updating the spec:

```bash
python3 codegen/normalize_spec.py spec/openapi.json spec/overlay.json > codegen/models.json
python3 codegen/generate_java.py codegen/models.json src/main/java/one/truto/sdk/models
mvn verify
```

Where the published spec doesn't match what the API returns, the fix lives
in `spec/overlay.json`, an [OpenAPI Overlay](https://spec.openapis.org/overlay/v1.0.0)
applied before generation. For example, a resource method's `body` is a
`JsonNode`, because some integrations send a JSON array there.

Both scripts need only the Python 3 standard library. Generated files for
models that disappear from the spec are deleted.

## Development

```bash
mvn verify      # compiles with -Xlint:all and runs the tests (no network)
```

Examples live in `examples/`; they are plain Java files using the SDK.

## License

MIT, see [LICENSE](LICENSE).
