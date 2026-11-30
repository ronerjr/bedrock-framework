package com.bedrock.core;

import com.bedrock.core.ratelimit.RateLimiter;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** Deterministic tests: a fake clock replaces sleeping. */
class RateLimiterTest {

    /** A clock the test moves by hand. */
    private static final class FakeClock {
        final AtomicLong nanos = new AtomicLong(1_000_000_000L);
        void advance(Duration d) { nanos.addAndGet(d.toNanos()); }
    }

    @Test
    void burstUpToCapacityIsAllowedThenRefused() {
        FakeClock clock = new FakeClock();
        RateLimiter limiter = new RateLimiter(3, 1, 100, clock.nanos::get);
        assertTrue(limiter.tryAcquire("a").allowed());
        assertTrue(limiter.tryAcquire("a").allowed());
        assertTrue(limiter.tryAcquire("a").allowed());
        RateLimiter.Decision refused = limiter.tryAcquire("a");
        assertFalse(refused.allowed());
        assertEquals(Duration.ofSeconds(1), refused.retryAfter(), "one token at 1/s takes one second");
    }

    @Test
    void tokensRefillOverTimeButNeverBeyondCapacity() {
        FakeClock clock = new FakeClock();
        RateLimiter limiter = new RateLimiter(2, 2, 100, clock.nanos::get); // 2 tokens per second
        limiter.tryAcquire("a");
        limiter.tryAcquire("a");
        assertFalse(limiter.tryAcquire("a").allowed());

        clock.advance(Duration.ofMillis(500)); // one token back
        assertTrue(limiter.tryAcquire("a").allowed());
        assertFalse(limiter.tryAcquire("a").allowed());

        clock.advance(Duration.ofHours(1)); // long idle: refills to capacity, not beyond
        assertTrue(limiter.tryAcquire("a").allowed());
        assertTrue(limiter.tryAcquire("a").allowed());
        assertFalse(limiter.tryAcquire("a").allowed());
    }

    @Test
    void clientsHaveIndependentBuckets() {
        FakeClock clock = new FakeClock();
        RateLimiter limiter = new RateLimiter(1, 1, 100, clock.nanos::get);
        assertTrue(limiter.tryAcquire("alice").allowed());
        assertFalse(limiter.tryAcquire("alice").allowed());
        assertTrue(limiter.tryAcquire("bob").allowed(), "bob must not be affected by alice");
    }

    @Test
    void idleFullBucketsAreEvictedToBoundMemory() {
        FakeClock clock = new FakeClock();
        RateLimiter limiter = new RateLimiter(1, 10, 5, clock.nanos::get);
        for (int i = 0; i < 5; i++) {
            limiter.tryAcquire("client-" + i);
        }
        assertEquals(5, limiter.trackedKeys());

        clock.advance(Duration.ofSeconds(1)); // every bucket is full again by now
        limiter.tryAcquire("newcomer");
        assertTrue(limiter.trackedKeys() <= 2, "idle full buckets should have been dropped, tracking "
                + limiter.trackedKeys());
    }

    @Test
    void concurrentRequestsNeverOverspendTheBudget() throws Exception {
        RateLimiter limiter = new RateLimiter(50, 0.000001, 100, System::nanoTime); // effectively no refill
        AtomicInteger allowed = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?>[] futures = new Future<?>[400];
            for (int i = 0; i < futures.length; i++) {
                futures[i] = pool.submit(() -> {
                    start.await();
                    if (limiter.tryAcquire("shared").allowed()) {
                        allowed.incrementAndGet();
                    }
                    return null;
                });
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(50, allowed.get(), "exactly the burst capacity may pass, however many threads race");
    }

    @Test
    void invalidParametersAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new RateLimiter(0, 1));
        assertThrows(IllegalArgumentException.class, () -> new RateLimiter(1, 0));
        assertThrows(IllegalArgumentException.class, () -> new RateLimiter(1, Double.POSITIVE_INFINITY));
    }

    @Test
    void appRateLimitAnswers429WithRetryAfter() throws Exception {
        try (BedrockApp app = BedrockApp.create(0)) {
            app.rateLimit(2, 0.5); // burst of 2, then one request every two seconds
            app.get("/ping", ctx -> ctx.ok("pong"));
            app.start();

            HttpClient client = HttpClient.newHttpClient();
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.getPort() + "/ping")).GET().build();
            assertEquals(200, client.send(req, HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(200, client.send(req, HttpResponse.BodyHandlers.ofString()).statusCode());

            HttpResponse<String> limited = client.send(req, HttpResponse.BodyHandlers.ofString());
            assertEquals(429, limited.statusCode());
            assertTrue(limited.headers().firstValue("Retry-After").isPresent());
            long retry = Long.parseLong(limited.headers().firstValue("Retry-After").orElseThrow());
            assertTrue(retry >= 1 && retry <= 2, "Retry-After should be about two seconds, was " + retry);
            assertTrue(limited.body().contains("\"status\": 429") || limited.body().contains("\"status\":429"));
        }
    }
}
