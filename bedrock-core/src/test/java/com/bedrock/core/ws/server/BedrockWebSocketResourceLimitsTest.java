package com.bedrock.core.ws.server;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Resource limits for the WebSocket server:
 * a cap on simultaneous connections (extra clients get HTTP 503) and a cap on message size
 * (oversized messages are closed with status 1009).
 */
class BedrockWebSocketResourceLimitsTest {

    private static final class NoopEndpoint implements WebSocketEndpointBinding {
        @Override public void invokeOnOpen(BedrockWebSocketSession session) {}
        @Override public void invokeOnMessage(BedrockWebSocketSession session, String message) {}
        @Override public void invokeOnClose(BedrockWebSocketSession session, int statusCode, String reason) {}
        @Override public void invokeOnError(BedrockWebSocketSession session, Throwable throwable) {}
    }

    private static WebSocket connect(int port, String path) throws Exception {
        return HttpClient.newHttpClient().newWebSocketBuilder()
                .buildAsync(URI.create("ws://127.0.0.1:" + port + path), new WebSocket.Listener() {
                    @Override
                    public void onOpen(WebSocket webSocket) {
                        webSocket.request(1);
                    }
                }).get(3, TimeUnit.SECONDS);
    }

    /** Sends a raw HTTP upgrade request and returns the status line the server answered with. */
    private static String rawUpgradeStatus(int port) throws IOException {
        String request = "GET /chat HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[256];
            int n;
            while (out.size() < 512 && (n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                if (out.toString(StandardCharsets.US_ASCII).contains("\r\n")) break;
            }
            return out.toString(StandardCharsets.US_ASCII).split("\r\n", 2)[0];
        }
    }

    @Test
    void extraClientsAreRejectedWith503AndSlotIsFreedOnClose() throws Exception {
        try (BedrockWebSocketServer server = new BedrockWebSocketServer("127.0.0.1", 0, 2, 1024 * 1024)) {
            server.registerEndpoint("/chat", new NoopEndpoint());
            server.start();

            WebSocket first = connect(server.getPort(), "/chat");
            WebSocket second = connect(server.getPort(), "/chat");
            assertEquals("HTTP/1.1 503 Service Unavailable", rawUpgradeStatus(server.getPort()));

            // Closing one client frees a slot; a new client must be accepted again.
            first.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(3, TimeUnit.SECONDS);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            String status;
            do {
                Thread.sleep(50);
                status = rawUpgradeStatus(server.getPort());
            } while (!status.startsWith("HTTP/1.1 101") && System.nanoTime() < deadline);
            assertTrue(status.startsWith("HTTP/1.1 101"), "Slot should be reusable after a close: " + status);

            second.abort();
        }
    }

    @Test
    void messageLargerThanLimitIsClosedWith1009() throws Exception {
        try (BedrockWebSocketServer server = new BedrockWebSocketServer("127.0.0.1", 0, 16, 1024)) {
            server.registerEndpoint("/chat", new NoopEndpoint());
            server.start();

            CountDownLatch closed = new CountDownLatch(1);
            AtomicInteger closeCode = new AtomicInteger(-1);
            WebSocket ws = HttpClient.newHttpClient().newWebSocketBuilder()
                    .buildAsync(URI.create("ws://127.0.0.1:" + server.getPort() + "/chat"), new WebSocket.Listener() {
                        @Override
                        public void onOpen(WebSocket webSocket) {
                            webSocket.request(1);
                        }

                        @Override
                        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                            closeCode.set(statusCode);
                            closed.countDown();
                            return CompletableFuture.completedFuture(null);
                        }
                    }).get(3, TimeUnit.SECONDS);

            // 2 KB is above the 1 KB limit, but would fit inside the read buffer.
            ws.sendText("x".repeat(2048), true).get(3, TimeUnit.SECONDS);

            assertTrue(closed.await(3, TimeUnit.SECONDS), "Server must close the connection");
            assertEquals(1009, closeCode.get());
        }
    }

    @Test
    void messageAtTheLimitIsAccepted() throws Exception {
        try (BedrockWebSocketServer server = new BedrockWebSocketServer("127.0.0.1", 0, 16, 1024)) {
            CountDownLatch received = new CountDownLatch(1);
            server.registerEndpoint("/chat", new WebSocketEndpointBinding() {
                @Override public void invokeOnOpen(BedrockWebSocketSession session) {}
                @Override public void invokeOnMessage(BedrockWebSocketSession session, String message) {
                    if (message.length() == 1024) received.countDown();
                }
                @Override public void invokeOnClose(BedrockWebSocketSession session, int statusCode, String reason) {}
                @Override public void invokeOnError(BedrockWebSocketSession session, Throwable throwable) {}
            });
            server.start();

            WebSocket ws = connect(server.getPort(), "/chat");
            ws.sendText("y".repeat(1024), true).get(3, TimeUnit.SECONDS);

            assertTrue(received.await(3, TimeUnit.SECONDS), "A message exactly at the limit must be delivered");
            ws.abort();
        }
    }

    @Test
    void invalidLimitsAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new BedrockWebSocketServer("127.0.0.1", 0, 0, 1024));
        assertThrows(IllegalArgumentException.class,
                () -> new BedrockWebSocketServer("127.0.0.1", 0, 1, 0));
    }

    @Test
    void defaultsAreExposed() {
        try (BedrockWebSocketServer server = new BedrockWebSocketServer(0)) {
            assertEquals(BedrockWebSocketServer.DEFAULT_MAX_CONNECTIONS, server.getMaxConnections());
            assertEquals(BedrockWebSocketServer.DEFAULT_MAX_MESSAGE_BYTES, server.getMaxMessageBytes());
        }
    }
}
