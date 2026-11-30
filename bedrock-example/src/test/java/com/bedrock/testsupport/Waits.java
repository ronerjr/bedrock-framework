package com.bedrock.testsupport;

import java.time.Duration;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * Bounded waiting for asynchronous effects in tests.
 *
 * <p>Tests must not assume that a background thread has finished after a fixed sleep: on a loaded
 * CI machine the sleep is too short, and on a fast one it wastes time. Instead the test polls the
 * condition until it holds, or fails with a clear message once the deadline passes.</p>
 */
public final class Waits {

    private Waits() {
    }

    /**
     * Waits until {@code condition} is true.
     *
     * @param condition The state to wait for.
     * @param timeout   Maximum time to wait before the test fails.
     * @param message   Failure message if the deadline passes.
     */
    public static void eventually(BooleanSupplier condition, Duration timeout, String message) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                fail(message + " (waited " + timeout.toMillis() + " ms)");
            }
            Thread.onSpinWait();
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("Interrupted while waiting: " + message);
            }
        }
    }

    /** Shorthand with a 5-second default timeout. */
    public static void eventually(BooleanSupplier condition, String message) {
        eventually(condition, Duration.ofSeconds(5), message);
    }
}
