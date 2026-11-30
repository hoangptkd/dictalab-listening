package com.dictalab.teacher;

import com.dictalab.security.DictaLabPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/teacher")
public class TeacherController {
    private static final MediaType WAV = MediaType.parseMediaType("audio/wav");
    private static final int HEADER = 44, SAMPLE_RATE = 16_000, MAX = HEADER + 2 * SAMPLE_RATE * 60;
    private final ObjectProvider<TeacherSessions> service;

    public TeacherController(ObjectProvider<TeacherSessions> service) { this.service = service; }

    record Start(UUID requestId, String mode, String topic, String transport) {}
    record Played(Boolean replayAvailable) {}
    record Resolve(UUID requestId, String action, String choiceId, String answerVi) {}

    @GetMapping("/availability")
    ResponseEntity<Map<String, Boolean>> availability() {
        var teacher = service.getIfAvailable();
        return json(Map.of("enabled", teacher != null, "liveEnabled", teacher != null && teacher.liveEnabled()));
    }

    @PostMapping("/sessions")
    ResponseEntity<TeacherSessions.State> start(@AuthenticationPrincipal DictaLabPrincipal user, @RequestBody Start input) {
        if (input.requestId() == null) throw TeacherSessions.invalid();
        return json(sessions().start(user.id(), input.requestId(), input.mode(), input.topic(), input.transport()));
    }

    @GetMapping("/sessions/{session}/state")
    ResponseEntity<TeacherSessions.State> state(@AuthenticationPrincipal DictaLabPrincipal user, @PathVariable UUID session) {
        return json(sessions().state(user.id(), session.toString()));
    }

    @PostMapping(path = "/sessions/{session}/turns", consumes = "audio/wav")
    ResponseEntity<TeacherSessions.State> turns(@AuthenticationPrincipal DictaLabPrincipal user, @PathVariable UUID session,
            @RequestHeader("X-Request-Id") UUID requestId, HttpServletRequest request) throws IOException {
        var sessions = sessions();
        byte[] wav = readWav(request);
        validateWav(wav);
        return json(sessions.turn(user.id(), session.toString(), requestId, wav));
    }

    @PostMapping(path = "/sessions/{session}/live", consumes = "audio/wav", produces = "application/x-ndjson")
    ResponseEntity<StreamingResponseBody> live(@AuthenticationPrincipal DictaLabPrincipal user, @PathVariable UUID session,
            @RequestHeader("X-Request-Id") UUID requestId, HttpServletRequest request) throws IOException {
        var sessions = sessions();
        byte[] wav = readWav(request);
        if (wav.length != 0) validateWav(wav);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Accel-Buffering", "no")
                .contentType(MediaType.parseMediaType("application/x-ndjson"))
                .body(sessions.live(user.id(), session.toString(), requestId, wav));
    }

    @PostMapping(value = "/sessions/{session}/turns/{turn}/speech", produces = "audio/wav")
    ResponseEntity<byte[]> speech(@AuthenticationPrincipal DictaLabPrincipal user, @PathVariable UUID session,
            @PathVariable UUID turn, @RequestParam(required = false) String voice) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(WAV)
                .body(sessions().speech(user.id(), session.toString(), turn.toString(), voice));
    }

    @PostMapping("/sessions/{session}/turns/{turn}/played")
    ResponseEntity<TeacherSessions.State> played(@AuthenticationPrincipal DictaLabPrincipal user, @PathVariable UUID session,
            @PathVariable UUID turn, @RequestBody Played input) {
        if (input.replayAvailable() == null) throw TeacherSessions.invalid();
        return json(sessions().played(user.id(), session.toString(), turn.toString(), input.replayAvailable()));
    }

    @PostMapping("/sessions/{session}/turns/{turn}/abandon")
    ResponseEntity<TeacherSessions.State> abandon(@AuthenticationPrincipal DictaLabPrincipal user, @PathVariable UUID session,
            @PathVariable UUID turn) {
        return json(sessions().abandon(user.id(), session.toString(), turn.toString()));
    }

    @PostMapping("/sessions/{session}/checks/{check}/resolve")
    ResponseEntity<TeacherSessions.State> resolve(@AuthenticationPrincipal DictaLabPrincipal user, @PathVariable UUID session,
            @PathVariable UUID check, @RequestBody Resolve input) {
        if (input.requestId() == null) throw TeacherSessions.invalid();
        return json(sessions().resolve(user.id(), session.toString(), check.toString(), input.requestId(),
                input.action(), input.choiceId(), input.answerVi()));
    }

    @PostMapping("/sessions/{session}/heartbeat")
    ResponseEntity<Void> heartbeat(@AuthenticationPrincipal DictaLabPrincipal user, @PathVariable UUID session) {
        sessions().heartbeat(user.id(), session.toString());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping("/sessions/{session}/end")
    ResponseEntity<TeacherSessions.State> end(@AuthenticationPrincipal DictaLabPrincipal user, @PathVariable UUID session) {
        return json(sessions().end(user.id(), session.toString()));
    }

    @PostMapping("/sessions/{session}/skip-onboarding")
    ResponseEntity<TeacherSessions.State> skipOnboarding(@AuthenticationPrincipal DictaLabPrincipal user, @PathVariable UUID session) {
        return json(sessions().skipOnboarding(user.id(), session.toString()));
    }

    private TeacherSessions sessions() {
        var sessions = service.getIfAvailable();
        if (sessions == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return sessions;
    }

    private static <T> ResponseEntity<T> json(T value) { return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value); }

    private static byte[] readWav(HttpServletRequest request) throws IOException {
        if (request.getContentLengthLong() > MAX) throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE);
        byte[] wav = request.getInputStream().readNBytes(MAX + 1);
        if (wav.length > MAX) throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE);
        return wav;
    }

    static void validateWav(byte[] wav) {
        if (wav.length <= HEADER || wav.length > MAX || (wav.length & 1) != 0) throw TeacherSessions.invalid();
        var b = ByteBuffer.wrap(wav);
        if (b.getInt(0) != 0x52494646 || b.getInt(8) != 0x57415645
                || b.getInt(12) != 0x666d7420 || b.getInt(36) != 0x64617461) throw TeacherSessions.invalid();
        b.order(ByteOrder.LITTLE_ENDIAN);
        if (b.getInt(4) != wav.length - 8 || b.getInt(16) != 16 || b.getShort(20) != 1
                || b.getShort(22) != 1 || b.getInt(24) != SAMPLE_RATE || b.getInt(28) != SAMPLE_RATE * 2
                || b.getShort(32) != 2 || b.getShort(34) != 16 || b.getInt(40) != wav.length - HEADER) throw TeacherSessions.invalid();
    }
}
