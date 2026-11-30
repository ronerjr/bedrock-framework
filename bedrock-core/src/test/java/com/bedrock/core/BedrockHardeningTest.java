package com.bedrock.core;

import com.bedrock.core.ws.server.BedrockWebSocketServer;
import com.bedrock.core.ws.server.BedrockWebSocketSession;
import com.bedrock.core.ws.server.WebSocketEndpointBinding;
import com.bedrock.exception.BedrockException;
import com.bedrock.exception.BedrockValidationException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Regression tests for the hardening pass: error leaks, JSON 400s, timeouts, origins, slow clients. */
class BedrockHardeningTest {

    // ---------------------------------------------------------------- helpers

    public record Num(int id) {}

    @BedrockBindable
    public static class Account {
        public String username = "ada";
        @BedrockIgnore
        private String passwordHash = "s3cret";
    }

    public record Profile(String name, @BedrockIgnore String internalNote) {}

    public static class Cyclic {
        public Cyclic next;
    }

    private static final class NoopEndpoint implements WebSocketEndpointBinding {
        @Override public void invokeOnOpen(BedrockWebSocketSession session) {}
        @Override public void invokeOnMessage(BedrockWebSocketSession session, String message) {}
        @Override public void invokeOnClose(BedrockWebSocketSession session, int statusCode, String reason) {}
        @Override public void invokeOnError(BedrockWebSocketSession session, Throwable throwable) {}
    }

