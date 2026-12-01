package com.bedrock.bench;

import com.sun.net.httpserver.HttpServer;

import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Memória do servidor com N requisições em andamento ao mesmo tempo.
 *
 * <p>Uso: {@code java MemoryProbe <virtual|platform200> <N> <segundos-de-espera>}. Roda cada variante numa JVM
 * própria. O cliente roda no mesmo processo, então o RSS inclui o cliente. Compare as variantes entre si, e não
 * o valor absoluto.</p>
 *
 * <p>Threads virtuais não aparecem na contagem de threads de plataforma. Por isso o número de threads de
 * plataforma é mostrado separado.</p>
 */
public class MemoryProbe {

    public static void main(String[] args) throws Exception {
        String kind = args[0];
        int n = Integer.parseInt(args[1]);
        long waitMillis = Long.parseLong(args[2]) * 1000L;

        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 1024);
        http.createContext("/", exchange -> {
            try {
                Thread.sleep(waitMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "{\"ok\":true}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        Executor executor = kind.equals("virtual")
                ? Executors.newVirtualThreadPerTaskExecutor()
                : Executors.newFixedThreadPool(200);
        http.setExecutor(executor);
        http.start();

        URI uri = URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/");
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .build();
        HttpRequest request = HttpRequest.newBuilder(uri).GET().build();

        long rssAntes = rssKb();
        int threadsAntes = ManagementFactory.getThreadMXBean().getThreadCount();

        List<CompletableFuture<HttpResponse<Void>>> pending = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            pending.add(client.sendAsync(request, HttpResponse.BodyHandlers.discarding()));
        }

        // Amostra no meio da espera, com as requisições em andamento
        Thread.sleep(Math.max(500, waitMillis / 2));
        long rssPico = rssKb();
        int threadsPico = ManagementFactory.getThreadMXBean().getThreadCount();

        int ok = 0;
        for (CompletableFuture<HttpResponse<Void>> f : pending) {
            if (f.join().statusCode() == 200) {
                ok++;
            }
        }
        http.stop(0);
        System.out.printf("%-12s N=%d espera=%ds | RSS antes=%d KB, durante=%d KB, delta=%d KB | "
                        + "threads de plataforma antes=%d, durante=%d | ok=%d%n",
                kind, n, waitMillis / 1000, rssAntes, rssPico, rssPico - rssAntes,
                threadsAntes, threadsPico, ok);
        System.exit(0);
    }

    private static long rssKb() throws Exception {
        for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
            if (line.startsWith("VmRSS:")) {
                return Long.parseLong(line.replaceAll("[^0-9]", ""));
            }
        }
        return -1;
    }
}
