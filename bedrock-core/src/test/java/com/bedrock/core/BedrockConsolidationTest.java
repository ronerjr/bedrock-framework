package com.bedrock.core;

import com.bedrock.exception.BedrockException;
import com.bedrock.exception.BedrockValidationException;
import com.bedrock.ioc.BedrockContainer;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for the 2.0 consolidation: strict routing, strict JSON, deterministic IoC. */
class BedrockConsolidationTest {

    // ---------------------------------------------------------------- router

    @Test
    void duplicateRouteIsRejectedAtRegistration() {
        Router router = new Router();
        router.addRoute("GET", "/x", ctx -> {});
        BedrockException ex = assertThrows(BedrockException.class, () -> router.addRoute("get", "/x", ctx -> {}));
        assertTrue(ex.getReason().contains("Duplicate route"), ex.getReason());
    }

    @Test
    void encodedSlashDoesNotChangeSegmentCount() {
        Router router = new Router();
        router.addRoute("GET", "/files/{name}", ctx -> {});
        Map<String, String> params = new HashMap<>();
        // %2F is one segment on the wire; it must match {name} and decode to "a/b"
        assertNotNull(router.findHandler("GET", "/files/a%2Fb", params));
        assertEquals("a/b", params.get("name"));
    }

    @Test
    void plusInPathIsNotDecodedAsSpace() {
        Router router = new Router();
        router.addRoute("GET", "/t/{v}", ctx -> {});
        Map<String, String> params = new HashMap<>();
        assertNotNull(router.findHandler("GET", "/t/a+b", params));
        assertEquals("a+b", params.get("v"));
    }

    @Test
    void routeMatchingWorksOverHttpOnRawPath() throws Exception {
        try (BedrockApp app = BedrockApp.create(0)) {
            app.get("/files/{name}", ctx -> ctx.ok(ctx.pathParam("name")));
            app.start();
            HttpResponse<String> r = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.getPort() + "/files/a%20b")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode());
            assertEquals("\"a b\"", r.body());
        }
    }

    // ------------------------------------------------------------ strict JSON

    @Test
    void leadingZerosAreRejected() {
        assertThrows(BedrockValidationException.class, () -> BedrockJson.fromJson("01", Object.class));
        assertThrows(BedrockValidationException.class, () -> BedrockJson.fromJson("-00", Object.class));
        assertEquals(0L, BedrockJson.fromJson("0", Object.class));
    }

    @Test
    void numbersNeedDigitsAfterPointAndExponent() {
        assertThrows(BedrockValidationException.class, () -> BedrockJson.fromJson("1.", Object.class));
        assertThrows(BedrockValidationException.class, () -> BedrockJson.fromJson("1e+", Object.class));
    }

    @Test
    void invalidEscapesAreRejected() {
        assertThrows(BedrockValidationException.class, () -> BedrockJson.fromJson("\"\\x\"", Object.class));
        assertEquals("a/b", BedrockJson.fromJson("\"a\\/b\"", Object.class));
    }

    @Test
    void rawControlCharactersInStringsAreRejected() {
        assertThrows(BedrockValidationException.class, () -> BedrockJson.fromJson("\"line\nbreak\"", Object.class));
        assertEquals("line\nbreak", BedrockJson.fromJson("\"line\\nbreak\"", Object.class));
    }

    // ------------------------------------------------------------------- IoC

    public interface Greeter { String hi(); }
    public static class EnglishGreeter implements Greeter { public String hi() { return "hi"; } }
    public static class PortugueseGreeter implements Greeter { public String hi() { return "oi"; } }

    public static class Consumer {
        final Greeter greeter;
        public Consumer(Greeter greeter) { this.greeter = greeter; }
    }

    @Test
    void ambiguousImplementationsFailInsteadOfGuessing() {
        BedrockContainer container = new BedrockContainer();
        BedrockException ex = assertThrows(BedrockException.class,
                () -> container.register(EnglishGreeter.class, PortugueseGreeter.class, Consumer.class));
        assertTrue(ex.getReason().contains("Ambiguous"), ex.getReason());
    }

    @Test
    void explicitBindingResolvesAmbiguity() {
        BedrockContainer container = new BedrockContainer();
        container.bind(Greeter.class, PortugueseGreeter.class);
        container.register(EnglishGreeter.class, PortugueseGreeter.class, Consumer.class);
        assertEquals("oi", container.getBean(Consumer.class).greeter.hi());
    }

    // --------------------------------------------------- opt-in POJO binding

    public static class UnmarkedForm {
        public String displayName;
    }

    @com.bedrock.core.BedrockBindable
    public static class MarkedForm {
        public String displayName;
    }

    @Test
    void unmarkedPojoIsRefusedForRequestBinding() {
        BedrockException ex = assertThrows(BedrockException.class,
                () -> BedrockJson.fromJson("{\"displayName\":\"x\"}", UnmarkedForm.class));
        assertTrue(ex.getReason().contains("@BedrockBindable"), ex.getReason());
    }

    @Test
    void markedPojoBindsAsBefore() {
        MarkedForm form = BedrockJson.fromJson("{\"displayName\":\"Ada\"}", MarkedForm.class);
        assertEquals("Ada", form.displayName);
    }
}
