package com.dictalab.web;

import com.dictalab.config.AiPlatformProperties;
import com.dictalab.security.DictaLabPrincipal;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;

class ProviderAdminControllerTest {
    private final ObjectMapper json = new ObjectMapper();
    private final DictaLabPrincipal admin = new DictaLabPrincipal(7L, "admin@test.local", "Admin", "unused", "ADMIN", true);

    @Test void proxiesBoundedMetadataAndWriteOnlyKeyWithTrustedActor() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var received = new AtomicReference<String>();
        var method = new AtomicReference<String>();
        var path = new AtomicReference<String>();
        server.createContext("/v1/admin/gemini", exchange -> {
            assertThat(exchange.getRequestHeaders().getFirst("X-Provider-Admin-Token")).isEqualTo("m".repeat(40));
            assertThat(exchange.getRequestHeaders().getFirst("X-Admin-Actor")).isEqualTo("7");
            received.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            method.set(exchange.getRequestMethod()); path.set(exchange.getRequestURI().toString());
            byte[] reply = "{\"revision\":2,\"applied\":\"new_requests\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            try(var output = exchange.getResponseBody()) { output.write(reply); }
        });
        server.start();
        try {
            var config = new AiPlatformProperties("http://127.0.0.1:" + server.getAddress().getPort(), "s".repeat(40),
                "gemini", 30, "legacy", "legacy", "legacy", Set.of());
            var controller = new ProviderAdminController(config, json, "m".repeat(40), "python");
            assertThat(controller.save("source-a", json.readTree("{\"apiKey\":\"fake-only-key\"}"), admin).path("revision").asInt()).isEqualTo(2);
            assertThat(received.get()).contains("fake-only-key");
            assertThat(method.get()).isEqualTo("PUT");
            controller.create("new-source", json.readTree("{}"), admin);
            assertThat(method.get()).isEqualTo("POST");
            controller.probe("source-a", admin);
            assertThat(path.get()).endsWith("/source-a/probe");
            controller.pool(json.readTree("{}"), admin);
            assertThat(path.get()).endsWith("/pool/config");
            controller.delete("source-a", 2, admin);
            assertThat(method.get()).isEqualTo("DELETE");
            assertThat(path.get()).endsWith("/source-a?revision=2");
            assertThat(controller.snapshot(admin, "day", "source-a", null).toString()).doesNotContain("fake-only-key");
            assertThatThrownBy(() -> controller.snapshot(admin, "invalid", null, null)).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> controller.save("../bad", json.readTree("{}"), admin)).isInstanceOf(ResponseStatusException.class);
        } finally { server.stop(0); }
    }

    @Test void rejectsUnconfiguredOrLegacyManagementBeforeNetwork() {
        var config = new AiPlatformProperties("http://127.0.0.1:1", "s".repeat(40), "gemini", 30, "legacy", "legacy", "legacy", Set.of());
        assertThatThrownBy(() -> new ProviderAdminController(config, json, "m".repeat(40), "legacy").snapshot(admin, "day", null, null))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("503");
    }

    @Test void mapsUpstreamErrorsWithoutReturningPrivateResponse() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var status = new java.util.concurrent.atomic.AtomicInteger(400);
        server.createContext("/", exchange -> {
            byte[] reply = "private-provider-key".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), reply.length);
            try (var output = exchange.getResponseBody()) { output.write(reply); }
        });
        server.start();
        try {
            var config = new AiPlatformProperties("http://127.0.0.1:" + server.getAddress().getPort(), "s".repeat(40),
                "gemini", 30, "legacy", "legacy", "legacy", Set.of());
            var controller = new ProviderAdminController(config, json, "m".repeat(40), "python");
            for (int code : new int[]{400, 422, 404, 409, 500}) {
                status.set(code);
                int expected = code == 422 ? 400 : code == 500 ? 503 : code;
                assertThatThrownBy(() -> controller.snapshot(admin, "day", null, null))
                    .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                        assertThat(error.getStatusCode().value()).isEqualTo(expected);
                        assertThat(error.getReason()).doesNotContain("private-provider-key");
                    });
            }
            assertThatThrownBy(() -> controller.delete("bad.id", 1, admin)).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> controller.delete("source-a", -1, admin)).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> controller.snapshot(null, "day", null, null)).isInstanceOf(ResponseStatusException.class);
        } finally { server.stop(0); }
    }

    @Test void cartesiaForwardsTrustedActorAndReturnsOnlyPublicKeyMetadata() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var request = new AtomicReference<String>();
        server.createContext("/v1/admin/cartesia", exchange -> {
            assertThat(exchange.getRequestHeaders().getFirst("X-Provider-Admin-Token")).isEqualTo("m".repeat(40));
            assertThat(exchange.getRequestHeaders().getFirst("X-Admin-Actor")).isEqualTo("7");
            request.set(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
                    + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String value = exchange.getRequestMethod().equals("GET") ? """
                    {"revision":3,"keys":[{"id":"a","name":"Primary","enabled":true,"priority":10,
                    "status":"exhausted","retry_at":"2026-11-29T08:00:00Z","exhausted_at":"2026-11-29T06:00:00Z",
                    "key_mask":"fake-only-key","apiKey":"fake-only-key"}],"debug":"fake-only-key"}
                    """ : """
                    {"revision":4,"id":"a","applied":"new_requests","apiKey":"fake-only-key"}
                    """;
            byte[] reply = value.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            try (var output = exchange.getResponseBody()) { output.write(reply); }
        });
        server.start();
        try {
            var config = new AiPlatformProperties("http://127.0.0.1:" + server.getAddress().getPort(), "s".repeat(40),
                "gemini", 30, "legacy", "legacy", "legacy", Set.of());
            var controller = new ProviderAdminController(config, json, "m".repeat(40), "legacy");
            var listing = controller.cartesiaSnapshot(admin);
            assertThat(request.get()).isEqualTo("GET /v1/admin/cartesia ");
            assertThat(listing.path("revision").asInt()).isEqualTo(3);
            var key = listing.path("keys").get(0);
            assertThat(key.path("priority").asInt()).isEqualTo(10);
            assertThat(key.path("status").asText()).isEqualTo("exhausted");
            assertThat(key.path("retry_at").asText()).isEqualTo("2026-11-29T08:00:00Z");
            assertThat(key.path("key_mask").asText()).isEqualTo("••••••••");
            assertThat(listing.toString()).doesNotContain("fake-only-key");

            var created = controller.createCartesia("a", json.readTree("""
                    {"revision":3,"name":"Primary","priority":10,"enabled":true,"apiKey":"fake-only-key"}
                    """), admin);
            assertThat(request.get()).startsWith("POST /v1/admin/cartesia/a ").contains("fake-only-key");
            assertThat(created.toString()).doesNotContain("fake-only-key");
            controller.saveCartesia("a", json.readTree("""
                    {"revision":3,"name":"Primary","priority":1,"enabled":false}
                    """), admin);
            assertThat(request.get()).startsWith("PUT /v1/admin/cartesia/a ").doesNotContain("apiKey");
            controller.restoreCartesia("a", json.readTree("{\"revision\":3}"), admin);
            assertThat(request.get()).isEqualTo("POST /v1/admin/cartesia/a/restore {\"revision\":3}");
            assertThatThrownBy(() -> controller.saveCartesia("bad.id", json.readTree("{}"), admin))
                    .isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> controller.restoreCartesia("a", json.readTree("{\"revision\":-1}"), admin))
                    .isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> controller.cartesiaSnapshot(null)).isInstanceOf(ResponseStatusException.class);
        } finally { server.stop(0); }
    }
}
