package com.bedrock.core;

/**
 * Functional interface defining a Middleware to intercept requests before they reach the Handler.
 *
 * <p><b>How to stop a request.</b> Throw an exception. The framework turns it into the HTTP response (for example
 * {@link com.bedrock.exception.BedrockAuthException} becomes 401). Writing an error response and returning
 * does <i>not</i> stop the pipeline: the Handler still runs. If it writes its own response, that response
 * replaces yours. For example, {@code ctx.badRequest(...)} followed by {@code return} does not stop the request.</p>
 *
 * <p>Middlewares that only add information (headers, a request id) can return normally, and the request
 * continues.</p>
 */
@FunctionalInterface
public interface Middleware {
    void handle(Context ctx) throws Exception;
}
