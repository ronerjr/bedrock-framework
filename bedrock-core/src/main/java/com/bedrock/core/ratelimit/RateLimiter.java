package com.bedrock.core.ratelimit;

import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 🎓 BEDROCK TUTORIAL: The Token Bucket Algorithm
 *
 * <p>Imagine a bucket that holds up to {@code capacity} tokens. Each request takes one token.
 * The bucket refills at {@code refillPerSecond} tokens per second, never beyond its capacity.
 * A client can therefore burst up to {@code capacity} requests at once, and then is held to the
 * sustained rate. If the bucket is empty, the request is refused.</p>
 *
 * <p>This class keeps one bucket per key (for example, per client IP). Each bucket has its own
 * {@link java.util.concurrent.locks.ReentrantLock}, so clients do not contend with each other.
 * Time comes from an injected clock, which makes every behaviour testable without sleeping.</p>
 *
 * <p><b>Memory.</b> One bucket per client means a flood of spoofed addresses could grow the map
 * without limit. Buckets that have been idle long enough to be full again carry no information, so
 * they are dropped once the map grows past {@code maxKeys}.</p>
 */
public final class RateLimiter {

    /** Result of a request: allowed, or refused with the time to wait for the next token. */
    public record Decision(boolean allowed, Duration retryAfter) {
        public static final Decision ALLOWED = new Decision(true, Duration.ZERO);
    }

    private final double capacity;
    private final double refillPerNano;
    private final int maxKeys;
    private final LongSupplier nanoClock;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    /**
     * @param capacity        Maximum tokens a bucket holds (the largest allowed burst). Must be at least 1.
     * @param refillPerSecond Tokens added per second in steady state. Must be positive.
     */
    public RateLimiter(int capacity, double refillPerSecond) {
        this(capacity, refillPerSecond, 10_000, System::nanoTime);
    }

    /**
     * Full constructor, used by tests to control time.
     *
     * @param capacity        Maximum tokens per bucket.
     * @param refillPerSecond Steady refill rate.
     * @param maxKeys         Number of buckets above which idle, full buckets are evicted.
     * @param nanoClock       Monotonic clock in nanoseconds.
     */
    public RateLimiter(int capacity, double refillPerSecond, int maxKeys, LongSupplier nanoClock) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be at least 1, was " + capacity);
        }
        if (!(refillPerSecond > 0) || Double.isInfinite(refillPerSecond)) {
            throw new IllegalArgumentException("refillPerSecond must be a positive finite number, was " + refillPerSecond);
        }
        if (maxKeys < 1) {
            throw new IllegalArgumentException("maxKeys must be at least 1, was " + maxKeys);
        }
        this.capacity = capacity;
        this.refillPerNano = refillPerSecond / 1_000_000_000d;
        this.maxKeys = maxKeys;
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    }

    /**
     * Takes one token from the bucket for {@code key}, if one is available.
     *
     * @param key Who is making the request, e.g. a client IP address.
     * @return The decision. When refused, {@link Decision#retryAfter()} says how long to wait.
     */
    public Decision tryAcquire(String key) {
        Objects.requireNonNull(key, "key");
        long now = nanoClock.getAsLong();
        if (buckets.size() >= maxKeys) {
            evictIdle(now);
        }
        Bucket bucket = buckets.computeIfAbsent(key, k -> new Bucket(capacity, now));
        return bucket.tryTake(now);
    }

    /** Number of keys currently tracked. Exposed for tests and monitoring. */
    public int trackedKeys() {
        return buckets.size();
    }

    /** Drops buckets that would be full by now: forgetting them changes nothing for their clients. */
    private void evictIdle(long now) {
        Iterator<Map.Entry<String, Bucket>> it = buckets.entrySet().iterator();
        while (it.hasNext()) {
            Bucket b = it.next().getValue();
            if (b.isFullAt(now)) {
                it.remove();
            }
        }
    }

    private final class Bucket {
        private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
        private double tokens;
        private long lastRefill;

        Bucket(double initialTokens, long now) {
            this.tokens = initialTokens;
            this.lastRefill = now;
        }

        Decision tryTake(long now) {
            lock.lock();
            try {
                refill(now);
                if (tokens >= 1d) {
                    tokens -= 1d;
                    return Decision.ALLOWED;
                }
                double missing = 1d - tokens;
                long waitNanos = (long) Math.ceil(missing / refillPerNano);
                return new Decision(false, Duration.ofNanos(waitNanos));
            } finally {
                lock.unlock();
            }
        }

        boolean isFullAt(long now) {
            lock.lock();
            try {
                refill(now);
                return tokens >= capacity;
            } finally {
                lock.unlock();
            }
        }

        private void refill(long now) {
            long elapsed = now - lastRefill;
            if (elapsed > 0) {
                tokens = Math.min(capacity, tokens + elapsed * refillPerNano);
                lastRefill = now;
            }
        }
    }
}
