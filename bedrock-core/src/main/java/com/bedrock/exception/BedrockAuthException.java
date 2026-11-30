package com.bedrock.exception;

/**
 * Thrown when a request lacks valid credentials.
 *
 * <p>By convention an unhandled {@code BedrockAuthException} produces an HTTP 401 Unauthorized response
 * with a {@code WWW-Authenticate: Bearer} challenge (RFC 6750). The response carries a generic message:
 * telling an attacker exactly why a token failed (wrong signature, expired, malformed) helps them forge one.</p>
 */
public class BedrockAuthException extends BedrockException {

    public BedrockAuthException(String reason) {
        super(reason, "Send a valid bearer token in the Authorization header: 'Authorization: Bearer <token>'.");
    }
}
