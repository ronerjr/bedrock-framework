package com.bedrock.core;

import com.bedrock.core.ws.annotation.BedrockSocket;
import com.bedrock.core.ws.server.BedrockWebSocketServer;
import com.bedrock.core.ws.server.WebSocketEndpointScanner;
import com.bedrock.exception.BedrockException;
import com.bedrock.exception.BedrockAuthException;
import com.bedrock.exception.BedrockPayloadTooLargeException;
import com.bedrock.core.security.JwtCodec;
import java.time.Instant;
import com.bedrock.exception.BedrockRateLimitedException;
import com.bedrock.core.ratelimit.RateLimiter;
import com.bedrock.exception.BedrockValidationException;
import com.bedrock.ioc.BedrockContainer;
import com.bedrock.web.*;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 🎓 BEDROCK TUTORIAL: Explicit Dual-Server Orchestration & Transparent Architecture
 *
 * <p>The main entry point, IoC orchestrator, and lifecycle manager of the Bedrock framework.
 * Unlike conventional enterprise frameworks that conceal server startup and dynamic proxy chains
 * behind annotation magic, {@code BedrockApp} explicitly coordinates two specialized,
 * zero-dependency engines:
 * <ul>
 *   <li>A JDK {@link HttpServer} for synchronous REST APIs and developer-tooling routes.</li>
 *   <li>A native Java NIO {@link BedrockWebSocketServer} for full-duplex RFC 6455 WebSockets.</li>
 * </ul>
 * Both engines execute exclusively on Java 21 Virtual Threads (Project Loom).</p>
 *
 * <h3>Core Architectural Guarantees:</h3>
 * <ol>
 *   <li><b>Explicit Dual-Server Configuration</b>: WebSockets are enabled explicitly via
 *       {@link #enableWebSockets(int)}. There are no silent port open actions or hidden Netty runtimes.</li>
 *   <li><b>IoC Constructor Injection</b>: Classes annotated with {@link BedrockSocket} are registered
 *       into {@link BedrockContainer}. Their constructor dependencies are topologically resolved
 *       before endpoint binding.</li>
 *   <li><b>Registration Order Invariance</b>: Sockets may be registered via {@link #register(Class[])}
 *       either before or after {@link #enableWebSockets(int)}.</li>
 *   <li><b>Deterministic Teardown & Port Release</b>: Implements {@link AutoCloseable}. Calling
 *       {@link #stop()} or {@link #close()} shuts down both servers, sends RFC 6455 Close 1001 (Going Away)
 *       to clients, and frees OS TCP ports immediately, ensuring zero port leaks in test suites.</li>
 * </ol>
 *
 * @see BedrockWebSocketServer
 * @see BedrockSocket
 * @see BedrockContainer
 */
public class BedrockApp implements AutoCloseable {

    /**
     * Default size of the HTTP accept queue. The JDK's own default (0) is small enough that a burst of a few
     * hundred simultaneous connections waits for TCP retransmission, which adds about a second per round.
     */
    public static final int DEFAULT_ACCEPT_BACKLOG = 1024;

    private final String host;
    private final int port;
    private int acceptBacklog = DEFAULT_ACCEPT_BACKLOG;
    private final Router router;
    private final BedrockContainer container;
    private final Map<Class<? extends Throwable>, ErrorHandler<? extends Throwable>> errorHandlers = new LinkedHashMap<>();

    // WebSocket Integration State
    private Integer wsPort = null;
    private BedrockWebSocketServer webSocketServer = null;
    private final Set<Class<?>> pendingSocketClasses = new LinkedHashSet<>();

    // Server Runtime State
    private HttpServer httpServer = null;
    private final AtomicBoolean running = new AtomicBoolean(false);

    // Developer tooling (/bedrock/ui and /bedrock/api/routes); on by default
    private volatile boolean devToolsEnabled = true;

    // Whether unexpected-error responses include the exception message (off by default)
    private volatile boolean exposeErrorDetails = false;

    private BedrockApp(String host, int port) {
        this.host = (host == null || host.isBlank()) ? DEFAULT_HOST : host.trim();
        this.port = port;
        this.router = new Router();
        this.container = new BedrockContainer();

        // Auto-mapping for Developer Experience (DX) routes
        this.router.addRoute("GET", "/bedrock/ui", ctx -> {
            if (!devToolsEnabled) {
                ctx.notFound("Developer tools are disabled for this application.");
                return;
            }
            ctx.html(BedrockPlayground.getHtml());
        });
        this.router.addRoute("GET", "/bedrock/api/routes", ctx -> {
            if (!devToolsEnabled) {
                ctx.notFound("Developer tools are disabled for this application.");
                return;
            }
            ctx.ok(this.router.getRegisteredRoutes());
        });
    }

    /**
     * Default bind address. Bedrock listens on the loopback interface only, so a freshly
     * started app (including its {@code /bedrock/ui} playground) is not reachable from the
     * network until you opt in with {@link #create(String, int)}.
     */
    public static final String DEFAULT_HOST = "127.0.0.1";

    /**
     * Creates a new server instance on the specified HTTP port, bound to {@link #DEFAULT_HOST}
     * (loopback only). Use port 0 for an ephemeral OS-allocated port.
     *
     * @param port HTTP port number (0 for dynamic ephemeral port).
     * @return A new BedrockApp instance.
     */
    public static BedrockApp create(int port) {
        return new BedrockApp(DEFAULT_HOST, port);
    }

    /**
     * Enables or disables the developer tooling routes {@code /bedrock/ui} (playground) and
     * {@code /bedrock/api/routes} (route listing). They are enabled by default. Disable them
     * for any deployment that is reachable by people you do not trust; a disabled route answers 404.
     *
     * @param enabled True to serve the developer tooling routes.
     * @return This BedrockApp instance for fluent chaining.
     */
    public BedrockApp devTools(boolean enabled) {
        this.devToolsEnabled = enabled;
        return this;
    }

    /**
     * Controls whether HTTP 500 responses include the internal exception message in their
     * {@code detail} field. Off by default, because messages can reveal SQL, file paths or
     * library internals. Turn it on only in local development.
     *
     * @param expose True to include exception messages in 500 responses.
     * @return This BedrockApp instance for fluent chaining.
     */
    public BedrockApp exposeErrorDetails(boolean expose) {
        this.exposeErrorDetails = expose;
        return this;
    }

    /**
     * Returns whether 500 responses include internal exception messages.
     *
     * @return True if error details are exposed to clients.
     */
    public boolean isExposeErrorDetails() {
        return exposeErrorDetails;
    }

    /**
     * Sets how many TCP connections may wait to be accepted by the HTTP server. When the queue is full, the
     * operating system drops the extra TCP handshakes. Each client then retries, and on Linux the first retry
     * usually comes after about one second. The default is {@link #DEFAULT_ACCEPT_BACKLOG}.
     *
     * <p>Must be called before {@link #start()}.</p>
     *
     * @param backlog Queue size, at least 1.
     * @return This BedrockApp instance for fluent chaining.
     * @throws BedrockException If the value is below 1, or the server is already running.
     */
    public BedrockApp acceptBacklog(int backlog) {
        if (running.get()) {
            throw new BedrockException(
                    "acceptBacklog cannot change while the HTTP server is running.",
                    "Call acceptBacklog(...) before app.start().");
        }
        if (backlog < 1) {
            throw new BedrockException(
                    "Invalid accept backlog: " + backlog + ".",
                    "Use a value of at least 1. The default is " + DEFAULT_ACCEPT_BACKLOG + ".");
        }
        this.acceptBacklog = backlog;
        return this;
    }

    /**
     * Returns the accept queue size the HTTP server will use.
     *
     * @return The backlog passed to the JDK HTTP server.
     */
    public int getAcceptBacklog() {
        return acceptBacklog;
    }

    /**
     * Returns whether the developer tooling routes are served.
     *
     * @return True if {@code /bedrock/ui} and {@code /bedrock/api/routes} are enabled.
     */
    public boolean isDevToolsEnabled() {
        return devToolsEnabled;
    }

    /**
     * Creates a new server instance bound to an explicit host address.
     * Use {@code "0.0.0.0"} to accept connections from every network interface
     * (for example, inside a container). Only do this when you understand the exposure.
     *
     * @param host Bind address (e.g. {@code "127.0.0.1"}, {@code "0.0.0.0"}).
     * @param port HTTP port number (0 for dynamic ephemeral port).
     * @return A new BedrockApp instance.
     */
    public static BedrockApp create(String host, int port) {
        return new BedrockApp(host, port);
    }

    /**
     * 🎓 BEDROCK TUTORIAL: Explicit Real-Time WebSockets Enabling
     *
     * <p>Enables RFC 6455 WebSockets on the specified port.
     * Use port 0 for an OS-allocated ephemeral port (ideal for collision-free tests).
     * Any {@code @BedrockSocket} classes previously registered via {@link #register(Class[])}
     * are bound immediately to this server.</p>
     *
     * @param port Port number (0 for dynamic ephemeral port allocation).
     * @return This BedrockApp instance for fluent chaining.
     * @throws BedrockException If port is outside 0-65535 or if WebSockets are already enabled.
     */
    public synchronized BedrockApp enableWebSockets(int port) {
        return enableWebSockets(port, BedrockWebSocketServer.DEFAULT_MAX_CONNECTIONS,
                BedrockWebSocketServer.DEFAULT_MAX_MESSAGE_BYTES);
    }

    /**
     * Enables WebSockets with explicit resource limits. See {@link #enableWebSockets(int)} for lifecycle details.
     *
     * @param port            Port number (0 for dynamic ephemeral port allocation).
     * @param maxConnections  Maximum simultaneous WebSocket connections; extra clients receive HTTP 503.
     * @param maxMessageBytes Maximum payload size of one message in bytes.
     * @return This BedrockApp instance for fluent chaining.
     * @throws BedrockException If the port is out of range, a limit is invalid, or WebSockets are already enabled.
     */
    public synchronized BedrockApp enableWebSockets(int port, int maxConnections, int maxMessageBytes) {
        if (port < 0 || port > 65535) {
            throw new BedrockException(
                    "Invalid WebSocket port: " + port,
                    "Port must be between 0 and 65535 (use 0 for dynamic ephemeral port allocation)."
            );
        }
        if (this.webSocketServer != null) {
            throw new BedrockException(
                    "WebSockets already enabled on port " + this.wsPort,
                    "enableWebSockets(...) can only be called once per BedrockApp instance."
            );
        }

        this.wsPort = port;
        this.webSocketServer = new BedrockWebSocketServer(this.host, port, maxConnections, maxMessageBytes);
        BedrockLogger.info("SYSTEM", "WebSockets configured on port " + port);

        // Bind any @BedrockSocket classes queued before enableWebSockets was called
        if (!pendingSocketClasses.isEmpty()) {
            for (Class<?> socketClass : pendingSocketClasses) {
                bindWebSocketToServer(socketClass);
            }
            pendingSocketClasses.clear();
        }

        // If the application is already running, start WebSocket server immediately
        if (running.get() && !this.webSocketServer.isRunning()) {
            try {
                this.webSocketServer.start();
            } catch (IOException e) {
                throw new BedrockException(
                        "Could not start Bedrock WebSocket server on port " + port,
                        "Check if port " + port + " is already in use by another application.",
                        e
                );
            }
        }

        return this;
    }

    /**
     * Returns the underlying WebSocket server instance, or null if WebSockets are not enabled.
     *
     * @return The BedrockWebSocketServer instance or null.
     */
    public BedrockWebSocketServer getWebSocketServer() {
        return webSocketServer;
    }

    /**
     * Returns the bound WebSocket port. If configured with port 0, returns the actual
     * OS-allocated ephemeral port once the server is started.
     *
     * @return The bound WebSocket port, or configured port if not started, or -1 if WebSockets not enabled.
     */
    public int getWebSocketPort() {
        if (webSocketServer != null) {
            return webSocketServer.getPort();
        }
        return wsPort != null ? wsPort : -1;
    }

    /**
     * Concise alias for {@link #getWebSocketPort()}.
     *
     * @return The bound WebSocket port.
     */
    public int getWsPort() {
        return getWebSocketPort();
    }

    /**
     * Returns the bound HTTP port. If configured with 0, returns the actual OS-allocated port once started.
     *
     * @return The bound HTTP port.
     */
    public int getPort() {
        if (httpServer != null) {
            return httpServer.getAddress().getPort();
        }
        return port;
    }

    /**
     * Returns the underlying JDK HTTP server instance, or null if not yet started.
     *
     * @return The HttpServer instance or null.
     */
    public HttpServer getHttpServer() {
        return httpServer;
    }

    /**
     * Checks whether the application servers are running.
     *
     * @return True if running.
     */
    public boolean isRunning() {
        return running.get();
    }

    public BedrockApp get(String path, Handler handler) {
        router.addRoute("GET", path, handler);
        return this;
    }

    public BedrockApp post(String path, Handler handler) {
        router.addRoute("POST", path, handler);
        return this;
    }

    public BedrockApp put(String path, Handler handler) {
        router.addRoute("PUT", path, handler);
        return this;
    }

    public BedrockApp delete(String path, Handler handler) {
        router.addRoute("DELETE", path, handler);
        return this;
    }

    public BedrockApp patch(String path, Handler handler) {
        router.addRoute("PATCH", path, handler);
        return this;
    }

    /**
     * Limits each client IP address to a token-bucket budget (see {@link RateLimiter}).
     * A client may burst up to {@code capacity} requests, then is held to {@code refillPerSecond}.
     * Refused requests receive HTTP 429 with a {@code Retry-After} header.
     *
     * <p>The limit is keyed on the TCP peer address. Behind a reverse proxy every client then
     * shares the proxy's address, so the limit must be enforced at the proxy instead.</p>
     *
     * @param capacity        Largest burst allowed per client.
     * @param refillPerSecond Sustained requests per second per client.
     * @return This BedrockApp instance for fluent chaining.
     */
    public BedrockApp rateLimit(int capacity, double refillPerSecond) {
        RateLimiter limiter = new RateLimiter(capacity, refillPerSecond);
        return before(ctx -> {
            RateLimiter.Decision decision = limiter.tryAcquire(ctx.remoteAddress());
            if (!decision.allowed()) {
                long seconds = Math.max(1, (decision.retryAfter().toMillis() + 999) / 1000);
                throw new BedrockRateLimitedException(seconds);
            }
        });
    }

    /**
     * Requires a valid HS256 JWT in {@code Authorization: Bearer <token>} for every request whose path
     * starts with {@code pathPrefix}. On success the claims are available as {@link Context#claims()}.
     *
     * <p>Load the secret from configuration or an environment variable, never from source code. It must be
     * at least 32 bytes. Requests without a valid token receive HTTP 401 with a {@code WWW-Authenticate} challenge.</p>
     *
     * @param secret     The signing key (at least 32 bytes).
     * @param pathPrefix Only paths starting with this prefix are protected, e.g. {@code /api/}. Use {@code /} for all.
     * @return This BedrockApp instance for fluent chaining.
     */
    public BedrockApp requireJwt(byte[] secret, String pathPrefix) {
        JwtCodec.requireStrongSecret(secret.clone());
        byte[] key = secret.clone();
        String prefix = Objects.requireNonNull(pathPrefix, "pathPrefix");
        return before(ctx -> {
            if (!ctx.path().startsWith(prefix)) {
                return;
            }
            String header = ctx.header("Authorization");
            if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
                throw new BedrockAuthException("Missing 'Authorization: Bearer' header.");
            }
            ctx.setClaims(JwtCodec.verify(header.substring(7).trim(), key, Instant.now()));
        });
    }

    public BedrockApp before(Middleware middleware) {
        router.before(middleware);
        return this;
    }

    public BedrockApp after(AfterMiddleware middleware) {
        router.after(middleware);
        return this;
    }

    public <T> BedrockApp bind(Class<T> interfaceClass, Class<? extends T> implementationClass) {
        container.bind(interfaceClass, implementationClass);
        return this;
    }

    public <T> BedrockApp registerInstance(Class<T> type, T instance) {
        container.registerInstance(type, instance);
        return this;
    }

    @SuppressWarnings("unchecked")
    public <E extends Throwable> BedrockApp onError(Class<E> exceptionClass, ErrorHandler<E> handler) {
        errorHandlers.put(exceptionClass, handler);
        return this;
    }

    public BedrockContainer getContainer() {
        return container;
    }

    public void handleException(Context ctx, Throwable throwable) {
        Throwable cause = throwable;
        while (cause instanceof InvocationTargetException ite && ite.getCause() != null) {
            cause = ite.getCause();
        }

        // 1. Check user-registered exception handlers
        for (Map.Entry<Class<? extends Throwable>, ErrorHandler<? extends Throwable>> entry : errorHandlers.entrySet()) {
            if (entry.getKey().isAssignableFrom(cause.getClass())) {
                try {
                    @SuppressWarnings("unchecked")
                    ErrorHandler<Throwable> handler = (ErrorHandler<Throwable>) entry.getValue();
                    handler.handle(ctx, cause);
                    return;
                } catch (Exception handlerEx) {
                    BedrockLogger.error("EXCEPTION-HANDLER", "Error executing custom error handler for " +
                            cause.getClass().getSimpleName() + ": " + handlerEx.getMessage());
                    cause = handlerEx;
                    break;
                }
            }
        }

        // 2a. Authentication failure -> 401 Unauthorized
        if (cause instanceof BedrockAuthException auth) {
            // Generic detail on purpose: the reason would tell an attacker what to fix in a forged token
            ctx.setHeader("WWW-Authenticate", "Bearer error=\"invalid_token\"");
            BedrockLogger.warn("AUTH", "Rejected request: " + auth.getReason());
            Map<String, Object> problem = new LinkedHashMap<>();
            problem.put("type", "https://bedrock.dev/errors/unauthorized");
            problem.put("title", "Unauthorized");
            problem.put("status", 401);
            problem.put("detail", "Missing or invalid bearer token.");
            ctx.status(401).json(problem);
            return;
        }

        if (cause instanceof BedrockRateLimitedException limited) {
            ctx.setHeader("Retry-After", String.valueOf(limited.getRetryAfterSeconds()));
            Map<String, Object> problem = new LinkedHashMap<>();
            problem.put("type", "https://bedrock.dev/errors/rate-limited");
            problem.put("title", "Too Many Requests");
            problem.put("status", 429);
            problem.put("detail", limited.getReason());
            problem.put("retryAfterSeconds", limited.getRetryAfterSeconds());
            ctx.status(429).json(problem);
            return;
        }

        // 2b. Oversized request body -> 413 Payload Too Large
        if (cause instanceof BedrockPayloadTooLargeException tooLarge) {
            Map<String, Object> problem = new LinkedHashMap<>();
            problem.put("type", "https://bedrock.dev/errors/payload-too-large");
            problem.put("title", "Payload Too Large");
            problem.put("status", 413);
            problem.put("detail", tooLarge.getReason());
            problem.put("maxBytes", tooLarge.getMaxBytes());
            ctx.status(413).json(problem);
            return;
        }

        // 2. Default BedrockValidationException handler -> 400 Bad Request
        if (cause instanceof BedrockValidationException bve) {
            Map<String, Object> problem = new LinkedHashMap<>();
            problem.put("type", "https://bedrock.dev/errors/validation-error");
            problem.put("title", "Validation Error");
            problem.put("status", 400);
            problem.put("detail", bve.getReason() != null ? bve.getReason() : "Invalid request.");
            problem.put("parameter", bve.getParameterName());
            if (bve.getInvalidValue() != null) {
                problem.put("invalidValue", bve.getInvalidValue());
            }
            if (bve.getAction() != null) {
                problem.put("action", bve.getAction());
            }
            ctx.status(400).json(problem);
            return;
        }

        // 3. Fallback: RFC 7807 Problem Details 500 Internal Server Error
        // Full diagnostics stay on the server log; clients only learn the generic message
        // unless the developer explicitly opts in with exposeErrorDetails(true).
        BedrockLogger.error("HTTP-SERVER", "Unhandled exception in request " + ctx.method() + " " + ctx.path()
                + ": " + cause);
        Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("type", "https://bedrock.dev/errors/internal-server-error");
        problem.put("title", "Internal Server Error");
        problem.put("status", 500);
        String detail = "An unexpected error occurred.";
        if (exposeErrorDetails && cause.getMessage() != null) {
            detail = cause.getMessage();
        }
        problem.put("detail", detail);
        ctx.status(500).json(problem);
    }

    /**
     * 🎓 BEDROCK TUTORIAL: Explicit Component Registration & IoC Constructor Injection
     *
     * <p>Registers application classes (Services, Repositories, Controllers, and WebSockets)
     * in the IoC Container. Bedrock resolves constructor dependencies in topological order,
     * maps {@code @BedrockController} methods to HTTP routes, and binds {@code @BedrockSocket}
     * classes to the WebSocket server.</p>
     *
     * @param classes The classes to register in the IoC container and route tables.
     * @return This BedrockApp instance for fluent chaining.
     */
    public BedrockApp register(Class<?>... classes) {
        // 1. Register all dependencies in the IoC engine (resolves in topological order)
        container.register(classes);

        // 2. Scan Controllers and WebSockets
        for (Class<?> clazz : classes) {
            if (clazz.isAnnotationPresent(BedrockController.class)) {
                bindController(clazz);
            } else if (clazz.isAnnotationPresent(BedrockSocket.class)) {
                bindWebSocket(clazz);
            }
        }
        return this;
    }

    public BedrockApp bindControllers(Class<?>... classes) {
        return register(classes);
    }

    private void bindController(Class<?> clazz) {
        Object controllerInstance = container.getBean(clazz);

        for (Method method : clazz.getDeclaredMethods()) {
            RouteInfo routeInfo = extractRouteInfo(method);
            if (routeInfo == null) {
                continue;
            }

            String httpMethod = routeInfo.httpMethod();
            String path = routeInfo.path();
            method.setAccessible(true); // once at bind time, not on every request

            Handler handler = ctx -> {
                try {
                    Parameter[] parameters = method.getParameters();
                    Object[] args = new Object[parameters.length];

                    // The body is read at most once per request, however many DTO parameters there are
                    String body = null;
                    boolean bodyRead = false;
                    for (int i = 0; i < parameters.length; i++) {
                        Class<?> paramType = parameters[i].getType();
                        if (paramType.equals(Context.class)) {
                            args[i] = ctx;
                        } else {
                            if (!bodyRead) {
                                body = ctx.body();
                                bodyRead = true;
                            }
                            if (body == null || body.trim().isEmpty()) {
                                args[i] = null;
                            } else {
                                args[i] = BedrockJson.fromJson(body, paramType);
                            }
                        }
                    }

                    Object result = method.invoke(controllerInstance, args);

                    if (result != null) {
                        if (ctx.getResponseBody() == null) {
                            if ("POST".equalsIgnoreCase(httpMethod)) {
                                ctx.created(result);
                            } else {
                                ctx.ok(result);
                            }
                        }
                    } else if (method.getReturnType().equals(void.class) && ctx.getResponseBody() == null) {
                        if ("DELETE".equalsIgnoreCase(httpMethod) || ctx.getStatusCode() == 200) {
                            ctx.noContent();
                        }
                    }
                } catch (InvocationTargetException e) {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    if (cause instanceof Exception ex) {
                        throw ex;
                    }
                    throw new RuntimeException(cause);
                }
            };

            router.addRoute(httpMethod, path, handler);
        }
    }

    private void bindWebSocket(Class<?> clazz) {
        if (webSocketServer != null) {
            bindWebSocketToServer(clazz);
        } else {
            pendingSocketClasses.add(clazz);
            BedrockLogger.info("WS-APP", "Registered @" + BedrockSocket.class.getSimpleName() +
                    " '" + clazz.getSimpleName() + "' (queued pending enableWebSockets)");
        }
    }

    private void bindWebSocketToServer(Class<?> clazz) {
        Object socketInstance = container.getBean(clazz);
        if (socketInstance == null) {
            throw new BedrockException(
                    "Could not retrieve singleton instance of @" + BedrockSocket.class.getSimpleName() + " '" + clazz.getSimpleName() + "'.",
                    "Ensure the class is managed by the IoC container and its constructor dependencies are satisfied."
            );
        }

        WebSocketEndpointScanner.ScannedEndpoint scanned = WebSocketEndpointScanner.scan(socketInstance);
        webSocketServer.registerEndpoint(scanned.path(), scanned.binding());
        BedrockLogger.info("WS-APP", "Mapped WebSocket route: " + scanned.path() + " -> " + clazz.getSimpleName());
    }

    private record RouteInfo(String httpMethod, String path) {}

    private RouteInfo extractRouteInfo(Method method) {
        if (method.isAnnotationPresent(BedrockGet.class)) {
            return new RouteInfo("GET", method.getAnnotation(BedrockGet.class).value());
        }
        if (method.isAnnotationPresent(BedrockPost.class)) {
            return new RouteInfo("POST", method.getAnnotation(BedrockPost.class).value());
        }
        if (method.isAnnotationPresent(BedrockPut.class)) {
            return new RouteInfo("PUT", method.getAnnotation(BedrockPut.class).value());
        }
        if (method.isAnnotationPresent(BedrockDelete.class)) {
            return new RouteInfo("DELETE", method.getAnnotation(BedrockDelete.class).value());
        }
        if (method.isAnnotationPresent(BedrockPatch.class)) {
            return new RouteInfo("PATCH", method.getAnnotation(BedrockPatch.class).value());
        }
        return null;
    }

    /**
     * Gives the JDK HTTP server request and response time limits, so a client that trickles a
     * request (or stops reading a response) cannot hold a connection forever. The JDK reads these
     * properties once, when its HTTP implementation is first loaded, so values set here apply only
     * if nothing set them earlier in the JVM. Explicit values from the command line always win.
     */
    private static void applyHttpTimeoutDefaults() {
        setPropertyIfAbsent("sun.net.httpserver.maxReqTime", "10");   // seconds to receive a request
        setPropertyIfAbsent("sun.net.httpserver.maxRspTime", "30");   // seconds to send a response
    }

    private static void setPropertyIfAbsent(String key, String value) {
        if (System.getProperty(key) == null) {
            System.setProperty(key, value);
        }
    }

    /**
     * Starts the native HTTP server coupled with Virtual Threads, as well as the WebSocket server (if enabled).
     */
    public synchronized void start() {
        if (running.get()) {
            BedrockLogger.warn("SYSTEM", "BedrockApp is already running.");
            return;
        }

        try {
            // 1. Start Native HTTP Server
            applyHttpTimeoutDefaults();
            httpServer = HttpServer.create(new InetSocketAddress(host, port), acceptBacklog);
            httpServer.setExecutor(Executors.newVirtualThreadPerTaskExecutor());

            httpServer.createContext("/", exchange -> {
                Map<String, String> pathParams = new HashMap<>();
                Context ctx = new Context(exchange, pathParams);

                String method = exchange.getRequestMethod();
                String path = exchange.getRequestURI().getRawPath();

                try {
                    for (Middleware middleware : router.getBeforeMiddlewares()) {
                        middleware.handle(ctx);
                    }

                    Handler handler = router.findHandler(method, path, pathParams);
                    if (handler != null) {
                        handler.handle(ctx);
                    } else {
                        ctx.notFound("Oops! Route " + method + " " + path + " not mapped in Bedrock.");
                    }

                    for (AfterMiddleware middleware : router.getAfterMiddlewares()) {
                        middleware.handle(ctx);
                    }

                    ctx.flush();

                } catch (Throwable e) {
                    try {
                        handleException(ctx, e);

                        for (AfterMiddleware middleware : router.getAfterMiddlewares()) {
                            try {
                                middleware.handle(ctx);
                            } catch (Exception ignore) {}
                        }

                        ctx.flush();
                    } catch (Exception ex) {
                        BedrockLogger.error("HTTP-SERVER", "Fatal error flushing response: " + ex.getMessage());
                    }
                }
            });

            httpServer.start();

            // 2. Start WebSocket Server if enabled
            if (webSocketServer != null && !webSocketServer.isRunning()) {
                try {
                    webSocketServer.start();
                } catch (Exception wsEx) {
                    // Prevent leaking HTTP port if WebSocket server fails to bind
                    httpServer.stop(0);
                    httpServer = null;
                    if (wsEx instanceof BedrockException be) {
                        throw be;
                    }
                    throw new BedrockException(
                            "Could not start Bedrock WebSocket server on port " + wsPort,
                            "Check if the port " + wsPort + " is already in use by another application.",
                            wsEx
                    );
                }
            }

            // 3. Warn if @BedrockSocket classes were registered without calling enableWebSockets()
            if (!pendingSocketClasses.isEmpty() && webSocketServer == null) {
                BedrockLogger.warn("WS-APP", "Found " + pendingSocketClasses.size() +
                        " @BedrockSocket class(es) registered, but enableWebSockets(port) was not called. WebSocket server will not start.");
            }

            running.set(true);
            printBanner();

        } catch (IOException e) {
            if (httpServer != null) {
                httpServer.stop(0);
                httpServer = null;
            }
            throw new BedrockException(
                    "Could not start Bedrock HTTP server on port " + port,
                    "Check if the port " + port + " is already in use by another application.",
                    e
            );
        }
    }

    /**
     * 🎓 BEDROCK TUTORIAL: Coordinated Server Teardown & Zero Port Leaks
     *
     * <p>Gracefully terminates both the HTTP server and the WebSocket server:
     * <ol>
     *   <li><b>WebSocket Client Notification</b>: Sends an RFC 6455 Close frame with status
     *       {@code 1001 (Going Away)} to all connected clients, allowing them to reconnect
     *       or notify users.</li>
     *   <li><b>Channel Closure</b>: Closes the listening {@link java.nio.channels.ServerSocketChannel},
     *       unblocking the accept loop virtual thread.</li>
     *   <li><b>Port Release</b>: Releases the bound TCP ports back to the operating system immediately,
     *       preventing zombie sockets or {@code java.net.BindException} in subsequent tests.</li>
     * </ol>
     * </p>
     *
     * @see #close()
     * @see BedrockWebSocketServer#stop()
     */
    public synchronized void stop() {
        if (running.compareAndSet(true, false) || httpServer != null || (webSocketServer != null && webSocketServer.isRunning())) {
            running.set(false);

            if (httpServer != null) {
                try {
                    httpServer.stop(0);
                    BedrockLogger.info("HTTP-SERVER", "Bedrock HTTP server stopped.");
                } catch (Exception e) {
                    BedrockLogger.warn("HTTP-SERVER", "Error stopping HTTP server: " + e.getMessage());
                } finally {
                    httpServer = null;
                }
            }

            if (webSocketServer != null) {
                try {
                    webSocketServer.stop();
                    BedrockLogger.info("WS-SERVER", "Bedrock WebSocket server stopped.");
                } catch (Exception e) {
                    BedrockLogger.warn("WS-SERVER", "Error stopping WebSocket server: " + e.getMessage());
                }
            }

            // Teardown IoC managed beans with @BedrockDestroy in reverse order
            try {
                container.destroy();
            } catch (Exception e) {
                BedrockLogger.warn("BEDROCK-IOC", "Error during container teardown: " + e.getMessage());
            }
        }
    }

    /**
     * Implementation of {@link AutoCloseable}. Allows {@link BedrockApp} to be used in
     * {@code try-with-resources} blocks for deterministic lifecycle management and guaranteed
     * teardown in automated tests:
     *
     * <pre>{@code
     *   try (BedrockApp app = BedrockApp.create(0).enableWebSockets(0)) {
     *       app.register(MySocket.class).start();
     *       // Execute test against app.getWebSocketServer().getPort()
     *   } // Automatically stopped and ports released here!
     * }</pre>
     */
    @Override
    public void close() {
        stop();
    }

    private void printBanner() {
        String banner = """
                 ____           _                _    
                |  _ \\         | |              | |   
                | |_) | ___  __| |_ __ ___   ___| | __
                |  _ < / _ \\/ _` | '__/ _ \\ / __| |/ /
                | |_) |  __/ (_| | | | (_) | (__|   < 
                |____/ \\___|\\__,_|_|  \\___/ \\___|_|\\_\\
                """;
        BedrockLogger.banner(banner);
        BedrockLogger.info("SYSTEM", "🦖 Bedrock Java Framework running at full speed on Virtual Threads!");
        BedrockLogger.info("SYSTEM", "🔗 REST Playground UI: http://localhost:" + getPort() + "/bedrock/ui");
        if (webSocketServer != null && webSocketServer.isRunning()) {
            BedrockLogger.info("SYSTEM", "⚡ WebSocket Server listening on ws://localhost:" + webSocketServer.getPort());
        }
        System.out.println("---------------------------------------------------------");
    }
}