    /** Sends a raw upgrade request with optional extra headers and returns the status line. */
    private static String upgradeStatus(int port, String... extraHeaders) throws IOException {
        StringBuilder req = new StringBuilder("GET /chat HTTP/1.1\r\n")
                .append("Host: 127.0.0.1:").append(port).append("\r\n")
                .append("Upgrade: websocket\r\n")
                .append("Connection: Upgrade\r\n")
                .append("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n")
                .append("Sec-WebSocket-Version: 13\r\n");
        for (String h : extraHeaders) {
            req.append(h).append("\r\n");
        }
        req.append("\r\n");
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3000);
            socket.getOutputStream().write(req.toString().getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            return firstLine(socket.getInputStream());
        }
    }

    private static String firstLine(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1 && b != '\n') {
            out.write(b);
        }
        return out.toString(StandardCharsets.US_ASCII).trim();
    }

    private static HttpResponse<String> get(int port, String path) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    // ------------------------------------------------------------ JSON → 400

    @Test
    void malformedJsonIsAValidationErrorNotAServerError() {
        assertThrows(BedrockValidationException.class, () -> BedrockJson.fromJson("-", Object.class));
        assertThrows(BedrockValidationException.class, () -> BedrockJson.fromJson("1e", Object.class));
        assertThrows(BedrockValidationException.class, () -> BedrockJson.fromJson("{\"id\":\"x\"", Num.class));
    }

    @Test
    void wrongJsonTypeIsAValidationErrorNotAClassCast() {
        BedrockValidationException ex = assertThrows(BedrockValidationException.class,
                () -> BedrockJson.fromJson("{\"id\":\"x\"}", Num.class));
        assertTrue(ex.getReason().contains("JSON number"), ex.getReason());
    }

    @Test
    void malformedBodyOverHttpAnswers400() throws Exception {
        try (BedrockApp app = BedrockApp.create(0)) {
            app.post("/n", ctx -> ctx.ok(ctx.bodyAs(Num.class)));
            app.start();
            HttpResponse<String> r = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.getPort() + "/n"))
                            .POST(HttpRequest.BodyPublishers.ofString("{\"id\":\"x\""))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, r.statusCode());
            assertFalse(r.body().contains("FATAL ERROR"), "reason must not carry the framework banner");
        }
    }

    // ------------------------------------------------------- error responses

    @Test
    void payloadTooLargeDetailIsTheReasonWithoutBanner() throws Exception {
        BedrockApp app = BedrockApp.create(8080);
        com.sun.net.httpserver.HttpExchange exchange = org.mockito.Mockito.mock(com.sun.net.httpserver.HttpExchange.class);
        org.mockito.Mockito.when(exchange.getRequestURI()).thenReturn(new URI("/x"));
        Context ctx = new Context(exchange, new java.util.HashMap<>());
        app.handleException(ctx, new com.bedrock.exception.BedrockPayloadTooLargeException(1024));
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> body = (java.util.Map<String, Object>) ctx.getResponseBody();
        assertEquals(413, ctx.getStatusCode());
        assertFalse(String.valueOf(body.get("detail")).contains("FATAL ERROR"));
    }

    // --------------------------------------------------- serialization rules

    @Test
    void bedrockIgnoreHidesFieldsOnOutputAndInput() {
        String json = BedrockJson.toJson(new Account());
        assertEquals("{\"username\":\"ada\"}", json);

        Account bound = BedrockJson.fromJson("{\"username\":\"eve\",\"passwordHash\":\"pwned\"}", Account.class);
        assertEquals("eve", bound.username);
        assertEquals("s3cret", bound.passwordHash, "ignored field must not be bound from input");
    }

    @Test
    void bedrockIgnoreWorksForRecordComponents() {
        assertEquals("{\"name\":\"Ada\"}", BedrockJson.toJson(new Profile("Ada", "secret note")));
        Profile p = BedrockJson.fromJson("{\"name\":\"Ada\",\"internalNote\":\"x\"}", Profile.class);
        assertNull(p.internalNote());
    }

    @Test
    void cyclicObjectGraphFailsInsteadOfOverflowingTheStack() {
        Cyclic a = new Cyclic();
        a.next = a;
        BedrockException ex = assertThrows(BedrockException.class, () -> BedrockJson.toJson(a));
        assertTrue(ex.getReason().contains("cyclic"), ex.getReason());
    }

    @Test
    void nonFiniteNumbersAreWrittenAsNull() {
        assertEquals("[null,null]", BedrockJson.toJson(new double[]{Double.NaN, Double.POSITIVE_INFINITY}));
    }

    // ----------------------------------------------------------- timeouts

    @Test
    void silentClientIsDisconnectedAfterHandshakeTimeout() throws Exception {
        try (BedrockWebSocketServer server = new BedrockWebSocketServer("127.0.0.1", 0)) {
            server.setTimeouts(Duration.ofMillis(300), Duration.ofMinutes(5));
            server.registerEndpoint("/chat", new NoopEndpoint());
            server.start();

            try (Socket socket = new Socket("127.0.0.1", server.getPort())) {
                socket.setSoTimeout(5000);
                // Send nothing: the server must close us, so read returns end-of-stream
                assertEquals(-1, socket.getInputStream().read(), "server should close a silent client");
            }
        }
    }

    @Test
    void idleOpenConnectionIsClosedAfterIdleTimeout() throws Exception {
        try (BedrockWebSocketServer server = new BedrockWebSocketServer("127.0.0.1", 0)) {
            server.setTimeouts(Duration.ofSeconds(5), Duration.ofMillis(400));
            server.registerEndpoint("/chat", new NoopEndpoint());
            server.start();

            CountDownLatch gone = new CountDownLatch(1);
            WebSocket ws = HttpClient.newHttpClient().newWebSocketBuilder()
                    .buildAsync(URI.create("ws://127.0.0.1:" + server.getPort() + "/chat"), new WebSocket.Listener() {
                        @Override
                        public void onOpen(WebSocket webSocket) {
                            webSocket.request(1);
                        }

                        @Override
                        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                            gone.countDown();
                            return CompletableFuture.completedFuture(null);
                        }

                        @Override
                        public void onError(WebSocket webSocket, Throwable error) {
                            gone.countDown();
                        }
                    }).get(3, TimeUnit.SECONDS);

            assertTrue(gone.await(5, TimeUnit.SECONDS), "idle connection must be closed by the server");
            assertEquals(0, server.getSessionRegistry().size());
            ws.abort();
        }
    }

    // ------------------------------------------------------------- origins

    @Test
    void crossSiteOriginIsRefusedWith403() throws Exception {
        try (BedrockWebSocketServer server = new BedrockWebSocketServer("127.0.0.1", 0)) {
            server.registerEndpoint("/chat", new NoopEndpoint());
            server.start();
            String status = upgradeStatus(server.getPort(), "Origin: https://evil.example");
            assertEquals("HTTP/1.1 403 Forbidden", status);
        }
    }

    @Test
    void sameHostOriginIsAcceptedWhateverThePort() throws Exception {
        try (BedrockWebSocketServer server = new BedrockWebSocketServer("127.0.0.1", 0)) {
            server.registerEndpoint("/chat", new NoopEndpoint());
            server.start();
            String status = upgradeStatus(server.getPort(), "Origin: http://127.0.0.1:8080");
            assertEquals("HTTP/1.1 101 Switching Protocols", status);
        }
    }

    @Test
    void explicitlyAllowedOriginIsAccepted() throws Exception {
        try (BedrockWebSocketServer server = new BedrockWebSocketServer("127.0.0.1", 0)) {
            server.allowOrigins("https://app.example");
            server.registerEndpoint("/chat", new NoopEndpoint());
            server.start();
            assertEquals("HTTP/1.1 101 Switching Protocols",
                    upgradeStatus(server.getPort(), "Origin: https://APP.example"));
            assertEquals("HTTP/1.1 403 Forbidden",
                    upgradeStatus(server.getPort(), "Origin: https://other.example"));
        }
    }

    @Test
    void requestsWithoutOriginAreUnaffected() throws Exception {
        try (BedrockWebSocketServer server = new BedrockWebSocketServer("127.0.0.1", 0)) {
            server.registerEndpoint("/chat", new NoopEndpoint());
            server.start();
            assertEquals("HTTP/1.1 101 Switching Protocols", upgradeStatus(server.getPort()));
        }
    }

    // ------------------------------------------------------ malformed handshake

    @Test
    void oversizedHandshakeHeaderGetsAn400Response() throws Exception {
        try (BedrockWebSocketServer server = new BedrockWebSocketServer("127.0.0.1", 0)) {
            server.registerEndpoint("/chat", new NoopEndpoint());
            server.start();
            String giant = "X".repeat(17 * 1024);
            String request = "GET /chat HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Big: " + giant + "\r\n\r\n";
            try (Socket socket = new Socket("127.0.0.1", server.getPort())) {
                socket.setSoTimeout(3000);
                socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                assertEquals("HTTP/1.1 400 Bad Request", firstLine(socket.getInputStream()));
            }
        }
    }

    // ------------------------------------------------------------ slow client

    @Test
    void slowConsumerIsClosedAndNeverBlocksBroadcasts() throws Exception {
        try (BedrockWebSocketServer server = new BedrockWebSocketServer("127.0.0.1", 0)) {
            server.registerEndpoint("/chat", new NoopEndpoint());
            server.start();

            // A client that completes the handshake and then never reads
            try (Socket stalled = new Socket("127.0.0.1", server.getPort())) {
                stalled.setReceiveBufferSize(4096);
                String req = "GET /chat HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\n" +
                        "Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                        "Sec-WebSocket-Version: 13\r\n\r\n";
                stalled.getOutputStream().write(req.getBytes(StandardCharsets.US_ASCII));
                stalled.getOutputStream().flush();
                assertEquals("HTTP/1.1 101 Switching Protocols", firstLine(stalled.getInputStream()));

                String payload = "P".repeat(16 * 1024);
                long start = System.nanoTime();
                for (int i = 0; i < 3 * StandardWebSocketSessionLimit.CAPACITY; i++) {
                    server.getSessionRegistry().broadcast(payload);
                }
                long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

                assertTrue(elapsedMillis < 10_000, "broadcasts must not block on the stalled client: " + elapsedMillis + " ms");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (server.getSessionRegistry().size() > 0 && System.nanoTime() < deadline) {
                    Thread.sleep(50);
                }
                assertEquals(0, server.getSessionRegistry().size(), "slow consumer must be evicted");
            }
        }
    }

    /** Mirrors the session queue capacity so the test does not depend on the constant's module. */
    private static final class StandardWebSocketSessionLimit {
        static final int CAPACITY = com.bedrock.core.ws.server.StandardWebSocketSession.OUTBOUND_CAPACITY;
    }
}
