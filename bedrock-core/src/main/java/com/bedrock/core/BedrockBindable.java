package com.bedrock.core;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Opts a POJO into being filled from a JSON request body.
 *
 * <p>Bedrock refuses to bind request JSON into a POJO that lacks this annotation. A POJO
 * binds every field that is present in the payload, so an unmarked class could let a client set
 * fields the developer never meant to expose (mass assignment). Marking the class is a conscious
 * decision: review its fields, add {@link BedrockIgnore} to anything sensitive, and only then
 * annotate it.</p>
 *
 * <p>Records do not need this annotation. Their constructor parameters are an explicit allow-list.</p>
 *
 * <pre>{@code
 * @BedrockBindable
 * public class ProfileForm {
 *     public String displayName;
 *     @BedrockIgnore
 *     public boolean admin;   // never set from a request
 * }
 * }</pre>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface BedrockBindable {
}
