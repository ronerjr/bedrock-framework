package com.bedrock.core;

import com.bedrock.exception.BedrockPayloadTooLargeException;
import com.sun.net.httpserver.HttpExchange;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Covers two hardening rules:
 * <ul>
 *   <li>Request bodies above {@link Context#MAX_BODY_BYTES} are rejected with HTTP 413.</li>
 *   <li>The default bind address is loopback; wildcard binding requires an explicit host.</li>
 * </ul>
 */
class BedrockBodyLimitAndBindTest {

    private static Context contextWithBody(InputStream body) throws Exception {
        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestURI()).thenReturn(new URI("/upload"));
        when(exchange.getRequestMethod()).thenReturn("POST");
        when(exchange.getRequestBody()).thenReturn(body);
        return new Context(exchange, new HashMap<>());
    }

    @Test
    void bodyAtExactlyTheLimitIsAccepted() throws Exception {
        byte[] data = new byte[(int) Context.MAX_BODY_BYTES];
        java.util.Arrays.fill(data, (byte) 'a');
        Context ctx = contextWithBody(new ByteArrayInputStream(data));

        assertEquals(data.length, ctx.body().length());
    }

    @Test
    void bodyOneByteOverTheLimitIsRejected() throws Exception {
        byte[] data = new byte[(int) Context.MAX_BODY_BYTES + 1];
        Context ctx = contextWithBody(new ByteArrayInputStream(data));

        BedrockPayloadTooLargeException ex = assertThrows(BedrockPayloadTooLargeException.class, ctx::body);
        assertEquals(Context.MAX_BODY_BYTES, ex.getMaxBytes());
    }

    @Test
    void hugeBodyIsRejectedWithoutReadingItAllIntoMemory() throws Exception {
        // An endless stream: the bounded read must stop at limit + 1 instead of looping forever.
        InputStream endless = new InputStream() {
            @Override
            public int read() {
                return 'x';
            }

            @Override
            public int read(byte[] b, int off, int len) {
                java.util.Arrays.fill(b, off, off + len, (byte) 'x');
                return len;
            }
        };
        Context ctx = contextWithBody(endless);

        assertThrows(BedrockPayloadTooLargeException.class, ctx::body);
    }

    @Test
    void oversizedRequestGets413OverHttp() throws Exception {
        try (BedrockApp app = BedrockApp.create(0)) {
            app.post("/upload", ctx -> ctx.ok(ctx.body().length()));
            app.start();

            HttpRequest request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + app.getPort() + "/upload"))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[(int) Context.MAX_BODY_BYTES + 1]))
                    .build();
            HttpResponse<String> response = HttpClient.newHttpClient()
                    .send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            assertEquals(413, response.statusCode());
            assertTrue(response.body().contains("\"status\": 413") || response.body().contains("\"status\":413"),
                    "Problem body should carry status 413: " + response.body());
        }
    }

    @Test
    void defaultBindIsLoopbackOnly() throws Exception {
        try (BedrockApp app = BedrockApp.create(0).enableWebSockets(0)) {
            app.get("/ping", ctx -> ctx.ok("pong"));
            app.start();

            InetSocketAddress http = (InetSocketAddress) app.getHttpServer().getAddress();
            assertTrue(http.getAddress().isLoopbackAddress(), "HTTP must bind to loopback by default");
            assertEquals("127.0.0.1", BedrockApp.DEFAULT_HOST);
            assertEquals("127.0.0.1", app.getWebSocketServer().getHost());
        }
    }

    @Test
    void explicitWildcardHostIsHonoured() throws Exception {
        try (BedrockApp app = BedrockApp.create("0.0.0.0", 0)) {
            app.start();

            InetSocketAddress http = (InetSocketAddress) app.getHttpServer().getAddress();
            assertTrue(http.getAddress().isAnyLocalAddress(), "explicit 0.0.0.0 must be honoured");
        }
    }

    @Test
    void devToolsAreServedByDefaultAndCanBeDisabled() throws Exception {
        try (BedrockApp app = BedrockApp.create(0)) {
            app.start();
            assertEquals(200, httpGet(app.getPort(), "/bedrock/api/routes").statusCode());
        }
        try (BedrockApp app = BedrockApp.create(0).devTools(false)) {
            app.start();
            assertEquals(404, httpGet(app.getPort(), "/bedrock/api/routes").statusCode());
            assertEquals(404, httpGet(app.getPort(), "/bedrock/ui").statusCode());
        }
    }

    private static HttpResponse<String> httpGet(int port, String path) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
