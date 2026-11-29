package com.dictalab.web;

import com.dictalab.config.AiPlatformProperties;
import com.dictalab.security.DictaLabPrincipal;
import com.dictalab.service.BoundedProviderBody;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Admin-only proxy. Provider storage and encryption remain inside the AI service. */
@RestController
@RequestMapping("/api/admin")
public class ProviderAdminController {
    private static final Pattern SOURCE_ID = Pattern.compile("[a-zA-Z0-9_-]{1,64}");
    private static final List<String> CARTESIA_SOURCE_FIELDS = List.of(
            "id", "name", "priority", "enabled", "exhausted_at", "retry_at", "status");

    private enum Provider {
        GEMINI("gemini", "Gemini"), CARTESIA("cartesia", "Cartesia");

        private final String route;
        private final String name;

        Provider(String route, String name) {
            this.route = route;
            this.name = name;
        }
    }

    private final AiPlatformProperties config;
    private final ObjectMapper json;
    private final String token;
    private final String transport;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();

    public ProviderAdminController(AiPlatformProperties config, ObjectMapper json,
            @Value("${DICTALAB_AI_PROVIDER_ADMIN_TOKEN:}") String token,
            @Value("${dictalab.ai.platform.text-transport:legacy}") String transport) {
        this.config = config; this.json = json; this.token = token; this.transport = transport;
    }

    @ModelAttribute
    void noCache(HttpServletResponse response) { response.setHeader("Cache-Control", "no-store"); }

    @GetMapping("/gemini")
    public JsonNode snapshot(@AuthenticationPrincipal DictaLabPrincipal actor,
            @RequestParam(defaultValue="day") String period, @RequestParam(required=false) String source,
            @RequestParam(required=false) Long before) {
        if (!period.matches("day|month") || source != null && !validSourceId(source)
                || before != null && before < 1) throw invalid(Provider.GEMINI);
        String query = "?period=" + period + (source == null ? "" : "&source=" + source)
                + (before == null ? "" : "&before=" + before);
        return exchange(Provider.GEMINI, "GET", query, null, actor);
    }

    @PutMapping("/gemini/{id}")
    public JsonNode save(@PathVariable String id, @RequestBody JsonNode body,
                         @AuthenticationPrincipal DictaLabPrincipal actor) {
        return saveSource(Provider.GEMINI, "PUT", id, body, actor);
    }

    @PostMapping("/gemini/{id}")
    public JsonNode create(@PathVariable String id, @RequestBody JsonNode body,
                          @AuthenticationPrincipal DictaLabPrincipal actor) {
        return saveSource(Provider.GEMINI, "POST", id, body, actor);
    }

    private JsonNode saveSource(Provider provider, String method, String id, JsonNode body, DictaLabPrincipal actor) {
        if (!validSourceId(id) || !body.isObject()) throw invalid(provider);
        String encoded = json.writeValueAsString(body);
        if (encoded.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 8192) throw invalid(provider);
        return exchange(provider, method, "/" + id, encoded, actor);
    }

    @DeleteMapping("/gemini/{id}")
    public JsonNode delete(@PathVariable String id, @RequestParam long revision,
                          @AuthenticationPrincipal DictaLabPrincipal actor) {
        if (!validSourceId(id) || revision < 0) throw invalid(Provider.GEMINI);
        return exchange(Provider.GEMINI, "DELETE", "/" + id + "?revision=" + revision, null, actor);
    }

    @PostMapping("/gemini/{id}/probe")
    public JsonNode probe(@PathVariable String id, @AuthenticationPrincipal DictaLabPrincipal actor) {
        if (!validSourceId(id)) throw invalid(Provider.GEMINI);
        return exchange(Provider.GEMINI, "POST", "/" + id + "/probe", "{}", actor);
    }

    @PutMapping("/gemini/pool/config")
    public JsonNode pool(@RequestBody JsonNode body, @AuthenticationPrincipal DictaLabPrincipal actor) {
        if (!body.isObject() || body.toString().length() > 2048) throw invalid(Provider.GEMINI);
        return exchange(Provider.GEMINI, "PUT", "/pool/config", json.writeValueAsString(body), actor);
    }

    @GetMapping("/cartesia")
    public JsonNode cartesiaSnapshot(@AuthenticationPrincipal DictaLabPrincipal actor) {
        return exchange(Provider.CARTESIA, "GET", "", null, actor);
    }

