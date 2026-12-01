package com.bedrock.bench;

import com.bedrock.core.BedrockApp;
import com.sun.net.httpserver.HttpServer;
import org.openjdk.jmh.annotations.*;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Latência de um lote de requisições simultâneas, em três servidores que diferem só no executor:
 *
 * <ul>
 *   <li>{@code bedrock}: {@link BedrockApp} como ele é (threads virtuais, uma por requisição);</li>
 *   <li>{@code virtual}: {@code HttpServer} do JDK com threads virtuais (o mesmo modelo do Bedrock, sem o framework);</li>
 *   <li>{@code platform200}: {@code HttpServer} do JDK com um pool fixo de 200 threads de plataforma
 *       (o tamanho padrão de pool de muitos servidores tradicionais).</li>
 * </ul>
 *
 * <p>Os três servidores usam o mesmo backlog ({@link #BACKLOG}). Antes da correção do framework, o {@code bedrock}
 * usava backlog 0, e o resultado dele dominava pela retransmissão TCP (ver o README de {@code benchmarks/}).</p>
 *
 * <p>O handler espera {@link #IO_MILLIS} ms, para simular um banco ou outro serviço. Sem essa espera, o
 * executor quase não importa. Cada operação do benchmark dispara {@link #CONCURRENCY} requisições ao mesmo
 * tempo e espera todas. O resultado é o tempo do lote inteiro. Use {@code -prof gc} para ver a alocação
 * por operação.</p>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@State(Scope.Benchmark)
@Fork(1)
@Warmup(iterations = 2, time = 3)
@Measurement(iterations = 3, time = 5)
public class ExecutorBenchmark {

    static final long IO_MILLIS = 50;
    static final int CONCURRENCY = 500;

    /**
     * Fila de conexões pendentes. Com o valor 0, o JDK usa um padrão pequeno, e um lote de 500 conexões
     * simultâneas estoura essa fila: as conexões extras esperam a retransmissão do TCP (cerca de 1 s por rodada).
     * Usamos 1024 nos três servidores, para que o executor seja a única diferença entre eles.
     */
    static final int BACKLOG = 1024;

    @Param({"bedrock", "virtual", "platform200"})
    public String server;

    private AutoCloseable stopper;
    private HttpClient client;
    private URI uri;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        if (server.equals("bedrock")) {
            BedrockApp app = BedrockApp.create(0);
            app.get("/", ctx -> {
                sleepIo();
                ctx.ok(Map.of("ok", true));
            });
            app.start();
            uri = URI.create("http://127.0.0.1:" + app.getPort() + "/");
            stopper = () -> app.stop();
        } else {
            HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), BACKLOG);
            http.createContext("/", exchange -> {
                sleepIo();
                byte[] body = "{\"ok\":true}".getBytes();
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            });
            Executor executor = server.equals("virtual")
                    ? Executors.newVirtualThreadPerTaskExecutor()
                    : Executors.newFixedThreadPool(200);
            http.setExecutor(executor);
            http.start();
            uri = URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/");
            stopper = () -> {
                http.stop(0);
                if (executor instanceof java.util.concurrent.ExecutorService es) {
                    es.shutdownNow();
                }
            };
        }
        client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .build();
    }

    @TearDown(Level.Trial)
    public void tearDown() throws Exception {
        stopper.close();
    }

    @Benchmark
    public int batch() {
        HttpRequest request = HttpRequest.newBuilder(uri).GET().build();
        List<CompletableFuture<HttpResponse<Void>>> pending = new ArrayList<>(CONCURRENCY);
        for (int i = 0; i < CONCURRENCY; i++) {
            pending.add(client.sendAsync(request, HttpResponse.BodyHandlers.discarding()));
        }
        int ok = 0;
        for (CompletableFuture<HttpResponse<Void>> f : pending) {
            if (f.join().statusCode() == 200) {
                ok++;
            }
        }
        return ok;
    }

    private static void sleepIo() {
        try {
            Thread.sleep(IO_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
