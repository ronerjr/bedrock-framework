<div align="center">
  <h1>🦖 Bedrock Java</h1>
  <p><b>Learn to walk on the JVM before piloting spaceships like Spring and Quarkus.</b></p>
  
  [![Java 21](https://img.shields.io/badge/Java-21-blue.svg)](https://jdk.java.net/21/)
  [![Zero Dependencies](https://img.shields.io/badge/Dependencies-0-success.svg)](#)
  [![Virtual Threads](https://img.shields.io/badge/Project-Loom-orange.svg)](#)
</div>

---

## 📖 About Bedrock

Bedrock Java is a minimalist, educational web framework built from scratch in **Java 21**, designed to demystify how modern enterprise frameworks work under the hood. 

We strictly enforce **Zero runtime dependencies**. No Spring, no Tomcat, no Netty, no Jackson, no SLF4J. Everything you see is built using fundamental Java standard library building blocks. If you master Bedrock, you master the JVM.

### 🏛️ Architectural Committee & Canon Literature
Every design decision in Bedrock is reviewed by our **[Architectural Committee](docs/ARCHITECTURAL_COMMITTEE.md)** across 4 core seats:
- **JVM, Concurrency & Low-Level** (Brian Goetz, JEP 444 Loom, JVM Spec)
- **Software Design & SOLID** (GoF, Uncle Bob, Joshua Bloch)
- **Networking Protocols & IETF** (RFC 6455 WebSockets, RFC 9110 HTTP/1.1, RFC 7807)
- **Technical Pedagogy & DevExperience** (John Ousterhout, Zero-Magic Principle)

See our [Architectural Decision Records (ADRs)](docs/adr/) for documented trade-offs.

---

## 🗺️ Architecture at a Glance

Bedrock is one Java library (`bedrock-core`) with no runtime dependencies. Your application is the only other
box in the picture. The diagram below is the container view (C4 level 2): what runs in the JVM and how the
parts talk to each other.

```mermaid
flowchart LR
    client["Client<br/>(browser, curl, another service)"]
    db[("Database<br/>(SQLite, PostgreSQL, ...)")]

    subgraph jvm["JVM 21 (your application)"]
        direction TB
        subgraph core["bedrock-core (zero runtime dependencies)"]
            http["HTTP server<br/>com.sun.net.httpserver<br/>virtual thread per request"]
            ws["WebSocket server<br/>NIO, RFC 6455<br/>own port"]
            router["Router<br/>method + raw path"]
            pipeline["Pipeline<br/>before → handler → after → flush"]
            ioc["IoC container<br/>constructor injection,<br/>cycle detection (DFS)"]
            json["BedrockJson<br/>own parser and writer"]
            jdbc["BedrockJdbc<br/>query, update, optional pool"]
            guards["Guards<br/>JWT HS256, rate limit,<br/>body size limit"]
        end
        app["Your code<br/>@BedrockController, @BedrockComponent,<br/>@BedrockSocket"]
    end

    client -- "HTTP" --> http
    client -- "WebSocket" --> ws
    http --> router --> pipeline
    pipeline --> guards
    pipeline --> app
    ws --> app
    app --> ioc
    app --> json
    app --> jdbc
    jdbc --> db
```

### Request lifecycle

What happens between the first byte and the response, for one HTTP request. The `Context` buffers the response;
it reaches the socket only at the final `flush()`:

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant S as HttpServer (JDK)
    participant B as BedrockApp
    participant M as Before middlewares
    participant R as Router
    participant H as Your handler
    participant A as After middlewares

    C->>S: HTTP request
    S->>B: exchange (virtual thread)
    B->>B: new Context(exchange, pathParams)
    B->>M: run in registration order
    alt a middleware throws
        M-->>B: exception
        B->>B: handleException → 400 / 401 / 413 / 429 / 500
    else all pass
        B->>R: findHandler(method, rawPath)
        alt no route
            R-->>B: none → 404
        else route found
            R-->>B: handler
            B->>H: handler(ctx)
            H-->>B: ctx.ok(...) / ctx.created(...) (buffered)
        end
    end
    B->>A: run after middlewares
    B->>S: ctx.flush() (status, headers, body)
    S-->>C: HTTP response
```

### Inside the IoC container

Constructor injection resolves dependencies depth-first. A class is in the `resolving` set while its own
dependencies are being resolved, so a cycle is detected the moment it closes:

```mermaid
flowchart TD
    start(["resolve class X"]) --> known{"instance already created?"}
    known -- yes --> done(["return the instance"])
    known -- no --> iface{"X is an interface?"}
    iface -- yes --> bound{"bind(X, Impl) or<br/>exactly one implementation?"}
    bound -- "several implementations" --> ambiguous(["BedrockException: Ambiguous dependency"])
    bound -- "none" --> missing(["BedrockException: Could not resolve dependency for interface"])
    bound -- yes --> registered
    iface -- no --> registered{"registered with app.register?"}
    registered -- no --> notreg(["BedrockException: Could not resolve dependency"])
    registered -- yes --> cycle{"X in resolving?"}
    cycle -- yes --> loop(["BedrockException: Circular dependency detected"])
    cycle -- no --> resolve["add X to resolving,<br/>resolve each constructor parameter"]
    resolve --> create["create instance, run @BedrockInit,<br/>remove X from resolving"]
    create --> done
```

The design choices behind these diagrams are recorded as ADRs in [`docs/adr/`](docs/adr/).

---

## 🚀 Getting Started

### 1. Build the Framework
Clone the repository and install it locally using Maven:
```bash
mvn clean install
```

### 2. Create your App
Add the core dependency to your project's `pom.xml`:
```xml
<dependency>
    <groupId>io.github.ronerjr</groupId>
    <artifactId>bedrock-core</artifactId>
    <version>3.0.1</version>
</dependency>
```

### 3. Write Code
Bedrock uses Constructor Injection and the Reflection API to make your life easy, just like the big frameworks, but without the opaque magic.

**The Service Interface & Implementation (SOLID 'D'):**
```java
public interface IUserService {
    List<UserResponse> findAll();
    UserResponse findById(String id);
    UserResponse create(CreateUserRequest req);
}

@BedrockComponent
public class UserService implements IUserService {
    public UserResponse findById(String id) {
        return new UserResponse(id, "Ada Lovelace", "JVM Expert");
    }
    // ...
}
```

**The Controller (Web Layer):**
```java
@BedrockController
public class UserController {
    
    // Inversion of Control: depends on interface, not concrete class!
    private final IUserService userService;
    
    public UserController(IUserService userService) {
        this.userService = userService;
    }

    @BedrockGet("/api/users")
    public List<UserResponse> listUsers() {
        return userService.findAll();
    }

    @BedrockGet("/api/users/{id}")
    public void getUser(Context ctx) {
        // Typed validation: throws BedrockValidationException (HTTP 400) if not an integer!
        int id = ctx.paramAsInt("id");
        UserResponse user = userService.findById(String.valueOf(id));
        if (user == null) {
            throw new UserNotFoundException(String.valueOf(id));
        }
        ctx.ok(user);
    }

    // Automatic JSON deserialization into Java Records & 201 Created by default!
    @BedrockPost("/api/users")
    public UserResponse createUser(CreateUserRequest req) {
        return userService.create(req);
    }
}
```

**The Application (Entrypoint):**
```java
public class Application {
    public static void main(String[] args) {
        BedrockApp.create(8080)
            .before(ctx -> BedrockLogger.info("HTTP", "Incoming request: " + ctx.path()))
            .after(ctx -> ctx.setHeader("X-Powered-By", "Bedrock-Java-21"))
            .get("/api/ping", ctx -> ctx.ok("pong"))
            
            // 1. Interface Inversion (IoC)
            .bind(IUserService.class, UserService.class)
            
            // 2. Global Exception Handling (RFC 7807 Problem Details fallback)
            .onError(UserNotFoundException.class, (ctx, ex) -> {
                ctx.notFound(Map.of("error", ex.getMessage(), "status", 404));
            })
            
            // 3. Explicit Component Registration
            .register(UserService.class, UserController.class)
            .start();
    }
}
```

### 4. Run & Test!
Run your `Application` main method from your IDE or via terminal. Bedrock will boot instantly using Virtual Threads.

Visit the built-in Developer Experience UI on your browser:
🔗 **http://localhost:8080/bedrock/ui**

There, you can inspect all your registered routes (GET, POST, PUT, DELETE) and send test HTTP requests with JSON payloads seamlessly!

### 5. See it in Action (The Request Lifecycle)
When you run the application and make a GET request to `/api/users/1`, here is the beautiful output you will see in your terminal. Notice how the IoC maps the beans, the Router registers the paths, and the `Before Middleware` intercepts the request:

```text
[INFO] [ROUTER] Route registered: GET /bedrock/ui
[INFO] [ROUTER] Route registered: GET /bedrock/api/routes
[INFO] [ROUTER] Route registered: GET /api/ping
[INFO] [BEDROCK-IOC] Mapped bean: 'UserService'
[INFO] [BEDROCK-IOC] Mapped bean: 'UserController'
[INFO] [ROUTER] Route registered: GET /api/users
[INFO] [ROUTER] Route registered: GET /api/users/{id}
[INFO] [ROUTER] Route registered: POST /api/users
[INFO] [ROUTER] Route registered: PUT /api/users/{id}
[INFO] [ROUTER] Route registered: DELETE /api/users/{id}
 ____           _                _
|  _ \         | |              | |
| |_) | ___  __| |_ __ ___   ___| | __
|  _ < / _ \/ _` | '__/ _ \ / __| |/ /
| |_) |  __/ (_| | | | (_) | (__|   <
|____/ \___|\__,_|_|  \___/ \___|_|\_\

[INFO] [SYSTEM] 🦖 Bedrock Java Framework running at full speed on Virtual Threads!
[INFO] [SYSTEM] 🔗 Playground UI: http://localhost:8080/bedrock/ui
---------------------------------------------------------
[LOG] 🪵 Request intercepted at: /api/users/1
```

And the client seamlessly receives the JSON response with the headers injected by the `After Middleware`:

```http
HTTP/1.1 200 OK
X-powered-by: Bedrock-Java-21
Content-type: application/json; charset=UTF-8

{
  "id": "1",
  "name": "Ada Lovelace",
  "level": "JVM Expert"
}
```

---

### 6. Network Exposure & Limits (Secure Defaults)
Bedrock is secure by default. Each limit below can be changed explicitly:

| Setting | Default | How to change |
|---------|---------|---------------|
| HTTP and WebSocket bind address | `127.0.0.1` (loopback only) | `BedrockApp.create("0.0.0.0", 8080)` to accept connections from the network |
| Request body size | 1 MB (`Context.MAX_BODY_BYTES`); larger bodies get HTTP 413 | Change the constant, or handle `BedrockPayloadTooLargeException` yourself |
| Malformed JSON or wrong value types | HTTP 400 with the reason, never a 500 | Automatic |
| Error detail in HTTP 500 responses | Generic message; the cause is logged on the server | `app.exposeErrorDetails(true)` for local development only |
| HTTP request / response time | 10 s to receive a request, 30 s to send a response (JDK HTTP server) | `-Dsun.net.httpserver.maxReqTime` / `maxRspTime` on the command line |
| WebSocket simultaneous connections | 1024; extra clients get HTTP 503 | `app.enableWebSockets(8081, maxConnections, maxMessageBytes)` |
| WebSocket message size | 1 MB, fragments included; larger messages close with status 1009 | Same call as above |
| WebSocket handshake / idle timeout | 10 s to complete the upgrade; 5 min without inbound bytes | `app.getWebSocketServer().setTimeouts(handshake, idle)` |
| WebSocket browser origins | Same host name as the endpoint (any port); anything else gets HTTP 403 | `app.getWebSocketServer().allowOrigins("https://app.example")` |
| WebSocket slow consumers | A client more than 1024 frames behind is closed; broadcasts never wait for it | Built in |
| HTTP accept backlog (pending connections) | 1024 since 3.0.1 (`BedrockApp.DEFAULT_ACCEPT_BACKLOG`); 3.0.0 and earlier use the JDK's small default. A small queue makes a burst wait for TCP retransmission, about 1 s per round; see [ADR 002](docs/adr/0002-threads-virtuais-por-requisicao.md) | `app.acceptBacklog(n)`, before `app.start()` |
| Authentication (JWT HS256) | Off; `app.requireJwt(secret, "/api/")` protects a path prefix with 401 for missing or invalid tokens | Load the secret (≥ 32 bytes) from an environment variable. Educational implementation: see the note in `JwtCodec` |
| Request rate per client IP | Off | `app.rateLimit(20, 5)`: bursts of 20, then 5 requests per second; refused requests get 429 with `Retry-After` |
| Developer tools (`/bedrock/ui`, `/bedrock/api/routes`) | Enabled | `app.devTools(false)` returns 404 for both routes |

Hiding fields from JSON: annotate a field with `@BedrockIgnore` to exclude it from both
serialization and binding. Use it for password hashes and internal columns.

```java
public class Account {
    public String username;
    @BedrockIgnore
    private String passwordHash;   // never returned, never bound from a request
}
```

```java
BedrockApp.create("0.0.0.0", 8080)    // reachable from other machines
    .devTools(false)                  // hide the playground in production
    .enableWebSockets(8081, 500, 64 * 1024)
    .start();
```

---

## 🧠 Architectural Masterpieces (What you will learn)

### 🧬 Graph-Based Dependency Injection
The IoC (`BedrockContainer`) resolves dependencies recursively using Constructor Injection. It enforces immutability and features a cognitive shield: **Circular Dependency Detection**. If your beans depend on each other infinitely, Bedrock catches it and prevents a `StackOverflowError`.

### ⛔ Stopping a request in a Before Middleware
A `Middleware` stops a request by throwing an exception, not by writing an error response. Writing one and
returning lets the Handler run, and its response overwrites yours:

```java
// import com.bedrock.exception.BedrockAuthException;
app.before(ctx -> {
    if (ctx.header("Authorization") == null) {
        throw new BedrockAuthException("Missing token.");   // stops the request: 401
    }
    // ctx.badRequest("...") and return would NOT stop it: the Handler still runs.
});
```

Middlewares that only add data (a header, a request id) can return normally.

### 🛡️ State/Buffer Pattern & AfterMiddlewares
The HTTP `Context` does not write directly to the network when you call `ctx.ok()`. It buffers the state. This allows powerful `AfterMiddlewares` to intercept the response and inject global headers (like CORS or `X-Powered-By`) right before flushing the bytes to the client.

### 📦 Pure Java 21 JSON Engine (`BedrockJson`)
No Jackson, no Gson. Bedrock features a handcrafted **Recursive Descent JSON Parser** and Serializer built purely with Java 21 components. It maps JSON directly to modern **Java Records** (using canonical constructors) and classic POJOs via reflection.

### 🌐 Multi-Verb REST Routing & Auto DTO Binding
Support for `@BedrockGet`, `@BedrockPost`, `@BedrockPut`, `@BedrockDelete`, and `@BedrockPatch`. Controller methods can either receive `Context ctx` or declare the request DTO directly as a parameter for automatic JSON body deserialization.

### 🧵 Pure Virtual Threads (Project Loom)
No thread pools, no OS blocking. The internal HTTP server (`com.sun.net.httpserver.HttpServer`) is natively coupled with `Executors.newVirtualThreadPerTaskExecutor()`. Every request gets its own featherweight Virtual Thread.

### 💖 Actionable Exceptions (Developer Experience)
Tired of unreadable stack traces? Bedrock exceptions are inspired by Spring's `FailureAnalyzer`. When things break, the framework prints a beautiful ASCII banner explaining the **Reason** and providing a clear **Action** to fix it.

```text
**************************************************************
🦖 BEDROCK FATAL ERROR: Framework execution halted
**************************************************************
[Reason]: Could not resolve dependency 'UserService'.

[Action Required]: 
Ensure that 'UserService' is passed to app.register(...)
**************************************************************
```

### 🔄 Interface Inversion (SOLID 'D')
Program to interfaces, not implementations. Bedrock allows binding interfaces to concrete implementations via `app.bind(Interface.class, Implementation.class)`. When any controller or service requests the interface in its constructor, Bedrock's IoC container automatically instantiates and injects the bound concrete class. This makes your application decoupled and 100% testable with mocks without running any IoC container.

### 🎯 Typed Validation & Sanitization
Avoid manual string parsing and `NumberFormatException` leaks in your controllers. `Context` provides clean helper methods (`ctx.paramAsInt("id")`, `ctx.paramAsLong("id")`, `ctx.queryParamAsInt("page")`, and URL-decoded `ctx.queryParam("name")`). When an invalid or missing value is detected, Bedrock immediately throws an actionable `BedrockValidationException` translated to standard HTTP 400 Bad Request.

### 🛡️ Centralized Error Handling & RFC 7807 Problem Details
Eliminate repetitive `try/catch` boilerplate across all your endpoints. Register domain exception handlers via `app.onError(CustomException.class, (ctx, ex) -> ...)`. If an unhandled exception bubbles up, Bedrock catches it, inspects the hierarchy, unwraps reflection calls, and falls back to standard RFC 7807 Problem Details with HTTP 500.

### 💾 Zero-Dependency JDBC & The Repository Pattern (`BedrockJdbc` & `RowMapper`)
Stop memorizing ORM magic and learn how Java actually communicates with relational databases:
1. **Zero External Dependencies:** `bedrock-core` uses exclusively `java.sql.*` built into the Java 21 standard library.
2. **SQL Injection Defense:** Parameterized queries with `?` separate the compiled SQL structure from user data, eliminating SQL injection vulnerabilities by design.
3. **The `RowMapper<T>` Pattern:** Understand how ORMs take a cursor (`ResultSet`) and construct Java 21 Records row by row, with strict try-with-resources resource management.
4. **Pre-configured Bean Injection:** Use `app.registerInstance(BedrockJdbc.class, db)` to inject database clients directly into repositories (`IUserRepository` / `SqliteUserRepository`).

---

## 📊 Benchmarks

The thread model behind the HTTP server was measured with JMH. Five hundred simultaneous requests, each handler
waiting 50 ms, on a 16-core machine (see [`benchmarks/README.md`](benchmarks/README.md) for the setup):

| Server | Mean per batch of 500 | Platform threads with requests in flight |
|--------|-----------------------|------------------------------------------|
| Virtual thread per request (JDK `HttpServer`) | 97 ms ± 10 | 26 |
| Fixed pool of 200 platform threads (JDK `HttpServer`) | 158 ms ± 6 | 225 |
| `BedrockApp` (backlog 1024) | 95 ms ± 4 | not measured |

All three rows use the same accept backlog (1024). Before that default was raised, `BedrockApp` took about
1.4 s per batch, because the JDK's small default queue made the burst wait for TCP retransmission. See
[ADR 002](docs/adr/0002-threads-virtuais-por-requisicao.md), section 5.

Virtual threads remove the concurrency cap of a pool. They do not make CPU-bound code faster, and they do not
replace a connection pool in front of the database.

---

## 📚 Architectural Decision Records

| ADR | Decision |
|-----|----------|
| [0001](docs/adr/0001-websockets-rfc6455-nio-virtual-threads.md) | WebSockets written on NIO, one virtual thread per connection |
| [0002](docs/adr/0002-threads-virtuais-por-requisicao.md) | One virtual thread per HTTP request, and what it does not solve |
| [0003](docs/adr/0003-ioc-com-deteccao-de-ciclo-por-dfs.md) | IoC with cycle detection by depth-first search |
| [0004](docs/adr/0004-zero-dependencias-e-json-proprio.md) | Zero runtime dependencies and a JSON parser written in the project |

---

## 🤝 Contributing
Want to help build the best educational framework in the world? Read our [CONTRIBUTING.md](CONTRIBUTING.md) guide!

