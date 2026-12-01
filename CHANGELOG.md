# Changelog

All notable changes to Bedrock Java are documented here. This project follows
[Semantic Versioning](https://semver.org/). Versions before 2.0.0 were educational
milestones; 2.0.0 is the first release with a deliberate security posture.

## [3.0.1] - 2026-12-01

### Added

- `BedrockApp.acceptBacklog(int)` sets the size of the HTTP accept queue. It must be called before `start()`.
  `BedrockApp.getAcceptBacklog()` returns the current value.
- `BedrockApp.DEFAULT_ACCEPT_BACKLOG` (1024).

### Fixed

- **HTTP accept backlog.** `BedrockApp` created its `HttpServer` with backlog 0, so the JDK's small default queue
  overflowed under bursts of a few hundred simultaneous connections. Each overflow waited for TCP
  retransmission, about one second per round. The default is now 1024 (`BedrockApp.DEFAULT_ACCEPT_BACKLOG`),
  and `app.acceptBacklog(n)` changes it before `start()`. Regression test:
  `AcceptBacklogTest`. Releases up to 3.0.0 keep the old behavior.

### Documentation

- Case study: architecture and request diagrams, ADRs 002 to 004, and a JMH benchmark module (`benchmarks/`).

## [3.0.0] - Rate limiting and test hygiene

Version 3.0.0 is the first release of the 3.x line. It adds the rate limiter from the roadmap's v3.0 and the
work that followed the 2.1.0 release. The breaking change below is the one that matters for upgrades.


### Breaking changes

- **POJO request binding is opt-in.** Request JSON is bound into a POJO only if its class is annotated
  `@BedrockBindable`. Records are unaffected. Migration: review the POJO's fields, add `@BedrockIgnore`
  to anything sensitive, then annotate the class.

### Added

- JWT authentication (HS256), implemented from first principles and marked educational:
  `JwtCodec.sign/verify`, and `app.requireJwt(secret, "/api/")` for a path prefix. The signature is
  checked in constant time; only HS256 is accepted (no `none`); `exp` and `nbf` are enforced; the secret
  must be at least 32 bytes. Failures return a generic HTTP 401 with `WWW-Authenticate: Bearer`.
  Verified claims are available as `ctx.claims()`, and `ctx.header(name)` reads request headers.
- Token-bucket rate limiter: `app.rateLimit(capacity, refillPerSecond)` limits each client IP. Refused
  requests get HTTP 429 with a `Retry-After` header. The limiter is keyed on the TCP peer address and
  ignores `X-Forwarded-For`, which clients can forge. Behind a proxy, enforce the limit at the proxy.
- `Context.remoteAddress()`, the peer IP address.
- `BedrockBindable`: the opt-in annotation above.
- `BedrockJdbc.pooled(url, size)`: an opt-in bounded connection pool (`ConnectionPool`), written in
  about 100 lines so students can read it. `BedrockJdbc.of(url)` keeps one connection per operation.
  `BedrockJdbc` now implements `AutoCloseable`; `close()` releases the pool when there is one.

### Changed

- The `.agents/` working notes were removed from the repository and are now ignored. The committee
  rules moved to `docs/ARCHITECTURAL_COMMITTEE_RULES.md`.
- The playground escapes route data, and the example logs through `BedrockLogger`.
- Tests wait for conditions with a deadline (`Waits.eventually`) instead of fixed sleeps. The example
  tests use a temporary SQLite file. `Application.createApp(http, ws, jdbcUrl)` takes the database URL.

## [2.1.0] - Lifecycle hooks, WebSocket features and hardening

Note: a `v2.0.0` tag already exists on `main` (the first WebSocket release). Version 2.1.0 supersedes it
and includes everything from that release, plus the changes below. The breaking-change list is relative
to 1.x and to the `v2.0.0` tag, as noted per item.

### Added from the v2.0.0 line (merged from `main`)

- `@BedrockInit` and `@BedrockDestroy` lifecycle hooks on managed beans. Destroy runs in reverse order.
- WebSocket subprotocol negotiation: `@BedrockSocket(path = ..., subprotocols = {...})`.
- Query parameters from the upgrade URL: `session.getQueryParam("nick")`.
- Optional RFC 6455 ping heartbeat: `enableHeartbeat(Duration)`.
- Architecture committee and ADR-001 under `docs/`.

 Several of them
change behaviour that 1.x users may depend on. The **Breaking changes** section lists each one
with its migration path.

### Breaking changes

- **Loopback by default.** `BedrockApp.create(port)` and `BedrockWebSocketServer(port)` bind to
  `127.0.0.1`. To accept connections from the network, use `BedrockApp.create("0.0.0.0", port)`.
- **Request bodies are limited to 1 MB.** Larger bodies get HTTP 413. Raise the limit by changing
  `Context.MAX_BODY_BYTES` in your own fork, or handle `BedrockPayloadTooLargeException`.
- **WebSocket messages are limited to 1 MB**, fragments included (was 16 MB). Larger messages are
  closed with status 1009. Set a different limit with `enableWebSockets(port, maxConnections, maxMessageBytes)`.
- **WebSocket idle timeout is 5 minutes.** Connections silent for longer are closed. Change it with
  `getWebSocketServer().setTimeouts(handshake, idle)`.
- **Browser WebSocket origins are checked.** A page from a different host gets HTTP 403. Allow
  extra origins with `getWebSocketServer().allowOrigins(...)`.
- **HTTP 500 responses hide exception messages** by default. Use `exposeErrorDetails(true)` in development.
- **Duplicate routes fail at startup.** Registering the same method and path twice throws
  `BedrockException` instead of silently replacing the first handler.
- **Routing uses the raw (percent-encoded) path.** Path parameters are decoded after matching, so
  `%2F` no longer changes the number of segments.
- **Strict JSON.** Leading zeros, invalid escapes, a bare `1.` or `1e`, and raw control characters
  inside strings are rejected with HTTP 400.
- **Ambiguous IoC dependencies fail.** When more than one registered class implements an interface
  and no binding is declared, the container throws instead of picking one at random.
- **Developer tools can be disabled** with `devTools(false)`; they are on by default.

### Added

- WebSocket watchdog: handshake timeout (10 s) and idle timeout (5 min).
- WebSocket connection limit (1024 by default); extra clients receive HTTP 503.
- Per-session outbound queue with a writer thread. Broadcasts never wait on a slow client; a client
  more than 1024 frames behind is closed.
- Origin check on WebSocket handshakes (same host, or explicitly allowed origins).
- `@BedrockIgnore` to exclude fields from JSON serialization and binding.
- HTTP request and response time limits (10 s / 30 s) on the JDK HTTP server.
- `BedrockJson` rejects cyclic object graphs and writes `NaN` and infinity as `null`.
- Malformed JSON, wrong JSON types and bad numbers return HTTP 400 with the reason.
- Controller bodies are read once per request, however many DTO parameters there are.

### Fixed

- One WebSocket client could make the server buffer up to 16 MB per connection; messages are now capped at 1 MB.
- Oversized WebSocket handshake headers now get a 400 response instead of a silent close.
- Session registration happens before the 101 response, so a client that sees the upgrade can
  always find its session.
- Cyclic object graphs in JSON serialization no longer overflow the stack; they fail with a clear message.
- Wildcard CORS removed from the example application.
- Chat example: clients can no longer forge `[System]` lines, and nicknames and messages are length-limited.

### Build

- JUnit and Mockito versions are managed in the parent POM.
- Version bumped to 2.1.0 across all modules.

## [1.3.0]

- Zero-dependency JDBC engine (`BedrockJdbc`, `RowMapper`) and the repository pattern.
- SQLite persistence in `bedrock-example`.
- `app.registerInstance(...)` for pre-configured beans.

## [1.2.0]

- Typed validation (`ctx.paramAsInt`, `ctx.queryParamAsInt`) and `BedrockValidationException`.
- Interface inversion in the IoC container (`app.bind(...)`).
- Global exception handling with RFC 7807 Problem Details (`app.onError`).

## [1.1.0]

- Full REST verbs with `@BedrockGet`, `@BedrockPost`, `@BedrockPut`, `@BedrockDelete`, `@BedrockPatch`.
- Native JSON engine (`BedrockJson`) with records and POJO binding.
