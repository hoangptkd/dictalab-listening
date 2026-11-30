package com.dictalab.teacher;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.task.TaskExecutor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@Service
@ConditionalOnProperty(name = "dictalab.teacher.enabled", havingValue = "true")
class TeacherSessions {
    private static final String PREPARING = "PREPARING", READY = "SPEECH_READY", PLAYING = "PLAYING",
            LEARNER = "LEARNER", CHECK = "CHECK", GRADING = "GRADING", CLOSED = "CLOSED";
    private static final int LIVE_MAX_LINE = 32_768, LIVE_MAX_PCM = 960_000;
    @Value("${dictalab.teacher.live-enabled:false}")
    private boolean liveEnabled;
    private static final Set<String> SPEECH_VOICES = Set.of(
            "skylar", "daniel", "gemma", "archie", "jacqueline", "kyle", "victoria", "george");
    private static final Pattern LANGUAGE_HELP = Pattern.compile("(?U)\\b(?:là gì|nghĩa|dịch|phát âm|ngữ pháp|cách dùng"
            + "|nói.{1,80}tiếng anh|nói.{1,80}thế nào|dùng.{1,80}thế nào|what (?:does|do|did).{1,120}mean"
            + "|what(?: s| is) the (?:difference|meaning)|(?:how (?:do|can|should) (?:i|we|you)|how to) (?:say|use|pronounce)"
            + "|(?:could|can|would) you explain|translate|pronounce|define|grammar|vocabulary)\\b");
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final TeacherAi ai;
    private final TeacherProfile profile;
    private final ObjectMapper json;
    private final TaskExecutor tasks;
    private final AtomicBoolean recovering = new AtomicBoolean();

