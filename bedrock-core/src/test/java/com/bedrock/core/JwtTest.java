package com.bedrock.core;

import com.bedrock.core.security.JwtCodec;
import com.bedrock.exception.BedrockAuthException;
import com.bedrock.exception.BedrockException;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JwtTest {

    private static final byte[] SECRET = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
    private static final Instant NOW = Instant.ofEpochSecond(1_800_000_000L);

    /**
     * Vector computed outside Bedrock with openssl:
     * {@code openssl dgst -sha256 -hmac <secret> -binary} over the header and payload below.
     */
    private static final String VECTOR_TOKEN =
            "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJhZGEiLCJleHAiOjQxMDI0NDQ4MDB9"
                    + ".PoTWVBJDTgsg3kJyxx7wBtDhIsBRXY03TUPmOCJQLPQ";

    private static String b64(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static BedrockAuthException rejected(String token) {
        return assertThrows(BedrockAuthException.class, () -> JwtCodec.verify(token, SECRET, NOW));
    }

    @Test
    void verifiesAnExternallyComputedToken() {
        Map<String, Object> claims = JwtCodec.verify(VECTOR_TOKEN, SECRET, NOW);
        assertEquals("ada", claims.get("sub"));
        assertEquals(4102444800L, claims.get("exp"));
    }

    @Test
    void signThenVerifyRoundTrips() {
        String token = JwtCodec.sign(Map.of("sub", "grace", "exp", NOW.getEpochSecond() + 60), SECRET);
        assertEquals("grace", JwtCodec.verify(token, SECRET, NOW).get("sub"));
    }

    @Test
    void wrongSecretFailsTheSignature() {
        String token = JwtCodec.sign(Map.of("sub", "grace"), SECRET);
        byte[] other = "fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.US_ASCII);
        BedrockAuthException ex = assertThrows(BedrockAuthException.class, () -> JwtCodec.verify(token, other, NOW));
        assertEquals("Signature mismatch.", ex.getReason());
    }

    @Test
    void tamperedPayloadFailsTheSignature() {
        String[] parts = VECTOR_TOKEN.split("\\.");
        String forgedPayload = b64("{\"sub\":\"admin\",\"exp\":4102444800}");
        assertEquals("Signature mismatch.", rejected(parts[0] + "." + forgedPayload + "." + parts[2]).getReason());
    }

    @Test
    void noneAlgorithmIsRejected() {
        String token = b64("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "." + b64("{\"sub\":\"admin\"}") + ".";
        assertTrue(rejected(token).getReason().contains("only HS256"));
    }

    @Test
    void otherAlgorithmsAreRejectedEvenWithAValidLookingSignature() {
        String token = b64("{\"alg\":\"HS512\"}") + "." + b64("{\"sub\":\"ada\"}") + "." + "AAAA";
        assertTrue(rejected(token).getReason().contains("only HS256"));
    }

    @Test
    void expiredTokenIsRejected() {
        String token = JwtCodec.sign(Map.of("sub", "ada", "exp", NOW.getEpochSecond() - 1), SECRET);
        assertEquals("Token has expired.", rejected(token).getReason());
    }

    @Test
    void tokenNotYetValidIsRejected() {
        String token = JwtCodec.sign(Map.of("sub", "ada", "nbf", NOW.getEpochSecond() + 300), SECRET);
        assertEquals("Token is not valid yet.", rejected(token).getReason());
    }

    @Test
    void malformedTokensAreRejectedAsAuthErrors() {
        assertEquals("Missing token.", rejected("").getReason());
        assertTrue(rejected("only.two").getReason().contains("three parts"));
        // The header is parsed first; the payload is parsed only after its signature is verified,
        // so unauthenticated input is never interpreted as claims.
        assertTrue(rejected(b64("[1,2]") + ".x.y").getReason().contains("header"));
        assertEquals("Signature mismatch.", rejected(b64("{\"alg\":\"HS256\"}") + "." + b64("not json") + ".AAAA").getReason());
    }

    @Test
    void shortSecretIsRefused() {
        assertThrows(BedrockException.class, () -> JwtCodec.sign(Map.of("sub", "x"), new byte[16]));
        assertThrows(BedrockException.class, () -> JwtCodec.verify(VECTOR_TOKEN, new byte[16], NOW));
    }

    @Test
    void protectedRouteAnswers401WithChallengeAndNoDetails() throws Exception {
        try (BedrockApp app = BedrockApp.create(0)) {
            app.requireJwt(SECRET, "/api/");
            app.get("/api/me", ctx -> ctx.ok(ctx.claims().get("sub")));
            app.get("/public", ctx -> ctx.ok("open"));
            app.start();
            HttpClient client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + app.getPort();

            HttpResponse<String> none = client.send(HttpRequest.newBuilder(URI.create(base + "/api/me")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, none.statusCode());
            assertEquals("Bearer error=\"invalid_token\"", none.headers().firstValue("WWW-Authenticate").orElseThrow());
            assertTrue(none.body().contains("Missing or invalid bearer token."), none.body());
            assertFalse(none.body().contains("Signature"), "401 body must not explain the failure");

            HttpResponse<String> forged = client.send(HttpRequest.newBuilder(URI.create(base + "/api/me"))
                            .header("Authorization", "Bearer " + VECTOR_TOKEN.replace('.', 'x')).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, forged.statusCode());

            HttpResponse<String> valid = client.send(HttpRequest.newBuilder(URI.create(base + "/api/me"))
                            .header("Authorization", "Bearer " + VECTOR_TOKEN).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, valid.statusCode());
            assertEquals("\"ada\"", valid.body());

            HttpResponse<String> open = client.send(HttpRequest.newBuilder(URI.create(base + "/public")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, open.statusCode(), "paths outside the prefix stay public");
        }
    }
}
