package com.dictalab.teacher;

import com.dictalab.scenario.ScenarioJson;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.BreakIterator;
import java.text.Normalizer;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
class TeacherProfile {
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private static final Pattern GOAL_INTENT = Pattern.compile(
            "^(?:actually,?\\s+|please\\s+)?(?:"
            + "(?:from now on|going forward|in future sessions|for future sessions),? (?:i want|i would like|i['’]d like) to(?= (?:practi[cs]e|learn|improve|work on|focus on|study|train)\\b)|"
            + "i want to work towards|my (?:new |long[- ]term |learning )?goal is|"
            + "(?:i want|i would like|i['’]d like) to (?:change|update|set) my (?:learning )?goal (?:to|as)|"
            + "(?:từ (?:nay|giờ|bây giờ)|các buổi sau),? (?:tôi|mình|em) muốn(?= (?:tập|luyện|học|ôn|cải thiện|tập trung)\\b)|"
            + "(?:từ (?:nay|giờ|bây giờ),? )?mục tiêu (?:mới |dài hạn |học tập )?của (?:tôi|mình|em) là|"
            + "(?:tôi|mình|em) muốn (?:đổi|thay đổi|cập nhật|đặt) mục tiêu (?:sang|thành|là))\\b[\\s,:]+",
            Pattern.UNICODE_CHARACTER_CLASS | Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern GOAL_NEGATION = Pattern.compile(
            "^(?:[,.!?:;\"“‘]|(?:i |tôi |mình |em |please )*(?:do not|don't|never|not|không|đừng|chưa)\\b)",
            Pattern.UNICODE_CHARACTER_CLASS | Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern LEARNING_SCOPE = Pattern.compile(
            "\\b(?:learning goal|future sessions|english|language learning|practi[cs]e (?:job )?interviews|"
            + "mục tiêu học tập|các buổi sau|tiếng anh|(?:tập|luyện) phỏng vấn)\\b",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern ENGLISH_SIGNAL = Pattern.compile(
            "\\b(?:i|i'm|i've|we|you|they|it|this|that|the|a|an|my|your|our|can|could|would|should|do|does|did|will|was|were|have|had|has|is|are|to|in|for|with|of|from)\\b",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern HELP_REQUEST = Pattern.compile(
            "^(?:can (?:you|i) |could (?:you|i) |how do i |what does |i don.t understand |please )"
            + ".*\\b(?:explain|say|mean|understand|repeat|translate|slower)\\b", Pattern.CASE_INSENSITIVE);
    private static final Set<String> CONTEXTS = Set.of("DAILY_LIFE", "WORK", "TRAVEL", "JOB_INTERVIEW");
    private final JdbcTemplate db;
    private final ObjectMapper json;

    TeacherProfile(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    enum Skill {
        LISTENING, SPEAKING, INTERACTION, FOUNDATION;

        static Skill parse(String code) {
            for (Skill skill : values()) if (skill.name().equals(code)) return skill;
            return null;
        }

        String levelColumn() {
            return name().toLowerCase(Locale.ROOT) + "_level";
        }
    }

    private enum Level { UNASSESSED, BEGINNER, DEVELOPING, INDEPENDENT, CONFIDENT }

    record GoalRequest(String goal, long expectedVersion, String requestId) {}
    record GoalEdit(String goal, long goalVersion) {}
    record Evidence(String sessionId, String turnId, String sourceTurnId, String checkId) {}
    private record PromptState(String goal, long version, boolean onboardingCompleted, Map<Skill, Level> levels,
                               String topic, String skill, String strength, String weakness, String review,
                               String nextFocus) {}
    private record Observation(Skill skill, Level level, String context, String reason, Evidence evidence,
                               String evidenceKey) {}
    record ReviewNotes(String strength, String weakness, String review, String nextFocus) {}
    private record ClosedSession(OffsetDateTime endedAt, String topic, String skill, String summary) {}
    private record Anchor(String sessionId, OffsetDateTime endedAt, Level level, String context,
                          String topicKey, String evidenceKey) {}

    @Transactional(readOnly = true)
    public Map<String, Object> context(long user) {
        var profile = state(user);
        var result = new LinkedHashMap<String, Object>();
        result.put("goal", profile.goal());
        result.put("goalVersion", profile.version());
        result.put("onboardingCompleted", profile.onboardingCompleted());
        result.put("levels", profile.levels());
        result.put("topic", profile.topic());
        result.put("skill", profile.skill());
        result.put("strength", profile.strength());
        result.put("weakness", profile.weakness());
        result.put("review", profile.review());
        result.put("nextFocus", profile.nextFocus());
        return result;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> promptContext(long user) {
        var result = context(user);
        if (!hasGroundedNotes(user)) {
            for (String field : java.util.List.of("topic", "skill", "strength", "weakness", "review", "nextFocus"))
                result.put(field, null);
        }
        return result;
    }

    private boolean hasGroundedNotes(long user) {
        var summaries = db.queryForList("""
                SELECT s.summary FROM teacher_profiles p JOIN teacher_sessions s
                  ON s.user_id=p.user_id AND s.id=p.last_observation_session WHERE p.user_id=?
                """, String.class, user);
        return !summaries.isEmpty() && groundedSummary(summaries.get(0));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> profile(long user) {
        var result = promptContext(user);
        result.put("levelHistory", db.query("""
                SELECT h.skill, h.previous_level, h.new_level, h.changed_at,
                       latest.reason, latest.session_id, latest.turn_id, latest.source_turn_id, latest.check_id,
                       earlier.session_id AS earlier_session_id, earlier.turn_id AS earlier_turn_id,
                       earlier.source_turn_id AS earlier_source_turn_id, earlier.check_id AS earlier_check_id
                FROM teacher_level_history h
                JOIN teacher_skill_observations latest ON latest.session_id=h.session_id AND latest.skill=h.skill
                JOIN teacher_skill_observations earlier ON earlier.session_id=h.supporting_session_id AND earlier.skill=h.skill
                WHERE h.user_id=? AND latest.user_id=h.user_id AND earlier.user_id=h.user_id
                ORDER BY h.changed_at DESC, h.session_id DESC, h.skill
                """, (rs, row) -> Map.of(
                    "skill", rs.getString("skill"), "previousLevel", rs.getString("previous_level"),
                    "newLevel", rs.getString("new_level"), "reason", rs.getString("reason"),
                    "changedAt", rs.getObject("changed_at", OffsetDateTime.class).toInstant().toString(),
                    "evidence", java.util.List.of(evidence(rs, ""), evidence(rs, "earlier_"))), user));
        return result;
    }

    @Transactional(readOnly = true)
    public boolean isOnboarding(long user) {
        return !state(user).onboardingCompleted();
    }

    @Transactional
    public void completeOnboarding(long user) {
        if (!lockOwner(user)) return;
        ensureProfile(user);
        db.update("UPDATE teacher_profiles SET onboarding_completed=TRUE WHERE user_id=? AND onboarding_completed=FALSE", user);
    }

    @Transactional
    public GoalEdit updateGoal(long user, GoalRequest request) {
        if (request == null || !validGoal(request.goal(), request.expectedVersion(), request.requestId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Mục tiêu hoặc mã thao tác không hợp lệ.");
        }
        return saveGoal(user, request.goal().strip(), request.expectedVersion(), uuid(request.requestId()), null);
    }

    @Transactional
    public boolean updateVoiceGoal(long user, long expectedVersion, String requestId, String sessionId, String turnId) {
        if (expectedVersion < 0 || uuid(requestId) == null || !lockOwner(user)) return false;
        String key = uuid(requestId);
        var accepted = db.queryForList("""
                SELECT t.turn_text, s.role_context FROM teacher_turns t JOIN teacher_sessions s ON s.id=t.session_id
                WHERE s.user_id=? AND s.id=? AND t.id=? AND t.input_request=?
                  AND t.role='LEARNER' AND t.status='ACCEPTED' AND s.ended_at IS NULL
                """, user, sessionId, turnId, key);
        if (accepted.isEmpty()) return false;
        var source = accepted.get(0);
        String requested = requestedGoal((String)source.get("turn_text"), !((String)source.get("role_context")).isBlank());
        return requested != null && saveGoal(user, requested, expectedVersion, key, turnId) != null;
    }

    private GoalEdit saveGoal(long user, String goal, long expected, String requestId, String turnId) {
        // Serialize goal revisions with voice writes, callbacks and account deletion.
        if (turnId == null && !lockOwner(user)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        String fingerprint = ScenarioJson.hash(json.writeValueAsString(new Object[]{goal, expected, turnId}));
        var prior = db.queryForList("""
                SELECT input_hash, result_goal, result_version FROM teacher_goal_requests WHERE user_id=? AND request_id=?
                """, user, requestId);
        if (!prior.isEmpty()) {
            var receipt = prior.get(0);
            if (fingerprint.equals(receipt.get("input_hash"))) {
                return new GoalEdit((String) receipt.get("result_goal"), ((Number) receipt.get("result_version")).longValue());
            }
            if (turnId != null) return null;
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Mã thao tác đã được dùng cho nội dung khác.");
        }
        var current = state(user);
        if (current.version() != expected) {
            if (turnId != null) return null;
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Mục tiêu đã thay đổi. Hãy tải lại trước khi sửa.");
        }
        ensureProfile(user);
        long version = current.version() + 1;
        db.update("UPDATE teacher_profiles SET goal=?, goal_version=? WHERE user_id=?", goal, version, user);
        db.update("""
                INSERT INTO teacher_goal_requests (user_id, request_id, input_hash, result_goal, result_version, source_turn_id)
                VALUES (?, ?, ?, ?, ?, ?)
                """, user, requestId, fingerprint, goal, version, turnId);
        return new GoalEdit(goal, version);
    }

    @Transactional
    public void applySummary(long user, String sessionId, JsonNode observation, ReviewNotes notes) {
        if (!lockOwner(user)) return;
        var closed = db.query("""
                SELECT ended_at, topic, skill, summary FROM teacher_sessions WHERE user_id=? AND id=?
                  AND ended_at IS NOT NULL AND summary_status='READY' AND profile_applied=FALSE
                """, (rs, row) -> new ClosedSession(rs.getObject("ended_at", OffsetDateTime.class), rs.getString("topic"),
                        rs.getString("skill"), rs.getString("summary")), user, sessionId);
        if (closed.isEmpty()) return;
        var session = closed.get(0);
        var skills = new LinkedHashMap<Skill, Observation>();
        if (observation != null && observation.path("skills").isArray()) {
            for (var raw : observation.path("skills")) {
                if (skills.size() == Skill.values().length) break;
                var item = validateObservation(sessionId, raw);
                if (item != null) skills.putIfAbsent(item.skill(), item);
            }
        }
        String skill = session.skill();
        if (skill == null && !skills.isEmpty()) skill = skills.keySet().iterator().next().name();
        db.update("""
                UPDATE teacher_sessions SET profile_applied=TRUE, skill=?, summary_search=? WHERE user_id=? AND id=?
                """, skill, summarySearch(session.summary()), user, sessionId);
        if (skills.isEmpty() && notes == null) return;

        ensureProfile(user);
        boolean preserve = hasGroundedNotes(user);
        db.update("""
                UPDATE teacher_profiles SET topic=COALESCE(?,CASE WHEN ? THEN topic END),
                    skill=COALESCE(?,CASE WHEN ? THEN skill END),
                    strength=COALESCE(?,CASE WHEN ? THEN strength END), weakness=COALESCE(?,CASE WHEN ? THEN weakness END),
                    review=COALESCE(?,CASE WHEN ? THEN review END), next_focus=COALESCE(?,CASE WHEN ? THEN next_focus END),
                    last_observation_at=?, last_observation_session=?
                WHERE user_id=? AND (last_observation_at IS NULL OR last_observation_at < ?
                        OR (last_observation_at = ? AND last_observation_session < ?))
                """, session.topic().isBlank() ? null : session.topic(), preserve, skill, preserve,
                notes == null ? null : notes.strength(), preserve, notes == null ? null : notes.weakness(), preserve,
                notes == null ? null : notes.review(), preserve, notes == null ? null : notes.nextFocus(), preserve,
                session.endedAt(), sessionId, user, session.endedAt(), session.endedAt(), sessionId);

        String topicKey = evidenceKey(session.topic());
        for (var item : skills.values()) {
            var source = item.evidence();
            db.update("""
                    INSERT INTO teacher_skill_observations (session_id,user_id,skill,observed_level,ended_at,
                        context_code,topic_key,evidence_key,reason,turn_id,source_turn_id,check_id)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                    """, sessionId, user, item.skill().name(), item.level().name(), session.endedAt(), item.context(),
                    topicKey, item.evidenceKey(), item.reason(), source.turnId(), source.sourceTurnId(), source.checkId());
            considerLevel(user, item.skill());
        }
    }

    private Observation validateObservation(String session, JsonNode raw) {
        Skill skill = Skill.parse(field(raw, "skill", 40));
        String context = field(raw, "context", 32);
        String level = field(raw, "level", 16);
        String reason = field(raw, "reason", 300);
        if (skill == null || context == null || !CONTEXTS.contains(context) || level == null || reason == null) return null;
        Level proposed;
        try {
            proposed = Level.valueOf(level);
        } catch (IllegalArgumentException unknownLevel) {
            return null;
        }
        if (proposed == Level.UNASSESSED) return null;
        String check = uuid(field(raw, "checkId", 36));
        String sourceTurn = uuid(field(raw, "sourceTurnId", 36));
        if (check != null) {
            if (skill != Skill.LISTENING) return null;
            var sources = db.queryForList("""
                    SELECT t.id, t.turn_text FROM teacher_checks c JOIN teacher_turns t ON t.id=c.source_turn
                    WHERE c.id=? AND c.session_id=? AND t.session_id=c.session_id
                      AND c.status='CORRECT' AND c.answer IS NOT NULL
                      AND t.role='TEACHER' AND t.status='PLAYED' AND t.language='en'
                    """, check, session);
            if (sources.isEmpty()) return null;
            var source = sources.get(0);
            String turn = (String) source.get("id");
            if (sourceTurn != null && !sourceTurn.equals(turn)) return null;
            String sourceText = (String) source.get("turn_text");
            String key = evidenceKey(sourceText);
            if (key == null) return null;
            return new Observation(skill, proposed, context, reason, new Evidence(session, turn, null, check), key);
        }

        String turnId = uuid(field(raw, "turnId", 36));
        String quote = field(raw, "quote", 300);
        if (turnId == null || quote == null || quote.length() < 5 || evidenceKey(quote) == null) return null;
        boolean productive = skill == Skill.FOUNDATION || skill == Skill.SPEAKING;
        if (productive && (!englishEvidence(quote) || HELP_REQUEST.matcher(quote).find() || !reason.contains(quote))) return null;
        var turns = db.queryForList("""
                SELECT t.turn_text, s.id AS source_id
                FROM teacher_turns t LEFT JOIN teacher_turns s ON s.session_id=t.session_id
                    AND s.turn_seq=t.turn_seq-1 AND s.role='TEACHER' AND s.status='PLAYED' AND s.language='en'
                WHERE t.id=? AND t.session_id=? AND t.role='LEARNER' AND t.status='ACCEPTED'
                """, turnId, session);
        if (turns.isEmpty()) return null;
        var turn = turns.get(0);
        String spoken = (String) turn.get("turn_text");
        if (spoken == null || !spoken.contains(quote)) return null;
        boolean needsSource = skill == Skill.LISTENING || skill == Skill.INTERACTION;
        if (needsSource && (sourceTurn == null || !sourceTurn.equals(turn.get("source_id")))) return null;
        String key = evidenceKey(quote);
        if (key == null) return null;
        return new Observation(skill, proposed, context, reason,
                new Evidence(session, turnId, needsSource ? sourceTurn : null, null), key);
    }

    private void considerLevel(long user, Skill skill) {
        String code = skill.name();
        String column = skill.levelColumn();
        String current = db.queryForObject("SELECT " + column + " FROM teacher_profiles WHERE user_id=?", String.class, user);
        // New observations can only pair with sessions whose evidence was validated by Core.
        String grounded = "EXISTS (SELECT 1 FROM teacher_sessions s WHERE s.id=o.session_id"
                + " AND s.user_id=o.user_id AND s.summary LIKE '%\"evidenceVersion\":1%')";
        var anchor = db.query("""
                SELECT o.* FROM teacher_skill_observations o WHERE o.user_id=? AND o.skill=? AND %s
                ORDER BY o.ended_at DESC, o.session_id DESC LIMIT 1
                """.formatted(grounded), (rs, row) -> anchor(rs), user, code).stream().findFirst().orElse(null);
        if (anchor == null) return;
        if (anchor.level().name().equals(current)) return;
        var last = db.query("""
                SELECT o.* FROM teacher_level_history h JOIN teacher_skill_observations o
                    ON o.session_id=h.session_id AND o.skill=h.skill
                WHERE h.user_id=? AND h.skill=? ORDER BY o.ended_at DESC, o.session_id DESC LIMIT 1
                """, (rs, row) -> anchor(rs), user, code).stream().findFirst().orElse(null);

        // Both observations must be newer than the previous transition, with no later contradictory evidence.
        String sql = """
                SELECT o.session_id FROM teacher_skill_observations o
                WHERE o.user_id=? AND o.skill=? AND o.observed_level=? AND o.context_code<>? AND o.evidence_key<>?
                  AND %s
                  AND NOT EXISTS (SELECT 1 FROM teacher_skill_observations conflicting
                    WHERE conflicting.user_id=o.user_id AND conflicting.skill=o.skill
                      AND conflicting.observed_level<>o.observed_level
                      AND %s
                      AND (conflicting.ended_at>o.ended_at OR
                          (conflicting.ended_at=o.ended_at AND conflicting.session_id>o.session_id)))
                """.formatted(grounded, grounded.replace("o.session_id", "conflicting.session_id")
                        .replace("o.user_id", "conflicting.user_id"));
        var args = new ArrayList<Object>();
        args.addAll(java.util.List.of(user, code, anchor.level().name(), anchor.context(), anchor.evidenceKey()));
        if (anchor.topicKey() != null) {
            sql += " AND (o.topic_key IS NULL OR o.topic_key<>?)";
            args.add(anchor.topicKey());
        }
        if (last != null) {
            sql += " AND (o.ended_at>? OR (o.ended_at=? AND o.session_id>?))";
            args.addAll(java.util.List.of(last.endedAt(), last.endedAt(), last.sessionId()));
        }
        var supporting = db.queryForList(sql + " ORDER BY o.ended_at DESC, o.session_id DESC LIMIT 1", String.class, args.toArray());
        if (supporting.isEmpty()) return;
        db.update("UPDATE teacher_profiles SET " + column + "=? WHERE user_id=?", anchor.level().name(), user);
        db.update("""
                INSERT INTO teacher_level_history (user_id,skill,previous_level,new_level,session_id,supporting_session_id)
                VALUES (?,?,?,?,?,?)
                """, user, code, current, anchor.level().name(), anchor.sessionId(), supporting.get(0));
    }

    private PromptState state(long user) {
        var levels = new EnumMap<Skill, Level>(Skill.class);
        for (Skill skill : Skill.values()) levels.put(skill, Level.UNASSESSED);
        return db.query("SELECT * FROM teacher_profiles WHERE user_id=?", (rs, row) -> {
            for (Skill skill : Skill.values()) levels.put(skill, Level.valueOf(rs.getString(skill.levelColumn())));
            return new PromptState(rs.getString("goal"), rs.getLong("goal_version"), rs.getBoolean("onboarding_completed"),
                    levels, rs.getString("topic"), rs.getString("skill"), rs.getString("strength"), rs.getString("weakness"),
                    rs.getString("review"), rs.getString("next_focus"));
        }, user).stream().findFirst().orElseGet(() -> new PromptState("", 0, false, levels, null, null, null, null, null, null));
    }

    private boolean lockOwner(long user) {
        return !db.queryForList("SELECT id FROM app_users WHERE id=? FOR UPDATE", user).isEmpty();
    }

    private void ensureProfile(long user) {
        db.update("INSERT INTO teacher_profiles (user_id) VALUES (?) ON CONFLICT DO NOTHING", user);
    }

    private String summarySearch(String summary) {
        if (summary == null) return null;
        var saved = json.readTree(summary);
        var search = new ArrayList<String>();
        for (String key : Set.of("strengths", "improvements", "knowledge")) {
            if (!saved.path(key).isArray()) continue;
            for (var item : saved.path(key)) if (item.isString()) search.add(item.asText());
        }
        if (saved.path("nextFocus").isString()) search.add(saved.path("nextFocus").asText());
        return String.join("\n", search);
    }

    static String uuid(String value) {
        return value != null && UUID_TEXT.matcher(value).matches() ? UUID.fromString(value).toString() : null;
    }

    private static boolean validGoal(String goal, long version, String requestId) {
        return goal != null && goal.length() <= 500 && goal.codePoints().noneMatch(Character::isISOControl)
                && version >= 0 && uuid(requestId) != null;
    }

    static String requestedGoal(String text, boolean inRole) {
        if (text == null) return null;
        var sentences = BreakIterator.getSentenceInstance(Locale.ENGLISH);
        sentences.setText(text);
        String goal = null;
        for (int start = sentences.first(), end = sentences.next(); end != BreakIterator.DONE; start = end, end = sentences.next()) {
            String sentence = text.substring(start, end).strip();
            if (sentence.endsWith("?")) continue;
            var intent = GOAL_INTENT.matcher(sentence);
            if (!intent.find()) continue;
            if ((inRole || intent.group().strip().equalsIgnoreCase("my goal is"))
                    && !LEARNING_SCOPE.matcher(sentence).find()) continue;
            String remaining = normalizeGoal(sentence.substring(intent.end()));
            if (remaining.isBlank() || remaining.length() > 500 || remaining.codePoints().anyMatch(Character::isISOControl)
                    || GOAL_NEGATION.matcher(remaining.replace('’', '\'')).find()) return null;
            goal = remaining;
        }
        return goal;
    }

    private static String normalizeGoal(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).strip().replaceFirst("[.!?]+$", "").strip();
    }

    static boolean englishEvidence(String quote) {
        return quote != null && quote.split("\\s+").length >= 2 && ENGLISH_SIGNAL.matcher(quote).find();
    }

    private boolean groundedSummary(String summary) {
        return summary != null && json.readTree(summary).path("evidenceVersion").asInt() == 1;
    }

    private static String field(JsonNode node, String key, int limit) {
        if (node == null || !node.path(key).isString()) return null;
        String value = node.path(key).asText().strip();
        return value.isEmpty() || value.length() > limit || value.codePoints().anyMatch(Character::isISOControl) ? null : value;
    }

    private static String evidenceKey(String text) {
        if (text == null) return null;
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
        return normalized.isEmpty() ? null : ScenarioJson.hash(normalized);
    }

    private static Evidence evidence(ResultSet rs, String prefix) throws SQLException {
        return new Evidence(rs.getString(prefix + "session_id"), rs.getString(prefix + "turn_id"),
                rs.getString(prefix + "source_turn_id"), rs.getString(prefix + "check_id"));
    }

    private static Anchor anchor(ResultSet rs) throws SQLException {
        return new Anchor(rs.getString("session_id"), rs.getObject("ended_at", OffsetDateTime.class),
                Level.valueOf(rs.getString("observed_level")), rs.getString("context_code"), rs.getString("topic_key"),
                rs.getString("evidence_key"));
    }
}
