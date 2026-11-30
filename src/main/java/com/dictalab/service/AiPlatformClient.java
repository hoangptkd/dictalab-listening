package com.dictalab.service;

import com.dictalab.config.AiPlatformProperties;
import com.dictalab.config.TtsProperties;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Internal job transport. Only existing background workers wait for results; Java owns all domain writes. */
@Service
public class AiPlatformClient {
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    @org.springframework.beans.factory.annotation.Value("${dictalab.ai.platform.text-model:gemini-3.5-flash-lite}")
    private String teacherTextModel;
    private final ObjectMapper json;
    private final AiPlatformProperties config;
    private final TtsProperties ttsConfig;
    private final io.micrometer.core.instrument.MeterRegistry metrics;
    private final java.util.concurrent.ThreadPoolExecutor shadows = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0,
            TimeUnit.SECONDS, new java.util.concurrent.SynchronousQueue<>(), task -> {
                var thread = new Thread(task, "ai-capability-shadow"); thread.setDaemon(true); return thread;
            }, new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    public AiPlatformClient(ObjectMapper json, AiPlatformProperties config,
                            io.micrometer.core.instrument.MeterRegistry metrics) {
        this(json, config, metrics, new TtsProperties(true, "cartesia", null, null));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AiPlatformClient(ObjectMapper json, AiPlatformProperties config,
                            io.micrometer.core.instrument.MeterRegistry metrics, TtsProperties ttsConfig) {
        this.json = json; this.config = config; this.metrics = metrics; this.ttsConfig = ttsConfig;
    }

    public boolean enabled(String kind, long user) {
        return (!kind.equals("tts") || ttsConfig.enabled()) && (config.mode(kind).equals("python")
                || config.mode(kind).equals("canary") && config.canaryUsers().contains(user));
    }
    public boolean shadow(String kind) { return config.mode(kind).equals("shadow"); }
    public boolean local() { return config.textProvider().equals("ollama"); }
    public String scenarioProvider() { return config.textProvider(); }
    public String ttsProvider() { return ttsConfig.provider(); }

    public boolean textConfigured() { return config.serviceToken().matches("[!-~]{32,256}"); }

    /** Local Studio only. Durable admission belongs to Python; failed POSTs are never retried. */
    public JsonNode scenarioEvaluation(String id, JsonNode payload) {
        if (!textConfigured()) throw new IllegalStateException("Scenario transport is not configured");
        if (id != null) UUID.fromString(id);
        var builder = HttpRequest.newBuilder(URI.create(config.baseUrl() + "/v1/evaluation/scenario" + (id == null ? "" : "/" + id)))
                .timeout(Duration.ofSeconds(10)).header("X-Service-Token", config.serviceToken());
        if (payload == null) builder.GET();
        else {
            String body = json.writeValueAsString(payload);
            if (body.getBytes(StandardCharsets.UTF_8).length > 64000) throw new IllegalArgumentException("Evaluation input exceeds limit");
            builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        try {
            var response = http.send(builder.build(), ignored -> BoundedProviderBody.bytes(8_000_000));
            if (response.statusCode() != 200 && response.statusCode() != 202)
                throw new IllegalStateException("Scenario evaluation unavailable (HTTP " + response.statusCode() + ")");
            return json.readTree(response.body());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); throw new IllegalStateException("Evaluation interrupted; outcome unknown");
        } catch (java.io.IOException unavailable) {
            throw new IllegalStateException("Evaluation outcome unknown; automatic replay disabled");
        }
    }

    public String teacherTranscribe(byte[] wav) {
        byte[] result = audioRequest("/v1/teacher/speech-to-text", "audio/wav", wav,
                "application/json", 16_000);
        JsonNode text = json.readTree(result).path("text");
        if (!text.isTextual() || text.asText().length() > 2000)
            throw new IllegalStateException("Invalid teacher transcription");
        return text.asText().strip();
    }

    public InputStream openTeacherLive(Map<String, Object> input) throws IOException, InterruptedException {
        if (!textConfigured() || !"gemini".equals(config.textProvider())) throw new IOException("Gemini Live unavailable");
        var request = HttpRequest.newBuilder(URI.create(config.baseUrl() + "/v1/teacher/live"))
                .header("X-Service-Token", config.serviceToken()).header("Content-Type", "application/json")
                .header("Accept", "application/x-ndjson").timeout(Duration.ofSeconds(8))
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(input))).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200 || !response.headers().firstValue("Content-Type")
                .orElse("").split(";", 2)[0].equalsIgnoreCase("application/x-ndjson")) {
            response.body().close();
            throw new IOException("Gemini Live unavailable");
        }
        return response.body();
    }

    public byte[] teacherSpeech(String text, String language, String voice) {
        var payload = json.createObjectNode().put("text", text).put("language", language);
        if (voice != null) payload.put("voice", voice);
        return audioRequest("/v1/teacher/text-to-speech", "application/json",
                json.writeValueAsBytes(payload), "audio/wav", 3_000_000);
    }

    public byte[] cartesiaSpeech(String text) {
        byte[] wav = audioRequest("/v1/tts/cartesia/wav", "application/json",
                json.writeValueAsBytes(Map.of("text", text)), "audio/wav", 3_000_000);
        return WavAudio.finalizeAndValidate(wav);
    }

    private byte[] audioRequest(String path, String type, byte[] bytes, String output, int limit) {
        if (!textConfigured()) throw new IllegalStateException("Audio transport is not configured");
        var timeout = Duration.ofSeconds(32);
        var request = HttpRequest.newBuilder(URI.create(config.baseUrl() + path))
                .header("X-Service-Token", config.serviceToken()).header("Content-Type", type)
                .timeout(timeout).POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        var pending = http.sendAsync(request, response -> BoundedProviderBody.bytes(limit));
        try {
            var response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            String media = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].trim();
            if (response.statusCode() != 200 || !output.equalsIgnoreCase(media))
                throw new IllegalStateException("Teacher audio transport failed");
            return response.body();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Teacher audio request interrupted");
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            throw new IllegalStateException("Teacher audio outcome unknown");
        } finally { pending.cancel(true); }
    }

    /** Synchronous execution only. Core keeps domain validation and caller budget reservations. */
    public JsonNode completeText(String instruction, String input, String model, Duration timeout) {
        return completeText(instruction, input, model, timeout, false);
    }

    public JsonNode completeTeacherText(String instruction, String input) {
        return completeText(instruction, input, teacherTextModel, Duration.ofSeconds(35), true);
    }

    private JsonNode completeText(String instruction, String input, String model, Duration timeout, boolean metadataOnly) {
        if (!textConfigured()) throw new IllegalStateException("AI text transport requires a strong service token");
        if (instruction == null || instruction.isBlank() || instruction.length() > 48000
                || input == null || input.isBlank() || input.length() > 120000
                || model == null || !model.matches("[a-zA-Z0-9_.:/-]{1,128}")
                || timeout == null || timeout.toMillis() < 1 || timeout.compareTo(Duration.ofSeconds(60)) > 0)
            throw new IllegalArgumentException("Invalid AI text request");
        String requestId = UUID.randomUUID().toString();
        String body = json.writeValueAsString(Map.of("requestId", requestId, "provider", config.textProvider(),
                "model", model, "instruction", instruction, "input", input,
                "deadline", Instant.now().plus(timeout).toString()));
        if (body.getBytes(StandardCharsets.UTF_8).length > 256000)
            throw new IllegalArgumentException("AI text input exceeds limit");
        var builder = HttpRequest.newBuilder(URI.create(config.baseUrl() + "/v1/text/completions"))
                .timeout(timeout).header("X-Service-Token", config.serviceToken())
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (metadataOnly) builder.header("X-AI-Privacy", "metadata-only");
        if (AiCallObservation.active()) builder.header("X-AI-Observe", "usage");
        var request = builder.build();
        AiCallObservation.remoteStarted();
        var pending = http.sendAsync(request, ignored -> BoundedProviderBody.bytes(100000));
        try {
            var response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (response.statusCode() == 429) {
                int delay = ProviderGuard.retryAfterSeconds(response.headers().firstValue("Retry-After").orElse("60"), Instant.now());
                throw new ProviderGuard.Unavailable("Gemini đã hết nguồn khả dụng tạm thời.", Math.max(1, delay));
            }
            if (response.statusCode() != 200) throw new IllegalStateException("AI text transport rejected request");
            JsonNode result = json.reader().with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(response.body());
            String expectedModel = local() ? model : model.replaceFirst("^models/", "");
            boolean modelVerified = expectedModel.equals(result.path("model").asText());
            if (result.has("fallbacks")) {
                var fallbacks = result.path("fallbacks");
                modelVerified = config.textProvider().equals("gemini")
                        && expectedModel.equals(result.path("requestedModel").asText())
                        && fallbacks.isArray() && !fallbacks.isEmpty() && fallbacks.size() <= 3;
                String previous = expectedModel;
                var seen = new HashSet<String>(); seen.add(previous);
                for (var fallback : fallbacks) {
                    String next = fallback.path("toModel").asText();
                    modelVerified &= previous.equals(fallback.path("fromModel").asText())
                            && next.matches("[a-zA-Z0-9_.:/-]{1,128}") && seen.add(next)
                            && Set.of(500, 503).contains(fallback.path("httpStatus").asInt());
                    previous = next;
                }
                modelVerified &= previous.equals(result.path("model").asText());
            }
            if (!"1".equals(result.path("schemaVersion").asText()) || !requestId.equals(result.path("requestId").asText())
                    || !config.textProvider().equals(result.path("provider").asText())
                    || !modelVerified || !result.path("task").isObject()
                    || result.path("task").toString().length() > 12000)
                throw new IllegalStateException("Invalid AI text result or provenance");
            AiCallObservation.remote(result);
            return result.path("task");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("AI text request interrupted");
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException unavailable) {
            throw new IllegalStateException("AI text outcome failed or unknown; automatic replay disabled");
        } finally { pending.cancel(true); }
    }

    public JsonNode submitDemo(long user, String id, Instant deadline, JsonNode payload) {
        String scope = AiBackgroundJobs.hash("ai-scope/" + config.serviceToken() + "/" + user);
        String body = json.writeValueAsString(Map.of("schemaVersion", "1", "jobId", id, "requestId", id,
                "userScope", scope, "idempotencyKey", "model-demo/" + id, "deadline", deadline.toString(),
                "payload", redact(payload)));
        if (body.getBytes(StandardCharsets.UTF_8).length > 64000) throw new IllegalArgumentException("AI job input exceeds limit");
        return exchange("/v1/conversation/jobs", body, scope, id, "model-demo/" + id,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10));
    }

    public JsonNode demoStatus(long user, String id) {
        String scope = AiBackgroundJobs.hash("ai-scope/" + config.serviceToken() + "/" + user);
        return exchange("/v1/jobs/" + UUID.fromString(id), null, scope, id, "model-demo/" + id,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10));
    }

    public JsonNode submitScenario(long user, String id, Instant deadline, JsonNode payload) {
        if (!textConfigured()) throw new IllegalStateException("Scenario transport is not configured");
        String scope = AiBackgroundJobs.hash("ai-scope/" + config.serviceToken() + "/" + user);
        String idem = "scenario/" + id;
        String body = json.writeValueAsString(Map.of("schemaVersion", "1", "jobId", id, "requestId", id,
                "userScope", scope, "idempotencyKey", idem, "deadline", deadline.toString(), "payload", payload));
        if (body.getBytes(StandardCharsets.UTF_8).length > 64000) throw new IllegalArgumentException("Scenario job exceeds limit");
        return exchange("scenario".equals(payload.path("kind").asText()) ? "/v1/scenario/jobs" : "/v1/tts/jobs",
                body, scope, id, idem, System.nanoTime() + TimeUnit.SECONDS.toNanos(10));
    }

    public JsonNode scenarioStatus(long user, String id) {
        String scope = AiBackgroundJobs.hash("ai-scope/" + config.serviceToken() + "/" + user);
        return exchange("/v1/jobs/" + UUID.fromString(id), null, scope, id, "scenario/" + id,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10));
    }

    public void compare(String kind, long user, String key, Object payload, Runnable reserve) {
        if (!shadow(kind) || !config.canaryUsers().contains(user)) return;
        try {
            shadows.execute(() -> {
                try {
                    reserve.run(); complete(kind, user, "shadow/" + key, payload);
                    metrics.counter("dictalab.ai.platform.shadow", "kind", kind, "outcome", "valid").increment();
                } catch (RuntimeException unavailable) {
                    metrics.counter("dictalab.ai.platform.shadow", "kind", kind, "outcome", "failed").increment();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            metrics.counter("dictalab.ai.platform.shadow", "kind", kind, "outcome", "skipped").increment();
        }
    }

    @jakarta.annotation.PreDestroy void stopShadows() { shadows.shutdownNow(); }

    public JsonNode complete(String kind, long user, String key, Object payload) {
        String endpoint = switch (kind) { case "tts" -> "/v1/tts/jobs"; case "coach" -> "/v1/coach/reports";
            case "review" -> "/v1/review/tasks"; default -> throw new IllegalArgumentException("Unsupported AI capability"); };
        String scope = AiBackgroundJobs.hash("ai-scope/" + config.serviceToken() + "/" + user);
        String requestId = UUID.randomUUID().toString();
        String idem = AiBackgroundJobs.hash(kind + "/" + key);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(config.timeoutSeconds());
        String body = json.writeValueAsString(Map.of("schemaVersion", "1", "jobId", requestId, "requestId", requestId,
                "userScope", scope, "idempotencyKey", idem, "deadline", Instant.now().plusSeconds(config.timeoutSeconds()).toString(),
                "payload", redact(json.valueToTree(payload))));
        if (body.getBytes(StandardCharsets.UTF_8).length > 64000) throw new IllegalArgumentException("AI job input exceeds limit");
        var started = io.micrometer.core.instrument.Timer.start(metrics);
        String outcome = "failed";
        try {
            JsonNode state = exchange(endpoint, body, scope, requestId, idem, deadline);
            String jobId = state.path("jobId").asText();
            if (!UUID.fromString(jobId).toString().equals(jobId)) throw new IllegalStateException("Invalid job ID");
            while (Set.of("PENDING", "RUNNING").contains(state.path("status").asText())) {
                if (deadline - System.nanoTime() <= 0) throw new IllegalStateException("AI job deadline exhausted");
                Thread.sleep(250);
                state = exchange("/v1/jobs/" + jobId, null, scope, requestId, idem, deadline);
                if (!jobId.equals(state.path("jobId").asText())) throw new IllegalStateException("AI job ID mismatch");
            }
            if (!"1".equals(state.path("schemaVersion").asText()) || !"DONE".equals(state.path("status").asText()))
                throw new IllegalStateException("AI job did not complete");
            JsonNode result = state.path("result");
            if (!"1".equals(result.path("schemaVersion").asText()) || !result.path("task").isObject()
                    || !result.path("promptHash").asText().matches("[a-f0-9]{64}"))
                throw new IllegalStateException("Invalid AI job result");
            if (!kind.equals("tts") && !config.textProvider().equals(result.path("provider").asText()))
                throw new IllegalStateException("AI provider differs from Java quota configuration");
            if (kind.equals("tts") && !ttsProvider().equals(result.path("provider").asText()))
                throw new IllegalStateException("Invalid TTS provider");
            for (String field : List.of("model", "promptVersion", "generationId"))
                if (!result.path(field).isTextual() || result.path(field).asText().isBlank() || result.path(field).asText().length() > 128)
                    throw new IllegalStateException("Missing AI metadata");
            outcome = "success";
            return result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("AI job interrupted");
        } finally {
            started.stop(metrics.timer("dictalab.ai.platform.duration", "kind", kind, "outcome", outcome));
        }
    }

    private JsonNode exchange(String path, String body, String scope, String requestId, String idem, long deadline) {
        long millis = Math.min(10000, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
        if (millis < 1) throw new IllegalStateException("AI job deadline exhausted");
        var builder = HttpRequest.newBuilder(URI.create(config.baseUrl() + path)).timeout(Duration.ofMillis(millis))
                .header("X-Service-Token", config.serviceToken()).header("X-User-Scope", scope)
                .header("X-AI-Provider", config.textProvider())
                .header("X-Request-Id", requestId).header("Idempotency-Key", idem);
        if (body == null) builder.GET();
        else builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        var pending = http.sendAsync(builder.build(), ignored -> BoundedProviderBody.bytes(4_100_000));
        try {
            var response = pending.get(millis, TimeUnit.MILLISECONDS);
            if (response.statusCode() != (body == null ? 200 : 202)) throw new IllegalStateException("AI job transport rejected request");
            return json.readTree(response.body());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("AI job interrupted");
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException unavailable) {
            throw new IllegalStateException("AI job transport or deadline failure");
        } finally { pending.cancel(true); }
    }

    public byte[] audio(JsonNode result) {
        JsonNode task = result.path("task");
        if (!"audio/wav".equals(task.path("contentType").asText())) throw new IllegalStateException("Invalid audio content type");
        byte[] bytes = Base64.getDecoder().decode(task.path("audioBase64").asText());
        if (bytes.length != task.path("size").asInt())
            throw new IllegalStateException("Invalid audio bytes");
        return WavAudio.validate(bytes);
    }

    private JsonNode redact(JsonNode value) {
        if (value.isObject()) {
            var result = json.createObjectNode();
            value.properties().forEach(entry -> result.set(entry.getKey(), Set.of("id", "pattern", "kind", "level")
                    .contains(entry.getKey()) ? entry.getValue() : redact(entry.getValue())));
            return result;
        }
        if (value.isArray()) {
            var result = json.createArrayNode(); value.forEach(item -> result.add(redact(item))); return result;
        }
        if (value.isTextual()) return json.valueToTree(value.asText()
                .replaceAll("(?i)Bearer\\s+\\S+", "[REDACTED]")
                .replaceAll("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+", "[REDACTED]")
                .replaceAll("[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}", "[REDACTED]")
                .replaceAll("[A-Za-z0-9_+/\\-]{32,}={0,2}", "[REDACTED]"));
        return value;
    }
}
