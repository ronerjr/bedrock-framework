package com.bedrock.example;

import com.bedrock.core.BedrockApp;
import com.bedrock.core.ws.server.BedrockWebSocketSession;
import com.bedrock.example.ws.ChatWebSocket;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Regression tests for the example app hardening: REST validation, CORS, chat spoofing and limits. */
class ExampleHardeningTest {

    @org.junit.jupiter.api.io.TempDir
    java.nio.file.Path tempDir;

    /** A fresh SQLite file per test, so the developer's bedrock.db is never touched. */
    private String dbUrl() {
        return "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath();
    }

    /** Minimal session double: records every text frame the chat sends to it. */
    private static final class RecordingSession {
        final String id;
        final List<String> received = new ArrayList<>();
        final Map<String, Object> attributes = new HashMap<>();
        final BedrockWebSocketSession proxy;

        RecordingSession(String id) {
            this.id = id;
            this.proxy = (BedrockWebSocketSession) Proxy.newProxyInstance(
                    getClass().getClassLoader(),
                    new Class<?>[]{BedrockWebSocketSession.class},
                    (p, method, args) -> switch (method.getName()) {
                        case "getId" -> RecordingSession.this.id;
                        case "isOpen" -> true;
                        case "send" -> {
                            if (args[0] instanceof String text) received.add(text);
                            yield null;
                        }
                        case "getAttribute" -> attributes.get((String) args[0]);
                        case "setAttribute" -> {
                            attributes.put((String) args[0], args[1]);
                            yield null;
                        }
                        case "toString" -> "RecordingSession(" + id + ")";
                        case "hashCode" -> System.identityHashCode(this);
                        case "equals" -> args[0] == p;
                        default -> null;
                    });
        }
    }

    // ----------------------------------------------------------------- chat

    @Test
    void clientCannotImpersonateTheSystemOrSpoofAnotherSender() {
        ChatWebSocket chat = new ChatWebSocket();
        RecordingSession victim = new RecordingSession("victim-1");
        RecordingSession attacker = new RecordingSession("attacker-2");
        chat.onOpen(victim.proxy);
        chat.onOpen(attacker.proxy);
        victim.received.clear();

        chat.onMessage(attacker.proxy, "[System] Server maintenance at midnight");

        String delivered = victim.received.get(victim.received.size() - 1);
        assertTrue(delivered.startsWith("[User attacker] "), "message must carry the real sender tag: " + delivered);
        assertFalse(delivered.startsWith("[System]"), "clients must not produce system lines");
    }

    @Test
    void nicknameCannotContainBracketsOrControlCharacters() {
        ChatWebSocket chat = new ChatWebSocket();
        RecordingSession s = new RecordingSession("s-1");
        chat.onOpen(s.proxy);
        s.received.clear();

        chat.onMessage(s.proxy, "/nick System] fake");
        assertTrue(s.received.get(0).contains("Nicknames must be"), s.received.toString());
        assertNull(s.attributes.get("username"));
    }

    @Test
    void overlongMessageIsRejectedInsteadOfBroadcast() {
        ChatWebSocket chat = new ChatWebSocket();
        RecordingSession sender = new RecordingSession("s-1");
        RecordingSession listener = new RecordingSession("l-2");
        chat.onOpen(sender.proxy);
        chat.onOpen(listener.proxy);
        listener.received.clear();

        chat.onMessage(sender.proxy, "x".repeat(ChatWebSocket.MAX_MESSAGE_CHARS + 1));

        assertTrue(listener.received.isEmpty(), "nothing may be broadcast for an overlong message");
        assertTrue(sender.received.get(sender.received.size() - 1).contains("Message too long"));
    }

    // ----------------------------------------------------------------- REST

    private static HttpResponse<String> call(int port, String method, String path, String body) throws Exception {
        HttpRequest.BodyPublisher pub = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .method(method, pub)
                        .header("Content-Type", "application/json")
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void emptyOrInvalidBodiesAreClientErrorsNotServerErrors() throws Exception {
        try (BedrockApp app = Application.createApp(0, -1, dbUrl())) {
            app.start();
            int port = app.getPort();

            assertEquals(400, call(port, "POST", "/api/users", "").statusCode());
            assertEquals(400, call(port, "POST", "/api/users", "{\"name\":null,\"level\":\"x\"}").statusCode());
            assertEquals(400, call(port, "POST", "/api/users", "{\"name\":\"  \",\"level\":\"x\"}").statusCode());
            assertEquals(400, call(port, "PUT", "/api/users/1", "").statusCode());
            assertEquals(400, call(port, "POST", "/api/users", "{\"name\":\"x\"").statusCode());
        }
    }

    @Test
    void apiDoesNotAdvertiseWildcardCors() throws Exception {
        try (BedrockApp app = Application.createApp(0, -1, dbUrl())) {
            app.start();
            HttpResponse<String> r = call(app.getPort(), "GET", "/api/ping", null);
            assertTrue(r.headers().firstValue("Access-Control-Allow-Origin").isEmpty(),
                    "the example must not open its API to every origin");
        }
    }
}
