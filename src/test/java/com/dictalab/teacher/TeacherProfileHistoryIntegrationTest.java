package com.dictalab.teacher;

import com.dictalab.domain.AppUser;
import com.dictalab.repository.AppUserRepository;
import com.dictalab.security.DictaLabPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "dictalab.teacher.enabled=true")
@AutoConfigureMockMvc
class TeacherProfileHistoryIntegrationTest {
    private static final String API = "/api/v1/teacher";
    private static final OffsetDateTime BASE_TIME = OffsetDateTime.parse("2026-10-04T15:00:00Z");
    @Autowired MockMvc mvc;
    @Autowired AppUserRepository users;
    @Autowired TeacherProfile profiles;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    private AppUser owner;
    private AppUser stranger;

    @BeforeEach
    void users() {
        owner = users.save(new AppUser(id() + "@dictalab.test", "Teacher fixture", "unused", Instant.now()));
        stranger = users.save(new AppUser(id() + "@dictalab.test", "Other fixture", "unused", Instant.now()));
    }

    @Test
    void uiAndVoiceShareOneVersionedGoalAndKeepTheFirstReceipt() throws Exception {
        String initial = id();
        String request = goal("Practice with customers", 0, initial);
        mvc.perform(get(API + "/profile")).andExpect(status().isUnauthorized());
        mvc.perform(get(API + "/profile").with(user(DictaLabPrincipal.from(owner))))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.goalVersion").value(0)).andExpect(jsonPath("$.levels.SPEAKING").value("UNASSESSED"));
        mvc.perform(put(API + "/profile/goal").with(user(DictaLabPrincipal.from(owner))).contentType(APPLICATION_JSON).content(request))
                .andExpect(status().isForbidden());
        mvc.perform(put(API + "/profile/goal").with(user(DictaLabPrincipal.from(owner))).with(csrf())
                        .contentType(APPLICATION_JSON).content(request.replace("}", ",\"level\":\"CONFIDENT\"}")))
                .andExpect(status().isBadRequest());
        putGoal(request, 200);

        String open = session(owner, id(), null, "Interview", null);
        String temporaryRequest = id();
        String temporaryTurn = learner(open, 1, "Let's talk about travel now.", temporaryRequest);
        profiles.updateVoiceGoal(owner.getId(), 1, temporaryRequest, open, temporaryTurn);
        String deniedRequest = id();
        String deniedTurn = learner(open, 2, "Going forward, please don't change my learning goal.", deniedRequest);
        profiles.updateVoiceGoal(owner.getId(), 1, deniedRequest, open, deniedTurn);
        assertThat(profiles.context(owner.getId())).containsEntry("goal", "Practice with customers").containsEntry("goalVersion", 1L);

        String accepted = learner(open, 3, "Từ nay tôi muốn tập phỏng vấn.", id());
        String voiceRequest = db.queryForObject("SELECT input_request FROM teacher_turns WHERE id=?", String.class, accepted);
        profiles.updateVoiceGoal(owner.getId(), 1, voiceRequest, open, accepted);
        profiles.updateVoiceGoal(owner.getId(), 1, voiceRequest, open, accepted);
        assertThat(db.queryForObject("SELECT source_turn_id FROM teacher_goal_requests WHERE user_id=? AND request_id=?",
                String.class, owner.getId(), voiceRequest)).isEqualTo(accepted);
        assertThat(profiles.context(owner.getId())).containsEntry("goal", "tập phỏng vấn").containsEntry("goalVersion", 2L);
        assertThat(profiles.context(stranger.getId())).containsEntry("goal", "").containsEntry("goalVersion", 0L);
        mvc.perform(put(API + "/profile/goal").with(user(DictaLabPrincipal.from(owner))).with(csrf())
                        .contentType(APPLICATION_JSON).content(request))
                .andExpect(status().isOk()).andExpect(jsonPath("$.goal").value("Practice with customers"))
                .andExpect(jsonPath("$.goalVersion").value(1));
        putGoal(goal("Reuse the operation", 0, initial), 409);
        putGoal(goal("A stale edit", 1, id()), 409);
        putGoal(goal("", 2, id()), 200);
        assertThat(profiles.context(owner.getId())).containsEntry("goal", "").containsEntry("goalVersion", 3L);
    }

