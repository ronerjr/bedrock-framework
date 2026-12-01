package com.bedrock;

import com.bedrock.core.BedrockApp;
import com.bedrock.exception.BedrockException;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class AcceptBacklogTest {

    @Test
    void defaultBacklogIsNotTheSmallJdkDefault() {
        BedrockApp app = BedrockApp.create(0);
        assertEquals(BedrockApp.DEFAULT_ACCEPT_BACKLOG, app.getAcceptBacklog());
        assertEquals(1024, app.getAcceptBacklog());
    }

    @Test
    void rejectsValuesBelowOne() {
        BedrockApp app = BedrockApp.create(0);
        assertThrows(BedrockException.class, () -> app.acceptBacklog(0));
        assertThrows(BedrockException.class, () -> app.acceptBacklog(-5));
        assertEquals(BedrockApp.DEFAULT_ACCEPT_BACKLOG, app.getAcceptBacklog());
    }

    @Test
    void cannotChangeOnceRunning() {
        BedrockApp app = BedrockApp.create(0);
        app.start();
        try {
            assertThrows(BedrockException.class, () -> app.acceptBacklog(16));
        } finally {
            app.stop();
        }
    }

    /**
     * Regression for the burst case: 500 simultaneous requests, each handler waiting 50 ms.
     * With the JDK's default backlog (0) this batch took more than one second, because the extra connections
     * waited for TCP retransmission. With 1024 it finishes in roughly 100 to 200 ms. The threshold is loose
     * on purpose, to tolerate slow CI machines.
     */
    @Test
    void burstOf500ConnectionsDoesNotStallOnTcpRetransmission() throws Exception {
        BedrockApp app = BedrockApp.create(0);
        app.get("/", ctx -> {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ctx.ok(Map.of("ok", true));
        });
        app.start();
        try {
            URI uri = URI.create("http://127.0.0.1:" + app.getPort() + "/");
            HttpClient client = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .executor(Executors.newVirtualThreadPerTaskExecutor())
                    .build();
            HttpRequest request = HttpRequest.newBuilder(uri).GET().build();

            long start = System.nanoTime();
            List<CompletableFuture<HttpResponse<Void>>> pending = new ArrayList<>();
            for (int i = 0; i < 500; i++) {
                pending.add(client.sendAsync(request, HttpResponse.BodyHandlers.discarding()));
            }
            int ok = 0;
            for (CompletableFuture<HttpResponse<Void>> f : pending) {
                if (f.join().statusCode() == 200) {
                    ok++;
                }
            }
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;

            assertEquals(500, ok, "every request in the burst must succeed");
            assertTrue(elapsedMs < 800, "burst took " + elapsedMs + " ms; expected well under 800 ms");
        } finally {
            app.stop();
        }
    }
}
