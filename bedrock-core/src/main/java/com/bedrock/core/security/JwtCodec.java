package com.bedrock.core.security;

import com.bedrock.core.BedrockJson;
import com.bedrock.exception.BedrockAuthException;
import com.bedrock.exception.BedrockException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 🎓 BEDROCK TUTORIAL: JSON Web Tokens (RFC 7519) from First Principles
 *
 * <p><b>Educational implementation. It has not been independently security-reviewed.
 * For production, use a maintained library and a managed key store.</b></p>
 *
 * <p>A JWT is three Base64url parts joined by dots: {@code header.payload.signature}. The header names
 * the algorithm, the payload holds the claims (who, until when), and the signature is an HMAC-SHA256
 * over the first two parts, computed with a secret that only the server knows. Anyone can read the
 * claims. Nobody without the secret can change them and keep the signature valid.</p>
 *
 * <p>Four rules make verification safe. Each one answers a real attack:</p>
 * <ol>
 *   <li><b>Fixed algorithm.</b> The server accepts only {@code HS256}. Accepting the algorithm named in
 *       the token lets an attacker choose {@code none} (no signature) or switch an RSA setup to HMAC.</li>
 *   <li><b>Constant-time comparison.</b> {@link MessageDigest#isEqual} takes the same time whether the first
 *       byte or the last byte differs, so timing cannot reveal the correct signature byte by byte.</li>
 *   <li><b>Strong secret.</b> HMAC-SHA256 needs a key of at least 256 bits. A short, guessable secret can be
 *       brute-forced offline from any token the attacker has seen.</li>
 *   <li><b>Time claims.</b> {@code exp} (expiry) and {@code nbf} (not before) bound how long a stolen token
 *       stays useful.</li>
 * </ol>
 */
public final class JwtCodec {

    /** 256 bits: the output size of SHA-256, and the smallest key HS256 should use. */
    public static final int MIN_SECRET_BYTES = 32;

    private static final String ALGORITHM = "HS256";
    private static final String HEADER_JSON = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}";
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private JwtCodec() {
    }

    /**
     * Creates a signed token.
     *
     * @param claims Claims to include, for example {@code sub}, {@code exp} (epoch seconds).
     * @param secret The signing key, at least {@link #MIN_SECRET_BYTES} bytes.
     * @return The compact serialized token.
     */
    public static String sign(Map<String, ?> claims, byte[] secret) {
        requireStrongSecret(secret);
        String header = ENCODER.encodeToString(HEADER_JSON.getBytes(StandardCharsets.UTF_8));
        String payload = ENCODER.encodeToString(BedrockJson.toJson(claims).getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;
        return signingInput + "." + ENCODER.encodeToString(hmac(secret, signingInput));
    }

    /**
     * Verifies a token and returns its claims.
     *
     * @param token  The compact token, without the {@code Bearer } prefix.
     * @param secret The key the token was signed with.
     * @param now    The current time, used for {@code exp} and {@code nbf}.
     * @return An unmodifiable copy of the claims.
     * @throws BedrockAuthException If the token is malformed, uses another algorithm, has a bad signature,
     *                              or is expired or not yet valid.
     */
    public static Map<String, Object> verify(String token, byte[] secret, Instant now) {
        requireStrongSecret(secret);
        if (token == null || token.isEmpty()) {
            throw new BedrockAuthException("Missing token.");
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) {
            throw new BedrockAuthException("Malformed token: expected three parts.");
        }

        // 1. Fixed algorithm: decide from the server's policy, never from the token alone
        Map<String, Object> header = decodeObject(parts[0], "header");
        if (!ALGORITHM.equals(header.get("alg"))) {
            throw new BedrockAuthException("Unsupported algorithm: only HS256 is accepted.");
        }

        // 2. Constant-time signature check
        byte[] expected = hmac(secret, parts[0] + "." + parts[1]);
        byte[] actual;
        try {
            actual = DECODER.decode(parts[2]);
        } catch (IllegalArgumentException e) {
            throw new BedrockAuthException("Malformed token: signature is not Base64url.");
        }
        if (!MessageDigest.isEqual(expected, actual)) {
            throw new BedrockAuthException("Signature mismatch.");
        }

        // 3. Time claims
        Map<String, Object> claims = decodeObject(parts[1], "payload");
        long nowSeconds = now.getEpochSecond();
        if (claims.containsKey("exp") && nowSeconds >= numericClaim(claims, "exp")) {
            throw new BedrockAuthException("Token has expired.");
        }
        if (claims.containsKey("nbf") && nowSeconds < numericClaim(claims, "nbf")) {
            throw new BedrockAuthException("Token is not valid yet.");
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(claims));
    }

    /** Refuses keys that are too short to resist offline guessing. */
    public static void requireStrongSecret(byte[] secret) {
        if (secret == null || secret.length < MIN_SECRET_BYTES) {
            throw new BedrockException(
                    "JWT secret must be at least " + MIN_SECRET_BYTES + " bytes (256 bits); got "
                            + (secret == null ? 0 : secret.length) + ".",
                    "Generate a random key, for example 32 bytes from SecureRandom, and load it from an environment variable.");
        }
    }

    private static byte[] hmac(byte[] secret, String signingInput) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is required by every Java 21 runtime", e);
        }
    }

    private static Map<String, Object> decodeObject(String part, String name) {
        String json;
        try {
            json = new String(DECODER.decode(part), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new BedrockAuthException("Malformed token: " + name + " is not Base64url.");
        }
        try {
            Map<String, Object> map = BedrockJson.fromJson(json, Map.class);
            if (map == null) {
                throw new BedrockAuthException("Malformed token: " + name + " is empty.");
            }
            return map;
        } catch (BedrockException | ClassCastException e) {
            // A JSON array or scalar where an object was expected
            throw new BedrockAuthException("Malformed token: " + name + " is not a JSON object.");
        }
    }

    private static long numericClaim(Map<String, Object> claims, String name) {
        if (claims.get(name) instanceof Number n) {
            return n.longValue();
        }
        throw new BedrockAuthException("Malformed token: claim '" + name + "' must be a number of seconds.");
    }
}
