package com.bedrock.exception;

/**
 * Thrown when a client has exhausted its request budget.
 *
 * <p>By convention, an unhandled {@code BedrockRateLimitedException} produces an HTTP 429 Too Many Requests
 * response with a {@code Retry-After} header (RFC 6585 and RFC 9110).</p>
 */
public class BedrockRateLimitedException extends BedrockException {

    private final long retryAfterSeconds;

    public BedrockRateLimitedException(long retryAfterSeconds) {
        super(
                "Too many requests: the rate limit for this client has been exceeded.",
                "Wait " + retryAfterSeconds + " second(s) before sending another request."
        );
        this.retryAfterSeconds = retryAfterSeconds;
    }

    /** @return Whole seconds the client should wait before retrying (at least 1). */
    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
