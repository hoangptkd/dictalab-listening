package com.dictalab.teacher;

import com.dictalab.scenario.ScenarioJson;
import com.dictalab.security.DictaLabPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/teacher")
@ConditionalOnProperty(prefix = "dictalab.teacher", name = "enabled", havingValue = "true")
class TeacherHistoryController {
    private static final int MAX_GOAL_REQUEST_BYTES = 4096;
    private static final String SESSION_COLUMNS = "s.id,s.mode,s.transport,s.topic,s.skill,s.started_at,s.ended_at,s.close_reason,s.summary_status";
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TeacherProfile profile;

    TeacherHistoryController(JdbcTemplate db, ObjectMapper json, TeacherProfile profile) {
        this.db = db;
        this.json = json;
        this.profile = profile;
    }

    record HistoryPage(List<Map<String, Object>> items, String nextCursor) {}
    record TranscriptTurn(String turnId, String role, String status, String text, int sequence) {}
    private record HistoryCursor(OffsetDateTime endedAt, String id) {
        String encode() {
            String value = endedAt.toInstant() + "|" + id;
            return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.US_ASCII));
        }

        static HistoryCursor decode(String encoded) {
            if (encoded == null) return null;
            if (encoded.length() > 120) throw invalid();
            try {
                var decoded = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.US_ASCII).split("[|]", -1);
                if (decoded.length == 2 && TeacherProfile.uuid(decoded[1]) != null) {
                    return new HistoryCursor(timestamp(decoded[0]), TeacherProfile.uuid(decoded[1]));
                }
            } catch (RuntimeException invalidCursor) {
                throw invalid();
            }
            throw invalid();
        }
    }

    @GetMapping("/sessions")
    ResponseEntity<HistoryPage> history(@AuthenticationPrincipal DictaLabPrincipal owner,
                                       @RequestParam(required = false) String from, @RequestParam(required = false) String to,
                                       @RequestParam(required = false) String topic, @RequestParam(required = false) String skill,
                                       @RequestParam(required = false) String q, @RequestParam(required = false) String cursor,
                                       @RequestParam(defaultValue = "20") int limit) {
        if (limit < 1 || limit > 50 || (skill != null && TeacherProfile.Skill.parse(skill) == null)) throw invalid();
        var before = HistoryCursor.decode(cursor);
        var start = date(from, false);
        var end = date(to, true);
        if (start != null && end != null && !start.isBefore(end)) throw invalid();
        var topicPattern = literalPattern(topic, 200);
        var searchPattern = literalPattern(q, 100);

        var sql = new StringBuilder("SELECT " + SESSION_COLUMNS + " FROM teacher_sessions s WHERE s.user_id=? AND s.ended_at IS NOT NULL");
        var args = new ArrayList<Object>();
        args.add(owner.id());
        if (start != null) {
            sql.append(" AND s.ended_at>=?");
            args.add(start);
        }
        if (end != null) {
            sql.append(" AND s.ended_at<?");
            args.add(end);
        }
        if (skill != null) {
            sql.append("""
                     AND (s.skill=? OR EXISTS (SELECT 1 FROM teacher_skill_observations o
                         WHERE o.user_id=s.user_id AND o.session_id=s.id AND o.skill=?))
                    """);
            args.addAll(List.of(skill, skill));
        }
        if (topicPattern != null) {
            sql.append(" AND LOWER(s.topic) LIKE ? ESCAPE '!'");
            args.add(topicPattern);
        }
        if (searchPattern != null) {
            sql.append("""
                     AND (LOWER(s.topic) LIKE ? ESCAPE '!' OR LOWER(s.summary_search) LIKE ? ESCAPE '!'
                       OR EXISTS (SELECT 1 FROM teacher_turns t WHERE t.session_id=s.id
                          AND ((t.role='LEARNER' AND t.status='ACCEPTED') OR (t.role='TEACHER' AND t.status='PLAYED'))
                          AND LOWER(t.turn_text) LIKE ? ESCAPE '!'))
                    """);
            args.addAll(List.of(searchPattern, searchPattern, searchPattern));
        }
        if (before != null) {
            sql.append(" AND (s.ended_at<? OR (s.ended_at=? AND s.id<?))");
            args.addAll(List.of(before.endedAt(), before.endedAt(), before.id()));
        }
        sql.append(" ORDER BY s.ended_at DESC,s.id DESC LIMIT ?");
        args.add(limit + 1);
        var rows = db.query(sql.toString(), (rs, row) -> session(rs), args.toArray());
        var items = rows.subList(0, Math.min(limit, rows.size()));
        String next = null;
        if (rows.size() > limit) {
            var last = items.get(items.size() - 1);
            next = new HistoryCursor(OffsetDateTime.parse((String) last.get("endedAt")), (String) last.get("sessionId")).encode();
        }
        return noStore(new HistoryPage(items, next));
    }

    @GetMapping("/sessions/{sessionId}")
    ResponseEntity<Map<String, Object>> detail(@AuthenticationPrincipal DictaLabPrincipal owner, @PathVariable String sessionId) {
        String id = TeacherProfile.uuid(sessionId);
        if (id == null) throw missing();
        var items = db.query("""
                SELECT * FROM teacher_sessions WHERE user_id=? AND id=? AND ended_at IS NOT NULL
                """, (rs, row) -> {
            var item = session(rs);
            String summary = rs.getString("summary");
            item.put("summary", summary == null ? null : json.readTree(summary));
            return item;
        }, owner.id(), id);
        if (items.isEmpty()) throw missing();
        var result = items.get(0);
        result.put("transcript", db.query("""
                SELECT t.id, t.role, t.status, t.turn_seq, CASE WHEN t.status='ABANDONED' THEN NULL ELSE t.turn_text END AS text
                FROM teacher_turns t JOIN teacher_sessions s ON s.id=t.session_id
                WHERE s.user_id=? AND s.id=? AND s.ended_at IS NOT NULL
                  AND ((t.role='LEARNER' AND t.status='ACCEPTED') OR
                       (t.role='TEACHER' AND t.status IN ('PLAYED','ABANDONED')))
                ORDER BY t.turn_seq
                """, (rs, row) -> new TranscriptTurn(rs.getString("id"), rs.getString("role"), rs.getString("status"),
                rs.getString("text"), rs.getInt("turn_seq")), owner.id(), id));
        return noStore(result);
    }

    @GetMapping("/profile")
    ResponseEntity<Map<String, Object>> profile(@AuthenticationPrincipal DictaLabPrincipal owner) {
        return noStore(profile.profile(owner.id()));
    }

    @PutMapping(value = "/profile/goal", consumes = "application/json")
    ResponseEntity<TeacherProfile.GoalEdit> updateGoal(@AuthenticationPrincipal DictaLabPrincipal owner,
                                                      HttpServletRequest http) throws IOException {
        byte[] body = http.getInputStream().readNBytes(MAX_GOAL_REQUEST_BYTES + 1);
        if (body.length > MAX_GOAL_REQUEST_BYTES) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        TeacherProfile.GoalRequest goal;
        try {
            goal = ScenarioJson.read(body, TeacherProfile.GoalRequest.class);
        } catch (RuntimeException invalidGoal) {
            throw invalid();
        }
        return noStore(profile.updateGoal(owner.id(), goal));
    }

    private static Map<String, Object> session(ResultSet rs) throws SQLException {
        var result = new LinkedHashMap<String, Object>();
        result.put("sessionId", rs.getString("id"));
        result.put("mode", rs.getString("mode"));
        result.put("transport", rs.getString("transport"));
        result.put("topic", rs.getString("topic"));
        result.put("skill", rs.getString("skill"));
        result.put("startedAt", rs.getObject("started_at", OffsetDateTime.class).toInstant().toString());
        result.put("endedAt", rs.getObject("ended_at", OffsetDateTime.class).toInstant().toString());
        result.put("closeReason", rs.getString("close_reason"));
        result.put("summaryStatus", rs.getString("summary_status"));
        return result;
    }

    private static OffsetDateTime date(String value, boolean end) {
        if (value == null) return null;
        if (value.length() > 40) throw invalid();
        try {
            if (value.length() == 10) {
                return LocalDate.parse(value).plusDays(end ? 1 : 0).atStartOfDay().atOffset(ZoneOffset.UTC);
            }
            return timestamp(value);
        } catch (RuntimeException invalidDate) {
            throw invalid();
        }
    }

    private static OffsetDateTime timestamp(String value) {
        var parsed = OffsetDateTime.parse(value);
        if (parsed.getYear() < 1 || parsed.getYear() > 9999) throw invalid();
        return parsed;
    }

    private static String literalPattern(String value, int bound) {
        if (value == null) return null;
        if (value.length() > bound || value.codePoints().anyMatch(Character::isISOControl)) throw invalid();
        if (value.isBlank()) return null;
        return "%" + value.strip().toLowerCase(Locale.ROOT).replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Bộ lọc hoặc nội dung yêu cầu không hợp lệ.");
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Không tìm thấy buổi học.");
    }

    private static <T> ResponseEntity<T> noStore(T result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }
}
