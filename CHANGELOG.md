# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses
[Semantic Versioning](https://semver.org/).

## [0.2.0] - 2026-12-27

**Upgrade if you create or change records with this SDK.** Version 0.1.0 sent a
write again after a lost answer, and that could make a record twice.

### Changed

- **A write is no longer sent again when its answer leaves open whether it went
  through:** after a 408, 502, 503 or 504, a broken connection, or an answer
  with `"truto_write_result": "unclear"`. You get the error at once instead.
  This holds with an `Idempotency-Key` too. Reads are repeated as before.
- A write is still sent again after a 409, 425 or 429, and when the connection
  was refused and nothing was sent. The limit: some writes make several
  requests to the app, and a 429 or 425 can come after an earlier one already
  wrote. The SDK repeats the whole call, so the first part can be written twice.
  If that would do harm, set `noRetry()` on the call.
- Status codes of 500 and up that you add with `retryStatusCodes` repeat only
  reads.
- The error of such a write now says "This write may have gone through, so the
  record may already exist. Check before you send it again." The message is
  longer than before, so do not compare it with a fixed text. Any other 5xx, a
  timeout and a 2xx the SDK cannot read get the same text on a write.
- `webhooks().test`, `observabilityDestinations().test` and
  `integratedAccounts().createMcpServer` are sent once, whatever the answer.
- A read is not repeated either when its answer has
  `"truto_write_result": "unclear"`.
- A 425 waits for `Retry-After` when the answer has one.
- `onRetry` is not called for a write that is not sent again.

### Added

- `RequestOptions.builder().safeToRetry(true)` repeats a call like a read. Use
  it for a `POST` that only searches. On a create it can make the record twice.
  Without an `Idempotency-Key` that the API reads for that call, such a write
  counts as a read: when it fails, `isUnclearWrite()` is false and the message
  has no warning, unless the answer itself has
  `"truto_write_result": "unclear"`. `safeToRetry(false)` makes a call count as
  a write.
- `TrutoClient.builder().safeToRetry(...)` sets the same for every call. Prefer
  the single call: with `true`, creates are repeated too.
- `TrutoException.isUnclearWrite()` is true when a write may have gone through.

### Upgrading

- Handle `isUnclearWrite()`: look the record up, and send the write again only
  when it is not there. Use a new `Idempotency-Key` if you sent one.
- If you relied on repeats of a call that is safe to send twice, set
  `safeToRetry(true)` on that call.

## [0.1.0] - 2026-11-05

### Added

- `TrutoClient` with a builder (token, base URL, timeout, retries, default
  Retry-After, custom `HttpClient`, retry and rate-limit hooks). Immutable and
  thread-safe; built on `java.net.http.HttpClient`.
- Retries on 408, 409, 425, 429, 502, 503 and 504 and on connection errors,
  honouring `Retry-After` for 429 and using exponential backoff with full
  jitter otherwise. Per-request overrides through `RequestOptions`.
- `TrutoException` with status, status text, parsed body and headers, plus
  `TrutoTimeoutException`, `TrutoTransportException` and
  `TrutoDecodeException`.
- Cursor pagination through `Pager<T>` (lazy `Iterable`, `stream()`,
  `toList()`, `first()`, `nextPage()`, `pages()`, `map()`).
- Query strings encoded exactly like the TypeScript SDK (`qs.stringify` with
  sorted keys), with a `Query` builder.
- Resources for the admin API (integrated accounts, integrations, tenants,
  sync jobs, workflows, webhooks, datastores, logs, analytics and more) and
  the data-plane APIs (unified, proxy, custom, MCP), with `...Async` variants
  returning `CompletableFuture` for the unified, proxy and custom APIs.
- 475 model classes generated from Truto's OpenAPI spec, with lenient
  decoding, open enums and union wrappers.

### Notes

- A resource method's `body` (`IntegrationResourceMethod`, `EnvironmentIntegrationResourceMethod`) is a `JsonNode`, because live integrations send arrays there as well as objects.
- Fixes to the published spec live in `spec/overlay.json` (OpenAPI Overlay), applied when regenerating models.
