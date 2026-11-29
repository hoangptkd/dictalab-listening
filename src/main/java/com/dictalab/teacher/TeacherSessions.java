package com.dictalab.teacher;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.task.TaskExecutor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

@Service
@ConditionalOnProperty(name = "dictalab.teacher.enabled", havingValue = "true")
class TeacherSessions {
    private static final String PREPARING = "PREPARING", READY = "SPEECH_READY", PLAYING = "PLAYING",
            LEARNER = "LEARNER", CHECK = "CHECK", GRADING = "GRADING", CLOSED = "CLOSED";
    private static final Set<String> SPEECH_VOICES = Set.of(
            "skylar", "daniel", "gemma", "archie", "jacqueline", "kyle", "victoria", "george");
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
                 boolean suggestEnd, boolean onboarding, Map<String, Object> feedback, String notice) {
        State withNotice(String message) {
            return new State(sessionId, phase, turnId, card, check, suggestEnd, onboarding, feedback, message);
        }
    }

    State start(long user, UUID request, String mode, String topic) {
        if (!Set.of("TEACHER", "FREE").contains(mode == null ? "" : mode)) throw invalid();
        String supplied = topic == null ? "" : topic.strip();
        if (supplied.length() > 200) throw invalid();
        String fingerprint = hash((mode + "\n" + supplied).getBytes(StandardCharsets.UTF_8));
        var started = transaction(() -> {
            lockOwner(user);
            var old = first("SELECT id,start_fingerprint FROM teacher_sessions WHERE user_id=? AND start_request=?",
                    user, request.toString());
            if (old != null) {
                if (!fingerprint.equals(old.get("start_fingerprint"))) throw conflict();
                return Map.entry(str(old, "id"), false);
            }
            String id = id();
            db.update("INSERT INTO teacher_sessions(id,user_id,start_request,start_fingerprint,mode,topic,phase) VALUES (?,?,?,?,?,?,?)",
                    id, user, request.toString(), fingerprint, mode, supplied, PREPARING);
            return Map.entry(id, true);
        });
        return started.getValue() ? reply(user, started.getKey(), null, null, 0) : state(user, started.getKey());
    }

    State turn(long user, String sessionId, UUID request, byte[] wav) {
        String fingerprint = hash(wav);
        String input = transaction(() -> {
            var session = lock(user, sessionId);
            var previous = first("SELECT input_fingerprint FROM teacher_turns WHERE session_id=? AND input_request=?",
                    sessionId, request.toString());
            if (previous != null) {
                if (!fingerprint.equals(previous.get("input_fingerprint"))) throw conflict();
                return null;
            }
            require(session, LEARNER);
            phase(sessionId, PREPARING);
            db.update("UPDATE teacher_sessions SET current_turn=NULL WHERE id=?", sessionId);
            return insertTurn(sessionId, session, "LEARNER", "PENDING", null, null, request.toString(), fingerprint);
        });
        if (input == null) return state(user, sessionId);
        String text;
        try {
            text = ai.transcribe(user, wav);
        } catch (RuntimeException failure) {
            text = "";
        }
        if (text.isBlank()) return failTurn(user, sessionId, input, "Chưa nhận được lời nói rõ. Bạn có thể nói lại.");
        String acceptedText = text;
        Number version = transaction(() -> {
            var session = lock(user, sessionId);
            if (!PREPARING.equals(session.get("phase"))) return null;
            db.update("UPDATE teacher_turns SET turn_text=?,status='ACCEPTED' WHERE id=? AND status='PENDING'", acceptedText, input);
            Number revision = (Number) profile.context(user).get("goalVersion");
            if ("TEACHER".equals(session.get("mode"))) profile.completeOnboarding(user);
            return revision;
        });
        return version == null ? state(user, sessionId) : reply(user, sessionId, input, request.toString(), version.longValue());
    }

    private State reply(long user, String id, String learnerId, String goalRequest, long goalVersion) {
        var session = own(user, id);
        if (!PREPARING.equals(session.get("phase"))) return state(user, id);
        boolean teacher = "TEACHER".equals(session.get("mode"));
        var context = Map.of("profile", profile.context(user), "topic", session.get("topic"),
                "starting", learnerId == null, "roleContext", session.get("role_context"), "recentTurns", promptTurns(id, 8));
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
        JsonNode card = card(result.path("card"));
        JsonNode check = teacher && card == null && "en".equals(language) && learnerId != null
                && canOfferCheck(id) ? check(result.path("check"), speech) : null;
        String goal = field(result, "goalChange", 300);
        transaction(() -> {
            var row = lock(user, id);
            if (!PREPARING.equals(row.get("phase"))) return null;
            if (learnerId != null && !goal.isEmpty())
                profile.updateVoiceGoal(user, goal, goalVersion, goalRequest, id, learnerId);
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
            String candidate = field(grade, "outcome", 10);
            String reference = field(grade, "answerVi", 240);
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
                    "TEACHER".equals(session.get("mode")) && !CLOSED.equals(phase) && profile.isOnboarding(user), feedback, null);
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
        var turns = promptTurns(id, 24);
        if (turns.stream().anyMatch(t -> "LEARNER".equals(t.get("role")))) {
            var submitted = db.query("""
                    SELECT id,source_turn,status,private_payload,feedback FROM teacher_checks WHERE session_id=?
                    AND status IN ('CORRECT','PARTIAL','INCORRECT') ORDER BY id LIMIT 12
                    """, (rs, row) -> {
                var check = node(rs.getString("private_payload"));
                var feedback = rs.getString("feedback");
                return Map.of("checkId", rs.getString("id"), "sourceTurnId", rs.getString("source_turn"),
                        "outcome", rs.getString("status"), "question", check.path("question").asText(),
                        "sourceQuote", check.path("sourceQuote").asText(),
                        "explanationVi", feedback == null ? "" : node(feedback).path("explanationVi").asText());
            }, id);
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
                    && result.path("knowledge").isArray() && result.path("nextFocus").isTextual();
            String content = !usable ? fallback : json.writeValueAsString(Map.of(
                    "strengths", lines(result.path("strengths"), 3), "improvements", lines(result.path("improvements"), 2),
                    "knowledge", lines(result.path("knowledge"), 3), "nextFocus", field(result, "nextFocus", 300),
                    "listening", listening));
            String status = usable ? "READY" : "UNAVAILABLE";
            if (usable && !field(result, "topic", 200).isEmpty())
                db.update("UPDATE teacher_sessions SET topic=? WHERE id=? AND topic='' AND summary_status='RUNNING'",
                        field(result, "topic", 200), id);
            if (db.update("UPDATE teacher_sessions SET summary_status=?,summary=? WHERE id=? AND summary_status='RUNNING'",
                    status, content, id) == 1 && usable) profile.applySummary(user, id, result.path("observation"));
            return null;
        });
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

    private List<String> lines(JsonNode values, int limit) {
        List<String> valid = new ArrayList<>();
        if (values.isArray()) for (JsonNode value : values) {
            if (value.isTextual() && !value.asText().isBlank() && value.asText().length() <= 450) valid.add(value.asText());
            if (valid.size() == limit) break;
        }
        return valid;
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

    private JsonNode card(JsonNode value) {
        String term = field(value, "term", 100);
        String meaning = field(value, "meaningVi", 240);
        String example = field(value, "example", 240);
        if (term.isEmpty() || meaning.isEmpty() || example.isEmpty()) return null;
        return json.valueToTree(Map.of("term", term, "meaningVi", meaning, "example", example));
    }

    private JsonNode check(JsonNode value, String spoken) {
        String kind = field(value, "kind", 5);
        String source = field(value, "sourceQuote", 450);
        String question = field(value, "question", 220);
        String answer = field(value, "answerVi", 240);
        String explanation = field(value, "explanationVi", 240);
        String sourceLower = source.toLowerCase(Locale.ROOT);
        String questionLower = question.toLowerCase(Locale.ROOT);
        if (!Set.of("MCQ", "SHORT").contains(kind) || source.length() < 8 || !spoken.contains(source)
                || question.isEmpty() || answer.isEmpty() || explanation.isEmpty()
                || spoken.toLowerCase(Locale.ROOT).contains(questionLower)
                || questionLower.contains(sourceLower) || questionLower.contains(answer.toLowerCase(Locale.ROOT))) return null;
        var options = new ArrayList<Map<String, String>>();
        String correct = field(value, "correctId", 1);
        if ("MCQ".equals(kind)) {
            var candidates = value.path("options");
            if (!candidates.isArray() || candidates.size() < 2 || candidates.size() > 4) return null;
            var distinct = new HashSet<String>();
            for (JsonNode candidate : candidates) {
                if (!candidate.isTextual()) return null;
                String text = candidate.asText().strip();
                if (text.isEmpty() || text.length() > 160 || !distinct.add(text.toLowerCase(Locale.ROOT))
                        || text.toLowerCase(Locale.ROOT).contains(sourceLower)) return null;
                options.add(Map.of("id", Integer.toString(options.size() + 1), "text", text));
            }
            if (options.stream().noneMatch(x -> correct.equals(x.get("id")))) return null;
        }
        return json.valueToTree(Map.of("kind", kind, "sourceQuote", source, "question", question, "answerVi", answer,
                "explanationVi", explanation, "correctId", correct, "options", options));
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