    @PostMapping("/cartesia/{id}")
    public JsonNode createCartesia(@PathVariable String id, @RequestBody JsonNode body,
            @AuthenticationPrincipal DictaLabPrincipal actor) {
        return saveSource(Provider.CARTESIA, "POST", id, body, actor);
    }

    @PutMapping("/cartesia/{id}")
    public JsonNode saveCartesia(@PathVariable String id, @RequestBody JsonNode body,
            @AuthenticationPrincipal DictaLabPrincipal actor) {
        return saveSource(Provider.CARTESIA, "PUT", id, body, actor);
    }

    @PostMapping("/cartesia/{id}/restore")
    public JsonNode restoreCartesia(@PathVariable String id, @RequestBody JsonNode body,
            @AuthenticationPrincipal DictaLabPrincipal actor) {
        var revision = body.path("revision");
        if (!validSourceId(id) || !revision.isIntegralNumber() || !revision.canConvertToLong()
                || revision.asLong() < 0) throw invalid(Provider.CARTESIA);
        String encoded = json.createObjectNode().put("revision", revision.asLong()).toString();
        return exchange(Provider.CARTESIA, "POST", "/" + id + "/restore", encoded, actor);
    }

    private JsonNode exchange(Provider provider, String method, String suffix, String body, DictaLabPrincipal actor) {
        if (actor == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        if (!token.matches("[!-~]{32,256}") || provider == Provider.GEMINI && !transport.equals("python"))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "Quản lý " + provider.name + " cần cấu hình kết nối quản trị với dịch vụ AI.");
        var request = HttpRequest.newBuilder(URI.create(config.baseUrl() + "/v1/admin/" + provider.route + suffix))
                .timeout(Duration.ofSeconds(20)).header("X-Provider-Admin-Token", token)
                .header("X-Admin-Actor", Long.toString(actor.id())).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
        var pending = http.sendAsync(request, ignored -> BoundedProviderBody.bytes(2_000_000));
        try {
            // The internal endpoint returns at most 90 days of aggregates and 50 audit entries.
            var response = pending.get(20, TimeUnit.SECONDS);
            if (response.body().length > 2_000_000) throw new IllegalStateException("Oversized management response");
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                HttpStatus status = switch (response.statusCode()) { case 400, 422 -> HttpStatus.BAD_REQUEST;
                    case 404 -> HttpStatus.NOT_FOUND; case 409 -> HttpStatus.CONFLICT; default -> HttpStatus.SERVICE_UNAVAILABLE; };
                if (status == HttpStatus.BAD_REQUEST) throw invalid(provider);
                String message = status == HttpStatus.CONFLICT
                    ? (provider == Provider.GEMINI
                        ? "Cấu hình đã đổi, mã nguồn/project/model bị trùng hoặc nguồn chưa tắt. Tải lại để kiểm tra."
                        : "Cấu hình đã đổi hoặc không thể thực hiện thao tác với nguồn này. Tải lại để kiểm tra.")
                    : "Dịch vụ quản lý " + provider.name + " chưa sẵn sàng. Kiểm tra cấu hình và kết nối.";
                throw new ResponseStatusException(status, message);
            }
            JsonNode result = json.readTree(response.body());
            return provider == Provider.CARTESIA ? cartesiaPublicResponse(result, method.equals("GET")) : result;
        } catch (ResponseStatusException known) { throw known;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Thao tác quản lý " + provider.name + " bị gián đoạn.");
        } catch (Exception unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "Chưa xác nhận được kết quả. Tải lại danh sách trước khi lưu lại.");
        } finally { pending.cancel(true); }
    }

    private JsonNode cartesiaPublicResponse(JsonNode result, boolean listing) {
        var response = json.createObjectNode();
        response.set("revision", result.required("revision"));
        if (!listing) {
            response.set("id", result.required("id"));
            response.set("applied", result.required("applied"));
            return response;
        }
        JsonNode keys = result.required("keys");
        if (!keys.isArray()) throw new IllegalStateException("Invalid management response");
        var publicKeys = response.putArray("keys");
        for (var key : keys) {
            var publicKey = publicKeys.addObject();
            for (String field : CARTESIA_SOURCE_FIELDS) publicKey.set(field, key.path(field));
            publicKey.put("key_mask", "••••••••");
        }
        return response;
    }

    private static boolean validSourceId(String id) {
        return SOURCE_ID.matcher(id).matches();
    }

    private static ResponseStatusException invalid(Provider provider) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Thông tin nguồn " + provider.name + " không hợp lệ.");
    }
}