    @Test
    void concurrentGoalEditorsKeepOneRevision() throws Exception {
        var release = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> concurrentEdit("Daily Life", release));
            var second = workers.submit(() -> concurrentEdit("Travel", release));
            release.countDown();
            assertThat(java.util.List.of(first.get(), second.get())).containsExactlyInAnyOrder(200, 409);
        } finally {
            workers.shutdownNow();
        }
        assertThat(profiles.context(owner.getId())).containsEntry("goalVersion", 1L);
    }

    @Test
    void onlyAnExplicitLearningGoalSurvivesRolePlayAndAdjacentSentences() {
        assertThat(TeacherProfile.requestedGoal("My goal is to approve the budget.", true)).isNull();
        assertThat(TeacherProfile.requestedGoal("From now on I want to practise surgery.", true)).isNull();
        assertThat(TeacherProfile.requestedGoal("From now on I want to buy a train ticket.", false)).isNull();
        assertThat(TeacherProfile.requestedGoal("I'd like to change my learning goal to understanding fast clients. " +
                "Let's start with a call.", true)).isEqualTo("understanding fast clients");
        assertThat(TeacherProfile.requestedGoal("My learning goal is not to change subjects.", true)).isNull();
        assertThat(TeacherProfile.requestedGoal("Great idea! From now on I want to practice interviews.", false))
                .isEqualTo("practice interviews");
    }

    @Test
    void wrongChecksAndVietnameseHelpCannotBecomeConfidentSpeakingOrListening() throws Exception {
        for (int i = 0; i < 2; i++) {
            String context = i == 0 ? "TRAVEL" : "WORK";
            String source = session(owner, id(), BASE_TIME.plusHours(i), context, null);
            String played = turn(source, 1, "TEACHER", "PLAYED", i == 0 ? "Board at three." : "It starts on Wednesday.", "en", null);
            String wrong = check(source, played, "INCORRECT", "Wrong");
            summarize(source, evidence("LISTENING", "CONFIDENT", context, Map.of("checkId", wrong)));
            assertThat(countObservations(source)).isZero();
            String help = i == 0 ? "Em chua hieu." : "Em chưa biết nói thế nào.";
            String other = speaking(3+i, context, context, "CONFIDENT", help, null, false);
            summarize(other, speakingObservation(other, context, "CONFIDENT", help, ""));
            assertThat(countObservations(other)).isZero();
        }
        expectLevel("LISTENING", "UNASSESSED", 0);
        expectLevel("SPEAKING", "UNASSESSED", 0);
    }

    @Test
    void legacyNotesStayInHistoryAndCannotLeakIntoSubsequentGroundedPrompts() {
        putProfileWithLegacyNotes();
        assertThat(profiles.context(owner.getId())).containsEntry("weakness", "old unsupported advice");
        assertThat(profiles.promptContext(owner.getId()).get("weakness")).isNull();
        String fresh = session(owner, id(), BASE_TIME.plusHours(1), "Travel", null);
        db.update("UPDATE teacher_sessions SET summary=? WHERE id=?", "{\"evidenceVersion\":1}", fresh);
        profiles.applySummary(owner.getId(), fresh, json.createObjectNode(), new TeacherProfile.ReviewNotes(
                null, null, null, "Confirm the flight date."));
        assertThat(profiles.promptContext(owner.getId())).containsEntry("nextFocus", "Confirm the flight date.")
                .containsEntry("weakness", null);

        String later = session(owner, id(), BASE_TIME.plusHours(2), "Travel", null);
        db.update("UPDATE teacher_sessions SET summary=? WHERE id=?", "{\"evidenceVersion\":1}", later);
        profiles.applySummary(owner.getId(), later, json.createObjectNode(), new TeacherProfile.ReviewNotes(
                "You confirmed the time.", null, null, null));
        assertThat(profiles.promptContext(owner.getId())).containsEntry("nextFocus", "Confirm the flight date.")
                .containsEntry("strength", "You confirmed the time.").containsEntry("weakness", null);
    }

    @Test
    void historicalUnverifiedObservationCannotSupportANewLevelChange() throws Exception {
        String legacy = speaking(1, "Travel", "TRAVEL", "DEVELOPING", "I booked the train early.", null, true);
        db.update("UPDATE teacher_sessions SET summary=? WHERE id=?", "{}", legacy);
        speaking(2, "Work", "WORK", "DEVELOPING", "I explained the delay clearly.", null, true);
        expectLevel("SPEAKING", "UNASSESSED", 0);
        speaking(3, "Interview", "JOB_INTERVIEW", "DEVELOPING", "I managed a small team.", null, true);
        expectLevel("SPEAKING", "DEVELOPING", 1);
    }

    private void putProfileWithLegacyNotes() {
        String old = session(owner, id(), BASE_TIME, "Travel", null);
        db.update("UPDATE teacher_sessions SET summary='{}' WHERE id=?", old);
        db.update("INSERT INTO teacher_profiles(user_id,weakness,last_observation_session,last_observation_at) VALUES (?,?,?,?)",
                owner.getId(), "old unsupported advice", old, BASE_TIME);
    }

    @Test
    void requiresDistinctContextsAndCurrentEvidenceAndHandlesLateSummariesOnce() throws Exception {
        String cafe = speaking(1, "Cafe", "DAILY_LIFE", "DEVELOPING",
                "I order coffee every morning.", "Earlier focus", false);
        String renamed = speaking(2, "Another label for the cafe", "DAILY_LIFE", "DEVELOPING",
                "I would like a small cappuccino.", "Latest cafe focus", true);
        summarize(cafe, speakingObservation(cafe, "DAILY_LIFE", "DEVELOPING", "I order coffee every morning.", "Earlier focus"));
        assertThat(profiles.context(owner.getId())).containsEntry("nextFocus", "Latest cafe focus");
        expectLevel("SPEAKING", "UNASSESSED", 0);

        String interview = speaking(3, "Interview", "JOB_INTERVIEW", "DEVELOPING",
                "I can explain why I changed careers.", "Prepare a short example", false);
        var correct = speakingObservation(interview, "JOB_INTERVIEW", "DEVELOPING",
                "I can explain why I changed careers.", "Prepare a short example");
        profiles.applySummary(stranger.getId(), interview, correct, null);
        expectLevel("SPEAKING", "UNASSESSED", 0);
        summarize(interview, correct);
        summarize(interview, correct);
        expectLevel("SPEAKING", "DEVELOPING", 1);
        mvc.perform(get(API + "/profile").with(user(DictaLabPrincipal.from(owner))))
                .andExpect(jsonPath("$.levelHistory[0].previousLevel").value("UNASSESSED"))
                .andExpect(jsonPath("$.levelHistory[0].evidence[0].sessionId").value(interview))
                .andExpect(jsonPath("$.levelHistory[0].evidence[1].sessionId").value(renamed));

        speaking(4, "Ticket office", "TRAVEL", "INDEPENDENT", "Could I change this for an earlier train?", "Ask about changes", true);
        speaking(5, "Meeting", "WORK", "BEGINNER", "I work on the morning shift.", "Share work details", true);
        String errands = speaking(6, "Errands", "DAILY_LIFE", "INDEPENDENT", "Could you tell me where the nearest pharmacy is?", "Ask for directions", true);
        expectLevel("SPEAKING", "DEVELOPING", 1);
        String interviewAgain = speaking(7, "Job interview", "JOB_INTERVIEW", "INDEPENDENT",
                "I worked through disagreements to deliver the project.", "Explain the team outcome", true);
        expectLevel("SPEAKING", "INDEPENDENT", 2);
        mvc.perform(get(API + "/profile").with(user(DictaLabPrincipal.from(owner))))
                .andExpect(jsonPath("$.levelHistory[0].evidence[0].sessionId").value(interviewAgain))
                .andExpect(jsonPath("$.levelHistory[0].evidence[1].sessionId").value(errands));

        db.update("DELETE FROM app_users WHERE id=?", owner.getId());
        summarize(interview, correct);
        for (String table : java.util.List.of("teacher_profiles", "teacher_sessions", "teacher_goal_requests",
                "teacher_skill_observations", "teacher_level_history")) {
            assertThat(db.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE user_id=?", Integer.class, owner.getId())).isZero();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"FOUNDATION", "SPEAKING"})
    void productiveEvidenceRejectsAReasonThatOnlyDescribesTheLearnersLanguageChoice(String skill) throws Exception {
        String session = session(owner, id(), BASE_TIME, "Introducing yourself", null);
        String quote = "Can you explain the word order?";
        String turn = learner(session, 1, quote + " Em chưa hiểu câu này.", id());
        summarize(session, evidence(skill, "BEGINNER", "DAILY_LIFE", Map.of("turnId", turn, "quote", quote,
                "reason", "Người học sử dụng tiếng Việt để yêu cầu giải thích cấu trúc câu.")));
        assertThat(countObservations(session)).isZero();
        expectLevel(skill, "UNASSESSED", 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"FOUNDATION", "SPEAKING"})
    void productiveEvidenceAcceptsASpecificFeatureQuotedFromABilingualTurn(String skill) {
        String session = session(owner, id(), BASE_TIME, "Interview", null);
        String quote = "I led a team last year";
        String turn = learner(session, 1, quote + ". Câu này có tự nhiên không?", id());
        summarize(session, evidence(skill, "DEVELOPING", "JOB_INTERVIEW", Map.of("turnId", turn, "quote", quote,
                "reason", "The simple past in ‘" + quote + "’ places the experience in time.")));
        assertThat(countObservations(session)).isEqualTo(1);
    }

    @Test
    void listeningUsesAGradedCheckOrVerifiableResponseAndSkipsUnheardEvidence() throws Exception {
        String shop = session(owner, id(), BASE_TIME, "Shop", null);
        String heard = turn(shop, 1, "TEACHER", "PLAYED", "The grocer closes at half past four.", "en", null);
        String skip = check(shop, heard, "SKIPPED", null);
        summarize(shop, evidence("LISTENING", "DEVELOPING", "DAILY_LIFE", Map.of("checkId", skip)));
        expectLevel("LISTENING", "UNASSESSED", 0);
        assertThat(countObservations(shop)).isZero();

        String flight = session(owner, id(), BASE_TIME.plusHours(1), "Flight", null);
        String plane = turn(flight, 1, "TEACHER", "PLAYED", "The connection leaves from gate twenty.", "en", null);
        String grade = check(flight, plane, "CORRECT", "20");
        summarize(flight, evidence("LISTENING", "DEVELOPING", "TRAVEL", Map.of("checkId", grade)));
        expectLevel("LISTENING", "UNASSESSED", 0);
        assertThat(countObservations(flight)).isEqualTo(1);

        String retry = session(owner, id(), BASE_TIME.plusHours(2), "Team check-in", null);
        String unfinished = turn(retry, 1, "TEACHER", "ABANDONED", "The call begins at seven.", "en", null);
        String response = learner(retry, 2, "I heard that it starts at seven.", id());
        summarize(retry, evidence("LISTENING", "DEVELOPING", "WORK",
                Map.of("turnId", response, "sourceTurnId", unfinished, "quote", "starts at seven")));
        assertThat(countObservations(retry)).isZero();

        String work = session(owner, id(), BASE_TIME.plusHours(3), "Weekly meeting", null);
        String played = turn(work, 1, "TEACHER", "PLAYED", "The weekly meeting has moved to Wednesday.", "en", null);
        String reply = learner(work, 2, "I will send the report on Wednesday.", id());
        summarize(work, evidence("LISTENING", "DEVELOPING", "WORK",
                Map.of("turnId", reply, "sourceTurnId", played, "quote", "the report on Wednesday")));
        expectLevel("LISTENING", "DEVELOPING", 1);
    }

    @Test
    void closedHistoryFiltersBeforePaginationAndHidesUnplayedSpeech() throws Exception {
        String first = session(owner, "60000000-0000-4000-8000-000000000001", BASE_TIME, "Writer's note", "SPEAKING");
        String second = session(owner, "10000000-0000-4000-8000-000000000001", BASE_TIME, "Invoice follow-up", "LISTENING");
        String outsideDate = session(owner, id(), BASE_TIME.minusDays(1), "Invoice", "LISTENING");
        String otherUser = session(stranger, id(), BASE_TIME.plusHours(1), "Invoice follow-up", "LISTENING");
        String open = session(owner, id(), null, "Invoice follow-up", "LISTENING");
        learner(open, 1, "Invoice 50%_!", id());
        learner(outsideDate, 1, "Invoice 50%_!", id());
        learner(otherUser, 1, "Invoice 50%_!", id());
        turn(second, 1, "TEACHER", "PLAYED", "What should we invoice?", "en", null);
        learner(second, 2, "Invoice 50%_! Keep ticket 41.", id());
        turn(second, 3, "TEACHER", "ABANDONED", "This draft was never delivered.", "en", null);
        db.update("UPDATE teacher_sessions SET summary=? WHERE id=?", json.writeValueAsString(
                Map.of("strengths", java.util.List.of("Asked for a \"confirmation note\"."))), second);
        summarize(second, json.createObjectNode());

        var firstPage = mvc.perform(get(API + "/sessions").param("from", "2026-10-04").param("to", "2026-10-04")
                        .param("limit", "1").with(user(DictaLabPrincipal.from(owner))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].sessionId").value(first)).andReturn();
        String cursor = json.readTree(firstPage.getResponse().getContentAsByteArray()).path("nextCursor").asText();
        session(owner, id(), BASE_TIME.plusHours(2), "New class", null);
        mvc.perform(get(API + "/sessions").param("cursor", cursor).param("limit", "1").with(user(DictaLabPrincipal.from(owner))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].sessionId").value(second));
        mvc.perform(get(API + "/sessions").param("topic", "invoice").param("skill", "LISTENING").param("from", "2026-10-04")
                        .param("q", "50%_!").param("limit", "1").with(user(DictaLabPrincipal.from(owner))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].sessionId").value(second)).andExpect(jsonPath("$.nextCursor").isEmpty());
        mvc.perform(get(API + "/sessions").param("q", "\"confirmation note\"").with(user(DictaLabPrincipal.from(owner))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].sessionId").value(second));
        mvc.perform(get(API + "/sessions").param("q", "never delivered").with(user(DictaLabPrincipal.from(owner))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get(API + "/sessions").param("q", "%_!").param("skill", "SPEAKING").with(user(DictaLabPrincipal.from(owner))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get(API + "/sessions/" + second).with(user(DictaLabPrincipal.from(owner))))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.summary.strengths[0]").value("Asked for a \"confirmation note\"."))
                .andExpect(jsonPath("$.transcript[0].sequence").value(1))
                .andExpect(jsonPath("$.transcript[1].text").value("Invoice 50%_! Keep ticket 41."))
                .andExpect(jsonPath("$.transcript[2].status").value("ABANDONED"))
                .andExpect(jsonPath("$.transcript[2].text").isEmpty());
        mvc.perform(get(API + "/sessions/" + open).with(user(DictaLabPrincipal.from(owner)))).andExpect(status().isNotFound());
        mvc.perform(get(API + "/sessions/" + otherUser).with(user(DictaLabPrincipal.from(owner)))).andExpect(status().isNotFound());
        mvc.perform(get(API + "/sessions").param("cursor", "invalid").with(user(DictaLabPrincipal.from(owner)))).andExpect(status().isBadRequest());
    }

    private String session(AppUser user, String id, OffsetDateTime end, String topic, String skill) {
        db.update("""
                INSERT INTO teacher_sessions (id,user_id,start_request,start_fingerprint,mode,topic,skill,phase,
                    started_at,ended_at,close_reason,summary_status)
                VALUES (?,?,?,?,'TEACHER',?,?,?,?,?,?,?)
                """, id, user.getId(), id(), "0".repeat(64), topic, skill, end == null ? "LEARNER_READY" : "CLOSED",
                end == null ? OffsetDateTime.now() : end.minusMinutes(5), end, end == null ? null : "USER_END",
                end == null ? "PENDING" : "READY");
        return id;
    }

    private String learner(String session, int sequence, String text, String requestId) {
        return turn(session, sequence, "LEARNER", "ACCEPTED", text, null, requestId);
    }

    private String turn(String session, int sequence, String role, String state, String text, String language, String requestId) {
        String turn = id();
        db.update("""
                INSERT INTO teacher_turns (id,session_id,turn_seq,role,status,turn_text,language,input_request)
                VALUES (?,?,?,?,?,?,?,?)
                """, turn, session, sequence, role, state, text, language, requestId);
        return turn;
    }

    private String check(String session, String source, String status, String answer) {
        String check = id();
        db.update("INSERT INTO teacher_checks (id,session_id,source_turn,status,private_payload,answer) VALUES (?,?,?,?,'{}',?)",
                check, session, source, status, answer);
        return check;
    }

    private String speaking(int hours, String topic, String context, String level, String spoken, String focus, boolean apply) {
        String session = session(owner, id(), BASE_TIME.plusHours(hours), topic, null);
        learner(session, 1, spoken, id());
        if (apply) summarize(session, speakingObservation(session, context, level, spoken, focus));
        return session;
    }

    private tools.jackson.databind.JsonNode speakingObservation(String session, String context, String level, String spoken, String focus) {
        String turnId = db.queryForObject("SELECT id FROM teacher_turns WHERE session_id=?", String.class, session);
        return evidence("SPEAKING", level, context, Map.of("turnId", turnId, "quote", spoken,
                "reason", "Practiced forming a complete sentence: " + spoken)).put("nextFocus", focus);
    }

    private tools.jackson.databind.node.ObjectNode evidence(String skill, String level, String context, Map<String, String> fields) {
        var observation = json.createObjectNode();
        var item = observation.putArray("skills").addObject()
                .put("skill", skill).put("level", level).put("context", context).put("reason", "Evidence from this turn.");
        fields.forEach(item::put);
        return observation;
    }

    private void summarize(String session, tools.jackson.databind.JsonNode observation) {
        String focus = observation.path("nextFocus").asText("");
        var saved = db.queryForList("SELECT summary FROM teacher_sessions WHERE id=?", String.class, session);
        if (!saved.isEmpty()) {
            var grounded = saved.get(0) == null ? json.createObjectNode()
                    : (tools.jackson.databind.node.ObjectNode) json.readTree(saved.get(0));
            db.update("UPDATE teacher_sessions SET summary=? WHERE id=?", grounded.put("evidenceVersion", 1).toString(), session);
        }
        profiles.applySummary(owner.getId(), session, observation, focus.isBlank() ? null :
                new TeacherProfile.ReviewNotes(null, null, null, focus));
    }

    private int countObservations(String session) {
        return db.queryForObject("SELECT COUNT(*) FROM teacher_skill_observations WHERE session_id=?", Integer.class, session);
    }

    private void expectLevel(String skill, String level, int entries) throws Exception {
        mvc.perform(get(API + "/profile").with(user(DictaLabPrincipal.from(owner))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.levels." + skill).value(level))
                .andExpect(jsonPath("$.levelHistory.length()").value(entries));
    }

    private String goal(String goal, long version, String requestId) {
        return json.writeValueAsString(new TeacherProfile.GoalRequest(goal, version, requestId));
    }

    private void putGoal(String body, int statusCode) throws Exception {
        mvc.perform(put(API + "/profile/goal").with(user(DictaLabPrincipal.from(owner))).with(csrf())
                        .contentType(APPLICATION_JSON).content(body)).andExpect(status().is(statusCode));
    }

    private int concurrentEdit(String goal, CountDownLatch release) throws Exception {
        release.await();
        return mvc.perform(put(API + "/profile/goal").with(user(DictaLabPrincipal.from(owner))).with(csrf())
                        .contentType(APPLICATION_JSON).content(goal(goal, 0, id())))
                .andReturn().getResponse().getStatus();
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