    TeacherSessions(JdbcTemplate db, PlatformTransactionManager manager, TeacherAi ai,
                    TeacherProfile profile, ObjectMapper json,
                    @Qualifier("applicationTaskExecutor") TaskExecutor tasks) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.ai = ai;
        this.profile = profile;
        this.json = json;
        this.tasks = tasks;
    }

    record State(String sessionId, String phase, String turnId, JsonNode card, Map<String, Object> check,
                 boolean suggestEnd, boolean onboarding, Map<String, Object> feedback, String notice, boolean goalUpdated) {
        State withNotice(String message) {
            return new State(sessionId, phase, turnId, card, check, suggestEnd, onboarding, feedback, message, goalUpdated);
        }
        State withGoalUpdate() {
            return new State(sessionId, phase, turnId, card, check, suggestEnd, onboarding, feedback, notice, true);
        }
    }

    boolean liveEnabled() { return liveEnabled; }

    State start(long user, UUID request, String mode, String topic, String transport) {
        if (!Set.of("TEACHER", "FREE").contains(mode == null ? "" : mode)) throw invalid();
        String engine = transport == null ? "CHAIN" : transport;
        boolean live = "LIVE".equals(engine);
        if (!"CHAIN".equals(engine) && (!live || !"FREE".equals(mode) || !liveEnabled)) throw invalid();
        String supplied = topic == null ? "" : topic.strip();
        if (supplied.length() > 200) throw invalid();
        String fingerprint = hash((mode + "\n" + supplied + (live ? "\nLIVE" : "")).getBytes(StandardCharsets.UTF_8));
        var started = transaction(() -> {
            lockOwner(user);
            var old = first("SELECT id,start_fingerprint FROM teacher_sessions WHERE user_id=? AND start_request=?",
                    user, request.toString());
            if (old != null) {
                if (!fingerprint.equals(old.get("start_fingerprint"))) throw conflict();
                return Map.entry(str(old, "id"), false);
            }
            String id = id();
            db.update("""
                    INSERT INTO teacher_sessions(id,user_id,start_request,start_fingerprint,mode,topic,phase,transport)
                    VALUES (?,?,?,?,?,?,?,?)
                    """, id, user, request.toString(), fingerprint, mode, supplied, PREPARING, engine);
            if (live) {
                String turn = insertTurn(id, lock(user, id), "TEACHER", "READY", null, null, null, null);
                db.update("UPDATE teacher_sessions SET current_turn=?,phase=? WHERE id=?", turn, READY, id);
            }
            return Map.entry(id, true);
        });
        return started.getValue() && !live ? reply(user, started.getKey(), null) : state(user, started.getKey());
    }

    State turn(long user, String sessionId, UUID request, byte[] wav) {
        String fingerprint = hash(wav);
        var claim = transaction(() -> {
            var session = lock(user, sessionId);
            if ("LIVE".equals(session.get("transport"))) throw conflict();
            var previous = first("SELECT input_fingerprint FROM teacher_turns WHERE session_id=? AND input_request=?",
                    sessionId, request.toString());
            if (previous != null) {
                if (!fingerprint.equals(previous.get("input_fingerprint"))) throw conflict();
                return null;
            }
            require(session, LEARNER);
            phase(sessionId, PREPARING);
            db.update("UPDATE teacher_sessions SET current_turn=NULL WHERE id=?", sessionId);
            String turn = insertTurn(sessionId, session, "LEARNER", "PENDING", null, null, request.toString(), fingerprint);
            return Map.entry(turn, ((Number) profile.context(user).get("goalVersion")).longValue());
        });
        if (claim == null) return state(user, sessionId);
        String input = claim.getKey();
        String text;
        try {
            text = ai.transcribe(user, wav);
        } catch (RuntimeException failure) {
            return failTurn(user, sessionId, input, "Dịch vụ nhận dạng giọng nói đang gián đoạn. Bạn có thể thử lại sau.");
        }
        if (text.isBlank()) return failTurn(user, sessionId, input, "Chưa nhận được lời nói rõ. Bạn có thể nói lại.");
        String acceptedText = text;
        boolean goalUpdated = transaction(() -> {
            var session = lock(user, sessionId);
            if (!PREPARING.equals(session.get("phase"))) return false;
            db.update("UPDATE teacher_turns SET turn_text=?,status='ACCEPTED' WHERE id=? AND status='PENDING'", acceptedText, input);
            boolean changed = TeacherProfile.requestedGoal(acceptedText, !str(session, "role_context").isBlank()) != null
                    && profile.updateVoiceGoal(user, claim.getValue(), request.toString(), sessionId, input);
            if ("TEACHER".equals(session.get("mode"))) profile.completeOnboarding(user);
            return changed;
        });
        State response = reply(user, sessionId, input);
        return goalUpdated ? response.withGoalUpdate() : response;
    }

    private record LiveTurn(String id, boolean opening, String topic, long goalVersion) {}

    StreamingResponseBody live(long user, String id, UUID request, byte[] wav) {
        boolean opening = wav.length == 0;
        LiveTurn claim = transaction(() -> {
            var session = lock(user, id);
            if (!liveEnabled || !"LIVE".equals(session.get("transport"))) throw conflict();
            require(session, opening ? READY : LEARNER);
            String turnId = str(session, "current_turn");
            long goalVersion = 0;
            if (!opening) {
                if (first("SELECT id FROM teacher_turns WHERE session_id=? AND input_request=?", id, request.toString()) != null)
                    throw conflict();
                turnId = insertTurn(id, session, "LEARNER", "PENDING", null, null, request.toString(), hash(wav));
                db.update("UPDATE teacher_sessions SET current_turn=NULL WHERE id=?", id);
                goalVersion = ((Number) profile.context(user).get("goalVersion")).longValue();
            }
            phase(id, PREPARING);
            return new LiveTurn(turnId, opening, str(session, "topic"), goalVersion);
        });
        return sink -> forwardLive(user, id, request, wav, claim, sink);
    }

    private void forwardLive(long user, String id, UUID request, byte[] wav, LiveTurn claim, OutputStream sink) throws IOException {
        try {
            var recent = promptTurns(id, 8).stream()
                    .map(t -> Map.of("role", str(t, "role"), "text", str(t, "text"))).toList();
            var payload = new LinkedHashMap<String, Object>();
            payload.put("topic", claim.topic());
            payload.put("recentTurns", recent);
            if (!claim.opening()) payload.put("audioBase64", Base64.getEncoder().encodeToString(wav));
            try (var input = new BufferedInputStream(ai.openLive(user, payload))) {
                int bytes = 0;
                byte[] line;
                while ((line = liveLine(input)) != null) {
                    if (line.length == 0) continue;
                    var msg = json.readTree(line);
                    if (msg.has("audio")) {
                        String audio = field(msg, "audio", LIVE_MAX_LINE);
                        int count = Base64.getDecoder().decode(audio).length;
                        if (count == 0 || (count & 1) != 0 || (bytes += count) > LIVE_MAX_PCM)
                            throw new IOException("Invalid Live audio");
                        liveEvent(sink, Map.of("audio", audio));
                    } else {
                        String speech = field(msg, "spokenText", 1_000);
                        String heard = field(msg, "learnerText", 2_000);
                        if (speech.isEmpty() || (!claim.opening() && heard.isEmpty()) || bytes < 4800)
                            throw new IOException("Incomplete Live turn");
                        var state = completeLive(user, id, claim, request, heard, speech);
                        liveEvent(sink, Map.of("state", state));
                        return;
                    }
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | IOException unavailable) {
            // No replay of an admitted turn. The client can query state after a disconnect.
        }
        failLive(user, id, claim);
        liveEvent(sink, Map.of("error", true));
    }

    private State completeLive(long user, String id, LiveTurn claim, UUID request, String heard, String speech) {
        boolean goalUpdated = transaction(() -> {
            var session = lock(user, id);
            require(session, PREPARING);
            String turnId = claim.id();
            boolean changed = false;
            if (claim.opening()) {
                requireTurn(session, turnId);
                if (db.update("UPDATE teacher_turns SET turn_text=?,status='PLAYING' WHERE id=? AND status='READY'",
                        speech, turnId) != 1) throw conflict();
            } else {
                if (db.update("UPDATE teacher_turns SET turn_text=?,status='ACCEPTED' WHERE id=? AND status='PENDING'",
                        heard, turnId) != 1) throw conflict();
                if (TeacherProfile.requestedGoal(heard, true) != null)
                    changed = profile.updateVoiceGoal(user, claim.goalVersion(), request.toString(), id, turnId);
                turnId = insertTurn(id, session, "TEACHER", "PLAYING", speech, null, null, null);
            }
            db.update("UPDATE teacher_sessions SET current_turn=?,phase=?,last_seen=CURRENT_TIMESTAMP WHERE id=?",
                    turnId, PLAYING, id);
            return changed;
        });
        State result = state(user, id);
        return goalUpdated ? result.withGoalUpdate() : result;
    }

    private void failLive(long user, String id, LiveTurn claim) {
        transaction(() -> {
            var session = lockIfPresent(user, id);
            if (session != null && PREPARING.equals(session.get("phase"))
                    && db.update("UPDATE teacher_turns SET status='ABANDONED' WHERE id=? AND status IN ('READY','PENDING')",
                    claim.id()) == 1) phase(id, LEARNER);
            return null;
        });
    }

    private byte[] liveLine(InputStream input) throws IOException {
        var line = new ByteArrayOutputStream();
        for (int value; (value = input.read()) != -1;) {
            if (value == '\n') return line.toByteArray();
            if (line.size() == LIVE_MAX_LINE) throw new IOException("Oversized Live frame");
            line.write(value);
        }
        if (line.size() != 0) throw new IOException("Incomplete Live frame");
        return null;
    }

    private void liveEvent(OutputStream sink, Map<String, ?> event) throws IOException {
        sink.write(json.writeValueAsBytes(event));
        sink.write('\n');
        sink.flush();
    }

    private State reply(long user, String id, String learnerId) {
        var session = own(user, id);
        if (!PREPARING.equals(session.get("phase"))) return state(user, id);
        boolean teacher = "TEACHER".equals(session.get("mode"));
        var recentTurns = promptTurns(id, 12);
        String learnerText = recentTurns.stream().filter(turn -> Objects.equals(learnerId, turn.get("id")))
                .map(turn -> str(turn, "text")).findFirst().orElse("");
        boolean languageHelp = LANGUAGE_HELP.matcher(TeacherListeningFacts.words(learnerText)).find();
        boolean checkAllowed = teacher && learnerId != null && !languageHelp && canOfferCheck(id);
        var learningProfile = profile.promptContext(user);
        Object lastTopic = learningProfile.remove("topic");
        if (lastTopic != null) learningProfile.put("lastPracticeTopic", lastTopic);
        String topic = str(session, "topic");
        if (teacher && learnerId == null && topic.isBlank()) {
            topic = str(learningProfile, "goal");
            if (topic.isBlank()) topic = Objects.toString(learningProfile.get("nextFocus"), "");
        }
        var context = Map.of("profile", learningProfile, "topic", topic,
                "starting", learnerId == null, "roleContext", session.get("role_context"), "recentTurns", recentTurns,
                "checkAllowed", checkAllowed, "languageHelpRequested", languageHelp);
        JsonNode result;
        String speech;
        String language;
        try {
            result = ai.reply(user, teacher, context);
            speech = field(result, "spokenText", 450);
            language = field(result, "language", 2);
            if (speech.isEmpty() || !Set.of("en", "vi").contains(language)) throw invalid();
        } catch (RuntimeException failure) {
            return failTurn(user, id, learnerId, "Chưa tạo được lời đáp. Bạn có thể nói tiếp hoặc kết thúc buổi.");
        }
        JsonNode card = languageHelp ? card(result.path("card"), learnerText, speech) : null;
        JsonNode check = checkAllowed && card == null && "en".equals(language) ? check(result.path("check"), speech) : null;
        transaction(() -> {
            var row = lock(user, id);
            if (!PREPARING.equals(row.get("phase"))) return null;
            var role = result.path("roleContext");
            if (learnerId != null && role.isTextual() && role.asText().length() <= 220)
                db.update("UPDATE teacher_sessions SET role_context=? WHERE id=?", role.asText().strip(), id);
            String turnId = insertTurn(id, row, "TEACHER", "READY", speech, language, null, null);
            boolean suggestion = teacher && result.path("suggestEnd").isBoolean() && result.path("suggestEnd").asBoolean();
            db.update("UPDATE teacher_turns SET card=?,suggest_end=? WHERE id=?",
                    card == null ? null : card.toString(), suggestion, turnId);
            if (check != null) db.update("""
                    INSERT INTO teacher_checks(id,session_id,source_turn,status,private_payload) VALUES (?,?,?,'PENDING',?)
                    """, id(), id, turnId, check.toString());
            db.update("UPDATE teacher_sessions SET current_turn=?,phase=?,last_seen=CURRENT_TIMESTAMP WHERE id=?", turnId, READY, id);
            return null;
        });
        return state(user, id);
    }

    byte[] speech(long user, String sessionId, String turnId, String voice) {
        var draft = transaction(() -> {
            var session = lock(user, sessionId);
            if ("LIVE".equals(session.get("transport"))) throw conflict();
            requireTurn(session, turnId);
            if (voice != null && !SPEECH_VOICES.contains(voice)) throw invalid();
            require(session, READY);
            var turn = first("SELECT turn_text,language FROM teacher_turns WHERE session_id=? AND id=?", sessionId, turnId);
            phase(sessionId, PLAYING);
            db.update("UPDATE teacher_turns SET status='SYNTHESIZING' WHERE id=?", turnId);
            return turn;
        });
        byte[] wav;
        try {
            wav = ai.speak(user, str(draft, "turn_text"), str(draft, "language"), voice);
        } catch (RuntimeException failure) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Chưa tạo được giọng nói.");
        }
        transaction(() -> {
            var current = lock(user, sessionId);
            requireTurn(current, turnId);
            require(current, PLAYING);
            if (db.update("UPDATE teacher_turns SET status='PLAYING' WHERE id=? AND status='SYNTHESIZING'", turnId) != 1)
                throw conflict();
            return null;
        });
        return wav;
    }

    State played(long user, String sessionId, String turnId, boolean replayAvailable) {
        transaction(() -> {
            var session = lock(user, sessionId);
            requireTurn(session, turnId);
            var turn = first("SELECT status FROM teacher_turns WHERE session_id=? AND id=?", sessionId, turnId);
            if ("PLAYED".equals(turn.get("status"))) return null;
            require(session, PLAYING);
            if (db.update("UPDATE teacher_turns SET status='PLAYED' WHERE id=? AND status='PLAYING'", turnId) != 1)
                throw conflict();
            int opened = replayAvailable ? db.update(
                    "UPDATE teacher_checks SET status='OPEN' WHERE source_turn=? AND status='PENDING'", turnId) : 0;
            if (!replayAvailable) db.update("DELETE FROM teacher_checks WHERE source_turn=? AND status='PENDING'", turnId);
            phase(sessionId, opened > 0 ? CHECK : LEARNER);
            return null;
        });
        return state(user, sessionId);
    }

    State abandon(long user, String sessionId, String turnId) {
        transaction(() -> {
            var session = lock(user, sessionId);
            requireTurn(session, turnId);
            if (LEARNER.equals(session.get("phase"))) return null;
            if (!Set.of(PLAYING, READY).contains(session.get("phase"))) throw conflict();
            db.update("UPDATE teacher_turns SET status='ABANDONED' WHERE id=?", turnId);
            db.update("DELETE FROM teacher_checks WHERE source_turn=? AND status='PENDING'", turnId);
            phase(sessionId, LEARNER);
            return null;
        });
        return state(user, sessionId);
    }

State resolve(long user, String sessionId, String checkId, UUID request, String action, String choiceId, String answerVi) {
        if (!Set.of("SKIP", "SUBMIT").contains(action == null ? "" : action)) throw invalid();
        boolean skip = "SKIP".equals(action);
        String answer = answerVi == null ? "" : answerVi.strip();
        String choice = choiceId == null ? "" : choiceId.strip();
        if (answer.length() > 500 || choice.length() > 8 || skip && (!answer.isEmpty() || !choice.isEmpty())) throw invalid();
        String fingerprint = hash((action + "\n" + choice + "\n" + answer).getBytes(StandardCharsets.UTF_8));
        JsonNode grading = transaction(() -> {
            var session = lock(user, sessionId);
            var row = first("SELECT * FROM teacher_checks WHERE session_id=? AND id=?", sessionId, checkId);
            if (row == null) throw missing();
            var duplicate = first("SELECT id FROM teacher_checks WHERE session_id=? AND resolve_request=?", sessionId, request.toString());
            if (duplicate != null && !checkId.equals(duplicate.get("id"))) throw conflict();
            if (request.toString().equals(row.get("resolve_request"))) {
                if (!fingerprint.equals(row.get("resolve_fingerprint"))) throw conflict();
                return null;
            }
            if (!CHECK.equals(session.get("phase")) || !"OPEN".equals(row.get("status"))
                    || !Objects.equals(session.get("current_turn"), row.get("source_turn"))) throw conflict();
            var check = node(row.get("private_payload"));
            boolean mcq = "MCQ".equals(check.path("kind").asText());
            boolean validChoice = false;
            for (var option : check.path("options")) validChoice |= choice.equals(option.path("id").asText());
            if (!skip && (mcq ? !answer.isEmpty() || !validChoice : answer.isEmpty() || !choice.isEmpty())) throw invalid();
            String outcome = skip ? "SKIPPED" : !mcq ? GRADING
                    : choice.equals(check.path("correctId").asText()) ? "CORRECT" : "INCORRECT";
            String feedback = GRADING.equals(outcome) || skip ? null
                    : feedback(outcome, check.path("answerVi").asText(), check.path("explanationVi").asText());
            String saved = skip ? null : mcq ? choice : answer;
            db.update("UPDATE teacher_checks SET status=?,resolve_request=?,resolve_fingerprint=?,answer=?,feedback=? WHERE id=?",
                    outcome, request.toString(), fingerprint, saved, feedback, checkId);
            phase(sessionId, GRADING.equals(outcome) ? GRADING : LEARNER);
            return GRADING.equals(outcome) ? check : null;
        });
        if (grading == null) return state(user, sessionId);
        String outcome = "UNGRADED";
        String expectedAnswer = grading.path("answerVi").asText();
        String explanation = "Chưa chấm được câu trả lời này.";
        try {
            JsonNode grade = ai.grade(user, grading, answer);
            JsonNode facts = grading.path("facts");
            String candidate = facts.isArray() ? gradeFacts(facts, grade.path("matches")) : field(grade, "outcome", 10);
            String reference = facts.isArray() ? expectedAnswer : field(grade, "answerVi", 240);
            String details = field(grade, "explanationVi", 240);
            if (Set.of("CORRECT", "PARTIAL", "INCORRECT").contains(candidate) && !reference.isEmpty() && !details.isEmpty()) {
                outcome = candidate;
                expectedAnswer = reference;
                explanation = details;
            }
        } catch (RuntimeException unavailable) {
            // Unknown provider outcomes stay ungraded.
        }
        String finalOutcome = outcome;
        String detail = feedback(outcome, expectedAnswer, explanation);
        transaction(() -> {
            var row = lock(user, sessionId);
            if (GRADING.equals(row.get("phase")) && db.update("""
                    UPDATE teacher_checks SET status=?,feedback=? WHERE id=? AND status='GRADING' AND resolve_request=?
                    """, finalOutcome, detail, checkId, request.toString()) == 1) phase(sessionId, LEARNER);
            return null;
        });
        return state(user, sessionId);
    }

    State state(long user, String id) {
        return transaction(() -> {
            var session = lock(user, id);
            String phase = str(session, "phase");
            String turn = (String) session.get("current_turn");
            var draft = turn == null || CLOSED.equals(phase) ? null
                    : first("SELECT card,suggest_end FROM teacher_turns WHERE id=? AND session_id=?", turn, id);
            Map<String, Object> check = null;
            Map<String, Object> feedback = null;
            if (CHECK.equals(phase)) {
                var pending = first("SELECT id,private_payload FROM teacher_checks WHERE source_turn=? AND status='OPEN'", turn);
                if (pending != null) {
                    JsonNode contents = node(pending.get("private_payload"));
                    check = Map.of("id", pending.get("id"), "kind", contents.path("kind").asText(),
                            "question", contents.path("question").asText(), "options", contents.path("options"));
                }
            } else if (LEARNER.equals(phase) && turn != null) {
                var resolved = first("SELECT feedback FROM teacher_checks WHERE source_turn=? AND feedback IS NOT NULL", turn);
                if (resolved != null) {
                    var result = node(resolved.get("feedback"));
                    feedback = Map.of("outcome", result.path("outcome").asText(), "answerVi", result.path("answerVi").asText(),
                            "explanationVi", result.path("explanationVi").asText());
                }
            }
            JsonNode card = draft == null || !(READY.equals(phase) || PLAYING.equals(phase)) || draft.get("card") == null
                    ? null : node(draft.get("card"));
            return new State(id, phase, CLOSED.equals(phase) ? null : turn, card, check,
                    draft != null && LEARNER.equals(phase) && Boolean.TRUE.equals(draft.get("suggest_end")),
                    "TEACHER".equals(session.get("mode")) && !CLOSED.equals(phase) && profile.isOnboarding(user), feedback, null, false);
        });
    }

    void heartbeat(long user, String id) {
        db.update("UPDATE teacher_sessions SET last_seen=CURRENT_TIMESTAMP WHERE id=? AND user_id=? AND phase<>'CLOSED'", id, user);
    }

    State skipOnboarding(long user, String id) {
        transaction(() -> {
            var session = lock(user, id);
            if (!"TEACHER".equals(session.get("mode")) || CLOSED.equals(session.get("phase"))) throw conflict();
            profile.completeOnboarding(user);
            return null;
        });
        return state(user, id);
    }

    State end(long user, String id) {
        transaction(() -> {
            lock(user, id);
            close(id, "LEARNER_END");
            return null;
        });
        scheduleRecovery();
        return state(user, id);
    }

    private void close(String id, String reason) {
        if (db.update("""
                UPDATE teacher_sessions SET phase='CLOSED',role_context='',ended_at=CURRENT_TIMESTAMP,close_reason=?
                WHERE id=? AND phase<>'CLOSED'
                """, reason, id) != 1) return;
        db.update("UPDATE teacher_turns SET status='ABANDONED' WHERE session_id=? AND status IN ('PENDING','READY','SYNTHESIZING','PLAYING')", id);
        db.update("UPDATE teacher_checks SET status='UNGRADED' WHERE session_id=? AND status='GRADING'", id);
        db.update("DELETE FROM teacher_checks WHERE session_id=? AND status IN ('PENDING','OPEN')", id);
    }

    @Scheduled(fixedDelay = 10_000)
    void scheduleRecovery() {
        if (!recovering.compareAndSet(false, true)) return;
        try {
            tasks.execute(() -> {
                try { recover(); }
                finally { recovering.set(false); }
            });
        } catch (org.springframework.core.task.TaskRejectedException unavailable) {
            recovering.set(false);
        }
    }

    void recover() {
        Timestamp cutoff = Timestamp.from(Instant.now().minusSeconds(120));
        for (var item : db.queryForList("""
                SELECT id,user_id FROM teacher_sessions WHERE phase<>'CLOSED' AND last_seen<? ORDER BY last_seen LIMIT 30
                """, cutoff)) {
            String id = str(item, "id");
            long owner = ((Number) item.get("user_id")).longValue();
            transaction(() -> {
                if (lockIfPresent(owner, id) != null && first("SELECT id FROM teacher_sessions WHERE id=? AND last_seen<?", id, cutoff) != null)
                    close(id, "DISCONNECTED");
                return null;
            });
        }
        for (var item : db.queryForList("""
                SELECT id,user_id FROM teacher_sessions WHERE phase='CLOSED' AND summary_status='RUNNING'
                AND summary_claimed_at<? ORDER BY ended_at LIMIT 30
                """, cutoff)) {
            String id = str(item, "id");
            long owner = ((Number) item.get("user_id")).longValue();
            transaction(() -> {
                if (lockIfPresent(owner, id) != null) db.update("""
                        UPDATE teacher_sessions SET summary_status='UNAVAILABLE',summary=? WHERE id=?
                        AND summary_status='RUNNING' AND summary_claimed_at<?
                        """, emptySummary(counts(id)), id, cutoff);
                return null;
            });
        }
        var summary = first("""
                SELECT id,user_id FROM teacher_sessions WHERE phase='CLOSED' AND summary_status='PENDING'
                ORDER BY ended_at,id LIMIT 1
                """);
        if (summary != null) summarize(((Number) summary.get("user_id")).longValue(), str(summary, "id"));
    }

    private void summarize(long user, String id) {
        var session = transaction(() -> {
            var current = lockIfPresent(user, id);
            if (current == null || db.update("""
                    UPDATE teacher_sessions SET summary_status='RUNNING',summary_claimed_at=CURRENT_TIMESTAMP WHERE id=?
                    AND phase='CLOSED' AND summary_status='PENDING'
                    """, id) != 1) return null;
            return current;
        });
        if (session == null) return;
        var listening = counts(id);
        String fallback = emptySummary(listening);
        JsonNode response = null;
        var turns = summaryTurns(id);
        var submitted = summaryChecks(id);
        if (turns.stream().anyMatch(t -> "LEARNER".equals(t.get("role")))) {
            try {
                response = ai.summarize(user, Map.of("mode", session.get("mode"), "topic", session.get("topic"),
                        "turns", turns, "submittedChecks", submitted));
            } catch (RuntimeException unavailable) {
                // Summary failure preserves the transcript and deterministic counts.
            }
        }
        JsonNode result = response;
        transaction(() -> {
            if (lockIfPresent(user, id) == null) return null;
            boolean usable = result != null && result.isObject()
                    && result.path("strengths").isArray() && result.path("improvements").isArray()
                    && result.path("knowledge").isArray();
            if (!usable) {
                db.update("UPDATE teacher_sessions SET summary_status='UNAVAILABLE',summary=? WHERE id=? AND summary_status='RUNNING'",
                        fallback, id);
                return null;
            }

            var strengths = summaryLines(result.path("strengths"), turns, submitted, "strength", 3);
            var improvements = summaryLines(result.path("improvements"), turns, submitted, "improvement", 2);
            var knowledge = summaryLines(result.path("knowledge"), turns, submitted, "knowledge", 3);
            var focus = summaryLine(result.path("nextFocus"), turns, submitted, "focus");
            var topic = summaryLine(result.path("topic"), turns, submitted, "topic");
            String content = json.writeValueAsString(Map.of(
                    "strengths", strengths, "improvements", improvements, "knowledge", knowledge,
                    "nextFocus", focus, "listening", listening, "evidenceVersion", 1));
            if (db.update("UPDATE teacher_sessions SET summary_status='READY',summary=? WHERE id=? AND summary_status='RUNNING'",
                    content, id) == 1) {
                // Durable feedback needs practice from more than a single exchange.
                long learnerTurns = turns.stream().filter(t -> "LEARNER".equals(t.get("role"))
                        && !str(t, "text").isBlank())
                        .map(t -> str(t, "text").strip().toLowerCase(Locale.ROOT)).distinct().limit(2).count();
                TeacherProfile.ReviewNotes notes = learnerTurns < 2 && submitted.isEmpty()
                        || strengths.isEmpty() && improvements.isEmpty() && knowledge.isEmpty() && focus.isEmpty()
                        ? null : new TeacherProfile.ReviewNotes(firstNote(strengths), firstNote(improvements),
                                firstNote(knowledge), focus.length() <= 300 && !focus.isEmpty() ? focus : null);
                if (!topic.isEmpty())
                    db.update("UPDATE teacher_sessions SET topic=? WHERE id=? AND topic=''", topic, id);
                profile.applySummary(user, id, result.path("observation"), notes);
            }
            return null;
        });
    }

    private List<Map<String, Object>> summaryTurns(String id) {
        String columns = "SELECT id,role,turn_text AS text,language,turn_seq,card FROM teacher_turns WHERE session_id=?"
                + " AND status IN ('ACCEPTED','PLAYED')";
        var turns = db.queryForList(columns + " ORDER BY turn_seq DESC LIMIT 24", id);
        if (turns.size() == 24) {
            int count = db.queryForObject("SELECT COUNT(*) FROM teacher_turns WHERE session_id=?"
                    + " AND status IN ('ACCEPTED','PLAYED')", Integer.class, id);
            if (count > 24) {
                var sampled = new TreeMap<Integer, Map<String, Object>>();
                for (var candidates : List.of(
                        turns.subList(0, 12),
                        db.queryForList(columns + " ORDER BY turn_seq LIMIT 4", id),
                        db.queryForList(columns + " ORDER BY turn_seq LIMIT 4 OFFSET ?", id, count / 2 - 2),
                        db.queryForList(columns + " AND status='PLAYED' AND card IS NOT NULL ORDER BY turn_seq LIMIT 2", id),
                        db.queryForList(columns + " AND status='PLAYED' AND card IS NOT NULL ORDER BY turn_seq DESC LIMIT 2", id))) {
                    for (var turn : candidates) sampled.put(((Number) turn.get("turn_seq")).intValue(), turn);
                }
                turns = new ArrayList<>(sampled.values());
            } else {
                Collections.reverse(turns);
            }
        } else {
            Collections.reverse(turns);
        }
        for (var turn : turns) {
            var card = turn.remove("card");
            if (card != null && "TEACHER".equals(turn.get("role")))
                turn.put("cardTerm", node(card).path("term").asText());
        }
        return turns;
    }

    private List<Map<String, Object>> summaryChecks(String id) {
        var checks = summaryChecks(id, "ASC");
        if (checks.size() <= 6) return checks;
        var balanced = new LinkedHashMap<String, Map<String, Object>>();
        for (var first : checks.subList(0, 6)) balanced.put(str(first, "checkId"), first);
        var latest = summaryChecks(id, "DESC");
        var tail = new ArrayList<>(latest.subList(0, 6));
        Collections.reverse(tail);
        for (var last : tail) balanced.put(str(last, "checkId"), last);
        return new ArrayList<>(balanced.values());
    }

    private List<Map<String, Object>> summaryChecks(String id, String order) {
        return db.query("""
                SELECT c.id,c.source_turn,c.status,c.private_payload,c.feedback FROM teacher_checks c
                JOIN teacher_turns source ON source.id=c.source_turn AND source.session_id=c.session_id
                WHERE c.session_id=? AND c.status IN ('CORRECT','PARTIAL','INCORRECT') AND c.answer IS NOT NULL
                  AND source.role='TEACHER' AND source.status='PLAYED' AND source.language='en'
                ORDER BY source.turn_seq %s LIMIT 12
                """.formatted(order), (rs, row) -> {
            var check = node(rs.getString("private_payload"));
            var feedback = rs.getString("feedback");
            return Map.of("checkId", rs.getString("id"), "sourceTurnId", rs.getString("source_turn"),
                    "outcome", rs.getString("status"), "question", check.path("question").asText(),
                    "sourceQuote", check.path("sourceQuote").asText(),
                    "explanationVi", feedback == null ? "" : node(feedback).path("explanationVi").asText());
        }, id);
    }

    private List<String> summaryLines(JsonNode entries, List<Map<String, Object>> turns,
                                      List<Map<String, Object>> checks, String kind, int limit) {
        var notes = new LinkedHashSet<String>();
        for (var entry : entries) {
            String text = summaryLine(entry, turns, checks, kind);
            if (!text.isEmpty()) notes.add(text);
            if (notes.size() == limit) break;
        }
        return new ArrayList<>(notes);
    }

    private String summaryLine(JsonNode entry, List<Map<String, Object>> turns, List<Map<String, Object>> checks, String kind) {
        String checkId = field(entry, "checkId", 36);
        if (!checkId.isEmpty()) {
            var check = checks.stream().filter(c -> checkId.equals(c.get("checkId"))).findFirst().orElse(null);
            if (check == null || str(check, "question").isBlank()) return "";
            if ("strength".equals(kind) && "CORRECT".equals(check.get("outcome")))
                return "Bạn trả lời đúng câu hỏi nghe hiểu: “" + str(check, "question") + "”.";
            if ("focus".equals(kind) && !"CORRECT".equals(check.get("outcome")))
                return "Lần tới, thử nghe kỹ chi tiết trong câu hỏi: “" + str(check, "question") + "”.";
            return "";
        }

        String id = field(entry, "turnId", 36);
        String quote = field(entry, "quote", 110);
        if (id.isEmpty() || quote.length() < 5 || quote.codePoints().anyMatch(Character::isISOControl)) return "";
        var turn = turns.stream().filter(t -> id.equals(t.get("id"))).findFirst().orElse(null);
        if (turn == null || !str(turn, "text").contains(quote)) return "";
        boolean learner = "LEARNER".equals(turn.get("role"));
        boolean learnerEnglish = learner && TeacherProfile.englishEvidence(quote);
        return switch (kind) {
            case "strength" -> learnerEnglish ? "Bạn đã dùng: “" + quote + "”." : "";
            case "improvement" -> {
                String alternative = field(entry, "alternative", 110);
                yield learnerEnglish && TeacherProfile.englishEvidence(alternative)
                        && !alternative.equalsIgnoreCase(quote)
                        ? "Bạn nói “" + quote + "”. Có thể thử “" + alternative + "”." : "";
            }
            case "knowledge" -> !learner ? "Cụm đã nghe: “" + quote + "”." : "";
            case "focus" -> !learner && "en".equals(turn.get("language"))
                    ? "Lần tới, thử dùng “" + quote + "” trong một câu mới."
                    : learnerEnglish ? "Lần tới, thử mở rộng “" + quote + "” bằng một chi tiết cụ thể." : "";
            case "topic" -> field(entry, "text", 200);
            default -> "";
        };
    }

    private static String firstNote(List<String> notes) {
        return notes.isEmpty() || notes.get(0).length() > 300 ? null : notes.get(0);
    }

    private Map<String, Integer> counts(String id) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String label : List.of("correct", "partial", "incorrect", "skipped", "ungraded")) counts.put(label, 0);
        for (var item : db.queryForList("SELECT status, COUNT(*) AS total FROM teacher_checks WHERE session_id=? GROUP BY status", id)) {
            String name = str(item, "status").toLowerCase(Locale.ROOT);
            if (counts.containsKey(name)) counts.put(name, ((Number) item.get("total")).intValue());
        }
        return counts;
    }

    private String emptySummary(Map<String, Integer> listening) {
        return json.writeValueAsString(Map.of("strengths", List.of(), "improvements", List.of(), "knowledge", List.of(),
                "nextFocus", "", "listening", listening));
    }

    private List<Map<String, Object>> promptTurns(String id, int limit) {
        var turns = new ArrayList<>(db.queryForList("""
                SELECT id,role,turn_text AS text,language,turn_seq FROM teacher_turns WHERE session_id=?
                AND status IN ('ACCEPTED','PLAYED') ORDER BY turn_seq DESC LIMIT ?
                """, id, limit));
        Collections.reverse(turns);
        return turns;
    }

    private boolean canOfferCheck(String sessionId) {
        Integer recent = db.queryForObject("""
                SELECT COUNT(*) FROM teacher_checks c JOIN teacher_turns t ON t.id=c.source_turn
                WHERE c.session_id=? AND t.turn_seq>=
                (SELECT COALESCE(MAX(turn_seq),0)-3 FROM teacher_turns WHERE session_id=?)
                """, Integer.class, sessionId, sessionId);
        return recent != null && recent == 0;
    }

    private JsonNode card(JsonNode value, String learner, String spoken) {
        String term = field(value, "term", 100);
        String meaning = field(value, "meaningVi", 240);
        String example = field(value, "example", 240);
        String learnerQuote = field(value, "learnerQuote", 400);
        String speechQuote = field(value, "speechQuote", 450);
        if (term.isEmpty() || meaning.isEmpty() || example.isEmpty() || learnerQuote.isEmpty() || speechQuote.isEmpty()
                || !learner.contains(learnerQuote) || !spoken.contains(speechQuote)
                || Arrays.stream(term.split("(?iu)\\s+(?:vs\\.?|versus|and|or|và)\\s+|\\s*/\\s*", -1))
                        .anyMatch(part -> TeacherListeningFacts.words(part).isEmpty()
                                || !TeacherListeningFacts.containsPhrase(speechQuote, part))) return null;
        return json.valueToTree(Map.of("term", term, "meaningVi", meaning, "example", example));
    }

    private JsonNode check(JsonNode value, String spoken) {
        String kind = field(value, "kind", 5);
        String source = field(value, "sourceQuote", 450);
        String question = field(value, "question", 220);
        String answer = field(value, "answerVi", 240);
        String explanation = field(value, "explanationVi", 240);
        if (!Set.of("MCQ", "SHORT").contains(kind) || source.length() < 8 || !spoken.contains(source)
                || question.isEmpty() || answer.isEmpty() || explanation.isEmpty()
                || TeacherListeningFacts.copiesSpeech(question, spoken)) return null;
        var proposedFacts = value.path("facts");
        if (!proposedFacts.isArray() || proposedFacts.isEmpty() || proposedFacts.size() > 2) return null;
        var facts = new ArrayList<Map<String, String>>();
        var distinctFacts = new HashSet<String>();
        var requests = new HashSet<String>();
        for (JsonNode fact : proposedFacts) {
            String factType = field(fact, "kind", 8);
            String requested = field(fact, "questionQuote", 220);
            String quote = field(fact, "sourceQuote", 120);
            String factAnswer = field(fact, "answerVi", 80);
            if (TeacherListeningFacts.words(requested).isEmpty() || !question.contains(requested)
                    || !requests.add(TeacherListeningFacts.words(requested))
                    || quote.isEmpty() || factAnswer.isEmpty() || !source.contains(quote)
                    || !TeacherListeningFacts.supports(factType, requested, spoken, quote, factAnswer)
                    || !TeacherListeningFacts.answerContainsFact(answer, factAnswer)
                    || TeacherListeningFacts.answerContainsFact(question, factAnswer)
                    || !distinctFacts.add(TeacherListeningFacts.optionKey(factAnswer))) return null;
            facts.add(Map.of("kind", factType, "questionQuote", requested, "sourceQuote", quote, "answerVi", factAnswer));
        }
        var options = new ArrayList<Map<String, String>>();
        String correct = field(value, "correctId", 1);
        if ("MCQ".equals(kind)) {
            var candidates = value.path("options");
            if (!candidates.isArray() || candidates.size() < 2 || candidates.size() > 4) return null;
            var distinct = new HashSet<String>();
            for (JsonNode candidate : candidates) {
                if (!candidate.isTextual()) return null;
                String text = candidate.asText().strip();
                if (text.isEmpty() || text.length() > 160 || !distinct.add(TeacherListeningFacts.optionKey(text))
                        || TeacherListeningFacts.copiesSpeech(text, spoken)) return null;
                String optionId = Integer.toString(options.size() + 1);
                boolean agrees = facts.stream().allMatch(fact -> TeacherListeningFacts.answerContainsFact(text, fact.get("answerVi")));
                if (agrees != correct.equals(optionId)) return null;
                options.add(Map.of("id", optionId, "text", text));
            }
            if (options.stream().noneMatch(x -> correct.equals(x.get("id"))
                    && TeacherListeningFacts.optionKey(answer).equals(TeacherListeningFacts.optionKey(x.get("text"))))) return null;
        }
        return json.valueToTree(Map.of("kind", kind, "sourceQuote", source, "question", question, "answerVi", answer,
                "explanationVi", explanation, "correctId", correct, "options", options, "facts", facts));
    }

    private static String gradeFacts(JsonNode facts, JsonNode marks) {
        if (facts.isEmpty() || !marks.isArray() || marks.size() != facts.size()) return "UNGRADED";
        int matched = 0;
        for (JsonNode mark : marks) {
            if (!mark.isTextual() || !Set.of("MATCHED", "MISSING", "CONTRADICTED").contains(mark.asText())) return "UNGRADED";
            if ("MATCHED".equals(mark.asText())) matched++;
        }
        return matched == facts.size() ? "CORRECT" : matched > 0 ? "PARTIAL" : "INCORRECT";
    }

    private String feedback(String outcome, String answer, String explanation) {
        return json.writeValueAsString(Map.of("outcome", outcome, "answerVi", answer, "explanationVi", explanation));
    }

    private State failTurn(long user, String id, String learnerId, String notice) {
        transaction(() -> {
            var session = lock(user, id);
            if (PREPARING.equals(session.get("phase"))) {
                if (learnerId != null) db.update("UPDATE teacher_turns SET status='ABANDONED' WHERE id=? AND status='PENDING'", learnerId);
                phase(id, LEARNER);
            }
            return null;
        });
        return state(user, id).withNotice(notice);
    }

    private String insertTurn(String sessionId, Map<String, Object> session, String role, String status,
                              String text, String language, String request, String fingerprint) {
        String id = id();
        db.update("""
                INSERT INTO teacher_turns(id,session_id,turn_seq,role,status,turn_text,language,input_request,input_fingerprint)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, id, sessionId, session.get("next_seq"), role, status, text, language, request, fingerprint);
        db.update("UPDATE teacher_sessions SET next_seq=next_seq+1 WHERE id=?", sessionId);
        return id;
    }

    private void phase(String id, String phase) {
        db.update("UPDATE teacher_sessions SET phase=?,last_seen=CURRENT_TIMESTAMP WHERE id=?", phase, id);
    }

    private Map<String, Object> lock(long user, String id) {
        var row = lockIfPresent(user, id);
        if (row == null) throw missing();
        return row;
    }

    private Map<String, Object> lockIfPresent(long user, String id) {
        if (first("SELECT id FROM app_users WHERE id=? FOR UPDATE", user) == null) return null;
        return first("SELECT * FROM teacher_sessions WHERE id=? AND user_id=? FOR UPDATE", id, user);
    }

    private void lockOwner(long user) {
        if (first("SELECT id FROM app_users WHERE id=? FOR UPDATE", user) == null) throw missing();
    }

    private Map<String, Object> own(long user, String id) {
        var row = first("SELECT * FROM teacher_sessions WHERE id=? AND user_id=?", id, user);
        if (row == null) throw missing();
        return row;
    }

    private Map<String, Object> first(String query, Object... args) {
        var rows = db.queryForList(query, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private <T> T transaction(Supplier<T> action) {
        return tx.execute(status -> action.get());
    }

    private JsonNode node(Object text) { return json.readTree(text.toString()); }

    private static String field(JsonNode node, String key, int max) {
        var field = node.path(key);
        String text = field.isTextual() ? field.asText().strip() : "";
        return text.length() <= max ? text : "";
    }

    private static String str(Map<String, Object> row, String key) { return (String) row.get(key); }
    private static String id() { return UUID.randomUUID().toString(); }
    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static void require(Map<String, Object> row, String phase) {
        if (!phase.equals(row.get("phase"))) throw conflict();
    }

    private static void requireTurn(Map<String, Object> row, String turnId) {
        if (!turnId.equals(row.get("current_turn"))) throw conflict();
    }

    private static ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND); }
    private static ResponseStatusException conflict() { return new ResponseStatusException(HttpStatus.CONFLICT); }
    static ResponseStatusException invalid() { return new ResponseStatusException(HttpStatus.BAD_REQUEST); }
}
