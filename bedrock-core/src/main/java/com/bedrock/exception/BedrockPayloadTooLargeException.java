package com.bedrock.exception;

/**
 * Thrown when a request body exceeds the configured maximum size.
 *
 * <p>By convention in Bedrock, an unhandled {@code BedrockPayloadTooLargeException} produces
 * an HTTP 413 Payload Too Large response (RFC 7807 Problem Details).</p>
 */
public class BedrockPayloadTooLargeException extends BedrockException {

    private final long maxBytes;

    public BedrockPayloadTooLargeException(long maxBytes) {
        super(
                "Request body exceeds the maximum allowed size of " + maxBytes + " bytes",
                "Send a smaller payload, or raise the limit if your application really needs bigger bodies."
        );
        this.maxBytes = maxBytes;
    }

    public long getMaxBytes() {
        return maxBytes;
    }
}
