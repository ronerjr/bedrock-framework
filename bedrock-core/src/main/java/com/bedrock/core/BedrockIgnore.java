package com.bedrock.core;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Excludes a field (or a record component) from Bedrock JSON in both directions.
 *
 * <p>Use it for anything a client must never read or write: password hashes, internal
 * counters, audit columns. Without it, {@link BedrockJson} serializes every non-static,
 * non-transient field of a POJO, including private ones, and binds every matching key
 * of an incoming POJO payload.</p>
 *
 * <pre>{@code
 * public class Account {
 *     public String username;
 *     @BedrockIgnore
 *     private String passwordHash;
 * }
 * }</pre>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.RECORD_COMPONENT})
public @interface BedrockIgnore {
}
