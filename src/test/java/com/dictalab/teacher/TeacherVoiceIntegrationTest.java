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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"dictalab.teacher.enabled=true", "dictalab.teacher.live-enabled=true"})
@AutoConfigureMockMvc
class TeacherVoiceIntegrationTest {
    private static final String PATH = "/api/v1/teacher/sessions";
    private static final String SOURCE = "Meet me inside the library at nine.";
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired AppUserRepository users;
    @Autowired TeacherSessions sessions;
    @MockitoBean TeacherAi ai;
    private AppUser owner;
    private AppUser stranger;

    @BeforeEach void fixture() {
        owner = users.save(new AppUser(id() + "@teacher.test", "Voice fixture", "unused", Instant.now()));
        stranger = users.save(new AppUser(id() + "@teacher.test", "Other voice fixture", "unused", Instant.now()));
        when(ai.transcribe(eq(owner.getId()), any())).thenReturn("Where should I wait?");
        when(ai.speak(eq(owner.getId()), anyString(), anyString(), nullable(String.class))).thenReturn(wav());
    }

    @Test void liveFreeStreamsAudioPrivatelyAndWaitsForPlaybackBeforeTakingAnotherTurn() throws Exception {
        String req = id();
        var started = request(PATH, Map.of("requestId", req, "mode", "FREE", "transport", "LIVE", "topic", "Travel"), 200);
        String base = PATH + "/" + as(started, "sessionId");
        assertThat(as(started, "phase")).isEqualTo("SPEECH_READY");
        request(PATH, Map.of("requestId", req, "mode", "FREE", "topic", "Travel"), 409);
        request(PATH, Map.of("requestId", id(), "mode", "TEACHER", "transport", "LIVE"), 400);
        mvc.perform(post(base + "/live").with(user(DictaLabPrincipal.from(stranger))).with(csrf())
                .contentType("audio/wav").header("X-Request-Id", id())).andExpect(status().isNotFound());
        mvc.perform(post(base + "/live").with(user(DictaLabPrincipal.from(owner)))
                .contentType("audio/wav").header("X-Request-Id", id())).andExpect(status().isForbidden());

        String pcm = Base64.getEncoder().encodeToString(new byte[4_800]);
        String audio = json.createObjectNode().put("audio", pcm).toString();
        when(ai.openLive(eq(owner.getId()), anyMap())).thenReturn(liveBody(audio,
                "{\"learnerText\":\"\",\"spokenText\":\"Welcome to the station!\"}"), liveBody(audio,
                "{\"learnerText\":\"When does the train leave?\",\"spokenText\":\"Try platform nine.\"}"));
        var opener = stream(base, id(), new byte[0]);
        assertThat(opener).contains(audio, "\"phase\":\"PLAYING\"").doesNotContain("Welcome to the station!");
        mvc.perform(liveRequest(base, id(), wav())).andExpect(status().isConflict());
        var firstTurn = as(started, "turnId");
        var firstAck = request(base + "/turns/" + firstTurn + "/played", Map.of("replayAvailable", false), 200);
        assertThat(as(firstAck, "phase")).isEqualTo("LEARNER");

        String input = id();
        var nativeReply = stream(base, input, wav());
        assertThat(nativeReply).contains(audio).doesNotContain("When does the train leave?", "Try platform nine.");
        String lastTurn = as(json.readTree(nativeReply.lines().toList().get(1)).path("state"), "turnId");
        request(base + "/turns/" + lastTurn + "/played", Map.of("replayAvailable", false), 200);
        mvc.perform(liveRequest(base, input, wav())).andExpect(status().isConflict());
        verify(ai, times(2)).openLive(eq(owner.getId()), anyMap());
        verify(ai, never()).reply(anyLong(), anyBoolean(), anyMap());
        verify(ai, never()).transcribe(anyLong(), any());
        verify(ai, never()).speak(anyLong(), anyString(), anyString(), any());
        assertThat(db.queryForList("SELECT turn_text FROM teacher_turns WHERE session_id=? ORDER BY turn_seq",
                String.class, as(started, "sessionId"))).containsExactly(
                "Welcome to the station!", "When does the train leave?", "Try platform nine.");
    }

    @Test void failedLiveTurnReturnsToLearnerWithoutReplayingProvider() throws Exception {
        var started = request(PATH, Map.of("requestId", id(), "mode", "FREE", "transport", "LIVE"), 200);
        String base = PATH + "/" + as(started, "sessionId");
        when(ai.openLive(eq(owner.getId()), anyMap())).thenReturn(liveBody("{\"error\":\"timeout\"}"));
        assertThat(stream(base, id(), new byte[0])).contains("\"error\":true").doesNotContain("\"state\"");
        mvc.perform(get(base + "/state").with(user(DictaLabPrincipal.from(owner))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.phase").value("LEARNER"));
        verify(ai).openLive(eq(owner.getId()), anyMap());
    }

    private static ByteArrayInputStream liveBody(String... frames) {
        return new ByteArrayInputStream((String.join("\n", frames) + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder liveRequest(String base, String req, byte[] wav) {
        return post(base + "/live").with(user(DictaLabPrincipal.from(owner))).with(csrf())
                .contentType("audio/wav").header("X-Request-Id", req).content(wav);
    }

    private String stream(String base, String req, byte[] wav) throws Exception {
        var running = mvc.perform(liveRequest(base, req, wav))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted()).andReturn();
        return mvc.perform(asyncDispatch(running)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse().getContentAsString();
    }

    @Test void exactPlayedTurnOpensPrivateCheckAndMcqIsIdempotent() throws Exception {
        var opener = json.readTree("""
                {"spokenText":"What are you doing today?","language":"en"}
                """);
        when(ai.reply(eq(owner.getId()), eq(true), anyMap())).thenReturn(opener, check("MCQ"));
        var start = start("TEACHER");
        String session = as(start, "sessionId");
        String first = as(start, "turnId");
        byte[] wav = wav();
        var base = PATH + "/" + session;
        mvc.perform(get(base)).andExpect(status().isUnauthorized());
        mvc.perform(get(base).with(user(DictaLabPrincipal.from(owner)))).andExpect(status().isNotFound());
        mvc.perform(get(base + "/state").with(user(DictaLabPrincipal.from(stranger)))).andExpect(status().isNotFound());
        request(base + "/turns/" + first + "/played", Map.of("replayAvailable", true), 409);
        var early = post(base + "/turns").with(user(DictaLabPrincipal.from(owner))).with(csrf())
                .contentType("audio/wav").header("X-Request-Id", id()).content(wav);
        mvc.perform(early).andExpect(status().isConflict());
        verify(ai, never()).transcribe(anyLong(), any());
        speech(base, first);
        request(base + "/turns/" + first + "/played", Map.of("replayAvailable", true), 200);

        String request = id();
        var reply = upload(base, request, wav);
        assertThat(as(reply, "phase")).isEqualTo("SPEECH_READY");
        assertThat(reply.toString()).doesNotContain(SOURCE, "sourceQuote", "correctId", "answerVi");
        assertThat(as(upload(base, request, wav), "turnId")).isEqualTo(as(reply, "turnId"));
        verify(ai, times(1)).transcribe(eq(owner.getId()), any());

        String outgoing = as(reply, "turnId");
        speech(base, outgoing);
        var check = request(base + "/turns/" + outgoing + "/played", Map.of("replayAvailable", true), 200);
        assertThat(as(check, "phase")).isEqualTo("CHECK");
        assertThat(check.toString()).contains("Hẹn gặp ở đâu").doesNotContain(SOURCE, "correctId", "answerVi");
        mvc.perform(early).andExpect(status().isConflict());
        String resolve = base + "/checks/" + check.path("check").path("id").asText() + "/resolve";
        var decision = Map.of("requestId", id(), "action", "SUBMIT", "choiceId", "1");
        var answered = request(resolve, decision, 200);
        assertThat(as(answered, "phase")).isEqualTo("LEARNER");
        assertThat(answered.path("feedback").path("outcome").asText()).isEqualTo("CORRECT");
        assertThat(request(resolve, decision, 200).path("feedback").path("outcome").asText()).isEqualTo("CORRECT");
        request(resolve, Map.of("requestId", id(), "action", "SKIP"), 409);
        verify(ai, never()).grade(anyLong(), any(), anyString());
        request(base + "/end", null, 200);
        request(base + "/end", null, 200);
        mvc.perform(get(base).with(user(DictaLabPrincipal.from(owner)))).andExpect(status().isOk())
                .andExpect(jsonPath("$.transcript[2].text").value(SOURCE));
    }

    @Test void shortAnswerAndEndRaceKeepOneUngradedOutcome() throws Exception {
        when(ai.reply(eq(owner.getId()), eq(true), anyMap()))
                .thenReturn(json.readTree("""
                        {"spokenText":"What are you doing today?","language":"en"}
                        """), check("SHORT"));
        var start = start("TEACHER");
        String session = as(start, "sessionId");
        String base = PATH + "/" + session;
        play(base, as(start, "turnId"));
        var reply = upload(base, id(), wav());
        var active = play(base, as(reply, "turnId"));
        String check = active.path("check").path("id").asText();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(ai.grade(eq(owner.getId()), any(), eq("Thư viện"))).thenAnswer(call -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("fixture timeout");
            return json.readTree("""
                    {"matches":["MATCHED","MISSING"],"explanationVi":"Đúng địa điểm, nhưng thiếu thời gian."}
                    """);
        });
        var pool = Executors.newSingleThreadExecutor();
        try {
            UUID request = UUID.randomUUID();
            var thread = pool.submit(() -> sessions.resolve(owner.getId(), session, check, request, "SUBMIT", null, "Thư viện"));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(sessions.resolve(owner.getId(), session, check, request, "SUBMIT", null, "Thư viện").phase()).isEqualTo("GRADING");
            assertThat(sessions.end(owner.getId(), session).phase()).isEqualTo("CLOSED");
            release.countDown();
            assertThat(thread.get(5, TimeUnit.SECONDS).phase()).isEqualTo("CLOSED");
            assertThat(db.queryForObject("SELECT status FROM teacher_checks WHERE id=?", String.class, check)).isEqualTo("UNGRADED");
            verify(ai, times(1)).grade(eq(owner.getId()), any(), anyString());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test void shortAnswerAutoResumesAndSummaryCountsOnlyTheFinalDecision() throws Exception {
        var draft = check("SHORT");
        when(ai.reply(eq(owner.getId()), eq(true), anyMap())).thenReturn(
                json.readTree("""
                        {"spokenText":"Where are you going today?","language":"en"}
                        """), draft);
        when(ai.grade(eq(owner.getId()), any(), eq("Ở thư viện"))).thenReturn(json.readTree("""
                {"matches":["MATCHED","MISSING"],"answerVi":"Nhà hàng lúc 10 giờ","explanationVi":"Đúng địa điểm, còn thiếu giờ hẹn."}
                """));
        var start = request(PATH, Map.of("requestId", id(), "mode", "TEACHER"), 200);
        String session = as(start, "sessionId");
        String base = PATH + "/" + session;
        play(base, as(start, "turnId"));
        var outgoing = upload(base, id(), wav());
        var active = play(base, as(outgoing, "turnId"));
        String check = active.path("check").path("id").asText();
        when(ai.summarize(eq(owner.getId()), anyMap())).thenReturn(json.valueToTree(Map.of(
                "strengths", java.util.List.of("Khen không có bằng chứng"), "improvements", java.util.List.of(),
                "knowledge", java.util.List.of(), "nextFocus", Map.of("checkId", check),
                "topic", Map.of("turnId", as(outgoing, "turnId"), "quote", SOURCE, "text", "Hẹn gặp"))));
        var result = request(base + "/checks/" + check + "/resolve",
                Map.of("requestId", id(), "action", "SUBMIT", "answerVi", "Ở thư viện"), 200);
        assertThat(as(result, "phase")).isEqualTo("LEARNER");
        assertThat(result.path("feedback").path("outcome").asText()).isEqualTo("PARTIAL");
        assertThat(result.path("feedback").path("answerVi").asText()).isEqualTo("Thư viện lúc 9 giờ");
        request(base + "/end", null, 200);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(8)).untilAsserted(() -> {
            sessions.recover();
            mvc.perform(get(base).with(user(DictaLabPrincipal.from(owner)))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.summaryStatus").value("READY"))
                    .andExpect(jsonPath("$.topic").value("Hẹn gặp"))
                    .andExpect(jsonPath("$.summary.strengths").isEmpty())
                    .andExpect(jsonPath("$.summary.nextFocus").isNotEmpty())
                    .andExpect(jsonPath("$.summary.listening.partial").value(1))
                    .andExpect(jsonPath("$.summary.listening.incorrect").value(0));
        });
        verify(ai, times(1)).grade(anyLong(), any(), anyString());
        verify(ai).summarize(eq(owner.getId()), argThat(context ->
                java.util.List.of(Map.of("checkId", check, "sourceTurnId", as(outgoing, "turnId"),
                        "outcome", "PARTIAL", "question", active.path("check").path("question").asText(),
                        "sourceQuote", SOURCE, "explanationVi", "Đúng địa điểm, còn thiếu giờ hẹn."))
                        .equals(context.get("submittedChecks"))));
    }

    @Test void quizAlreadyReadAloudDoesNotOpenAfterPlayback() throws Exception {
        var draft = (tools.jackson.databind.node.ObjectNode) check("SHORT");
        draft.put("spokenText", SOURCE + " " + draft.path("check").path("question").asText());
        when(ai.reply(eq(owner.getId()), eq(true), anyMap())).thenReturn(draft);
        var start = start("TEACHER");
        var base = PATH + "/" + as(start, "sessionId");
        play(base, as(start, "turnId"));
        var reply = upload(base, id(), wav());
        var state = play(base, as(reply, "turnId"));
        assertThat(as(state, "phase")).isEqualTo("LEARNER");
        assertThat(state.path("check").isNull()).isTrue();
        request(base + "/end", null, 200);
    }

    @Test void freeSuppressesChecksAndReaperNeverRestoresAClosedSession() throws Exception {
        when(ai.reply(eq(owner.getId()), eq(false), anyMap())).thenReturn(check("SHORT"));
        var opening = start("FREE");
        String session = as(opening, "sessionId");
        String base = PATH + "/" + session;
        var played = play(base, as(opening, "turnId"));
        assertThat(as(played, "phase")).isEqualTo("LEARNER");
        var reply = upload(base, id(), wav());
        assertThat(play(base, as(reply, "turnId")).path("check").isNull()).isTrue();
        db.update("UPDATE teacher_sessions SET last_seen=? WHERE id=?", java.sql.Timestamp.from(Instant.now().minusSeconds(180)), session);
        sessions.recover();
        assertThat(sessions.state(owner.getId(), session).phase()).isEqualTo("CLOSED");
        assertThat(as(start("FREE"), "sessionId")).isNotEqualTo(session);
    }

    @Test void audioAndCsrfValidationPrecedeProviderCalls() throws Exception {
        mvc.perform(post(PATH).with(user(DictaLabPrincipal.from(owner))).contentType("application/json")
                .content("""
                        {"mode":"FREE"}
                        """)).andExpect(status().isForbidden());
        byte[] broken = wav();
        broken[24] = 0;
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> TeacherController.validateWav(broken));
        verifyNoInteractions(ai);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEACHER", "FREE"})
    void selectedSpeechVoiceRespectsOwnershipAndDoesNotConsumeATurnOnInvalidInput(String mode) throws Exception {
        when(ai.reply(eq(owner.getId()), eq("TEACHER".equals(mode)), anyMap())).thenReturn(
                json.valueToTree(Map.of("spokenText", SOURCE, "language", "en")));
        var opening = start(mode);
        var base = PATH + "/" + as(opening, "sessionId");
        var speech = base + "/turns/" + as(opening, "turnId") + "/speech";
        mvc.perform(post(speech).queryParam("voice", "gemma").with(user(DictaLabPrincipal.from(stranger))).with(csrf()))
                .andExpect(status().isNotFound());
        mvc.perform(post(speech).queryParam("voice", "gemma").with(user(DictaLabPrincipal.from(owner))))
                .andExpect(status().isForbidden());
        mvc.perform(post(speech).queryParam("voice", "unknown").with(user(DictaLabPrincipal.from(owner))).with(csrf()))
                .andExpect(status().isBadRequest());
        verify(ai, never()).speak(anyLong(), anyString(), anyString(), nullable(String.class));
        assertThat(sessions.state(owner.getId(), as(opening, "sessionId")).phase()).isEqualTo("SPEECH_READY");

        mvc.perform(post(speech).queryParam("voice", "gemma").with(user(DictaLabPrincipal.from(owner))).with(csrf()))
                .andExpect(status().isOk()).andExpect(content().bytes(wav())).andExpect(header().string("Cache-Control", "no-store"));
        verify(ai).speak(owner.getId(), SOURCE, "en", "gemma");
    }

    private JsonNode check(String kind) {
        return json.valueToTree(Map.of("spokenText", SOURCE, "language", "en", "check", Map.of(
                "kind", kind, "sourceQuote", SOURCE, "question", "Hẹn gặp ở đâu, và khi nào?",
                "options", new String[]{"Thư viện lúc 9 giờ", "Nhà hàng lúc 10 giờ"}, "correctId", "1",
                "answerVi", "Thư viện lúc 9 giờ", "explanationVi", "Lời hẹn nêu cả địa điểm và giờ.",
                "facts", java.util.List.of(
                        Map.of("kind", "DETAIL", "questionQuote", "ở đâu", "sourceQuote", "the library", "answerVi", "thư viện"),
                        Map.of("kind", "TIME", "questionQuote", "khi nào", "sourceQuote", "at nine", "answerVi", "9 giờ")))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrong-key", "duplicate", "missing-evidence", "unanswerable", "copied-transcript", "negated-time"})
    void rejectsCheckThatDoesNotTestOneAnswerGroundedInWhatWasHeard(String defect) throws Exception {
        var draft = (tools.jackson.databind.node.ObjectNode) check("MCQ");
        var quiz = (tools.jackson.databind.node.ObjectNode) draft.path("check");
        var place = (tools.jackson.databind.node.ObjectNode) quiz.path("facts").get(0);
        switch (defect) {
            case "wrong-key" -> quiz.put("correctId", "2");
            case "duplicate" -> quiz.putArray("options").add("Thư viện lúc 9 giờ").add("9h tại thư viện");
            case "missing-evidence" -> place.put("sourceQuote", "the train station");
            case "unanswerable" -> {
                quiz.put("question", "Ai sẽ mang vé đến, và khi nào?");
                place.put("questionQuote", "Ai sẽ mang vé đến");
            }
            case "copied-transcript" -> quiz.putArray("options").add("Thư viện lúc 9 giờ").add("Meet me inside the library");
            case "negated-time" -> {
                draft.put("spokenText", "Meet me inside the library at nine, not ten.");
                quiz.put("sourceQuote", draft.path("spokenText").asText()).put("answerVi", "Thư viện lúc 10 giờ");
                quiz.putArray("options").add("Thư viện lúc 10 giờ").add("Thư viện lúc 9 giờ");
                ((tools.jackson.databind.node.ObjectNode) quiz.path("facts").get(1)).put("sourceQuote", "ten").put("answerVi", "10 giờ");
            }
            default -> throw new AssertionError(defect);
        }
        assertThat(as(playReply(draft), "phase")).isEqualTo("LEARNER");
    }

    @Test void acceptsEverydayReasonWithoutAnEnglishVietnameseVocabularyList() throws Exception {
        JsonNode reply = json.readTree("""
                {"spokenText":"I took an umbrella because rain was forecast. Did you bring one?","language":"en",
                 "check":{"kind":"MCQ","sourceQuote":"I took an umbrella because rain was forecast.",
                   "question":"Vì sao người nói mang ô?","options":["Vì dự báo có mưa","Vì trời nắng quá"],"correctId":"1",
                   "answerVi":"Vì dự báo có mưa","explanationVi":"Người nói nhắc dự báo có mưa.",
                   "facts":[{"kind":"DETAIL","questionQuote":"Vì sao","sourceQuote":"rain was forecast","answerVi":"dự báo có mưa"}]}}
                """);
        var played = playReply(reply);
        assertThat(as(played, "phase")).isEqualTo("CHECK");
        assertThat(played.toString()).doesNotContain("sourceQuote", "questionQuote", "answerVi", "correctId", "facts");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Ca đêm là gì?", "Could you explain night shift?", "I work the night shift."})
    void cardRequiresLanguageRequestAndMatchingSpokenTerm(String learner) throws Exception {
        when(ai.transcribe(eq(owner.getId()), any())).thenReturn(learner);
        JsonNode candidate = json.valueToTree(Map.of("spokenText", "Night shift nghĩa là ca đêm.", "language", "vi",
                "card", Map.of("term", "night shift", "meaningVi", "ca đêm", "example", "I work the night shift.",
                        "learnerQuote", learner, "speechQuote", "Night shift nghĩa là ca đêm.")));
        when(ai.reply(eq(owner.getId()), eq(false), anyMap())).thenReturn(candidate);
        var start = start("FREE");
        var base = PATH + "/" + as(start, "sessionId");
        assertThat(start.path("card").isNull()).isTrue();
        play(base, as(start, "turnId"));
        var reply = upload(base, id(), wav());
        assertThat(reply.path("card").isNull()).isEqualTo(learner.startsWith("I work"));
        assertThat(reply.toString()).doesNotContain("learnerQuote", "speechQuote");
        assertThat(play(base, as(reply, "turnId")).path("card").isNull()).isTrue();
    }

    private JsonNode playReply(JsonNode reply) throws Exception {
        when(ai.reply(eq(owner.getId()), eq(true), anyMap())).thenReturn(
                json.valueToTree(Map.of("spokenText", "How is your morning?", "language", "en")), reply);
        var start = start("TEACHER");
        var base = PATH + "/" + as(start, "sessionId");
        play(base, as(start, "turnId"));
        return play(base, as(upload(base, id(), wav()), "turnId"));
    }

    @Test void guidedOpenerUsesCurrentGoalAndFreeOpenerKeepsItsOwnTopic() throws Exception {
        String goal = "Discuss homework with my child's teacher";
        db.update("INSERT INTO teacher_profiles(user_id,goal,goal_version,next_focus) VALUES (?,?,1,?)",
                owner.getId(), goal, "Practise train timetables");
        when(ai.reply(eq(owner.getId()), anyBoolean(), anyMap())).thenReturn(
                json.valueToTree(Map.of("spokenText", "Hi there!", "language", "en")));
        request(PATH, Map.of("requestId", id(), "mode", "TEACHER"), 200);
        start("FREE");
        verify(ai).reply(eq(owner.getId()), eq(true), argThat(input -> goal.equals(input.get("topic"))));
        verify(ai).reply(eq(owner.getId()), eq(false), argThat(input -> "Daily Life".equals(input.get("topic"))));
    }

    @Test void aLiteralTimeCannotBeInventedOrDisguisedAsATranslatedDetail() {
        String speech = "We should meet at nine.";
        assertThat(TeacherListeningFacts.supports("TIME", "mấy giờ", speech, "at nine", "9 giờ")).isTrue();
        assertThat(TeacherListeningFacts.supports("TIME", "mấy giờ", speech, "at nine", "9 giờ sáng")).isFalse();
        assertThat(TeacherListeningFacts.supports("TIME", "mấy giờ", speech, "at nine", "21 giờ sáng")).isFalse();
        assertThat(TeacherListeningFacts.supports("DETAIL", "mấy giờ", speech, "at nine", "10 giờ")).isFalse();
    }

    @Test void transcriptionServiceFailureReturnsTheTurnWithoutBlamingTheLearner() throws Exception {
        when(ai.reply(eq(owner.getId()), eq(true), anyMap())).thenReturn(
                json.valueToTree(Map.of("spokenText", "Ready?", "language", "en")));
        var session = start("TEACHER");
        String base = PATH + "/" + as(session, "sessionId");
        play(base, as(session, "turnId"));
        when(ai.transcribe(eq(owner.getId()), any())).thenThrow(new IllegalStateException("unavailable"));
        var state = upload(base, id(), wav());
        assertThat(as(state, "phase")).isEqualTo("LEARNER");
        assertThat(as(state, "notice")).contains("Dịch vụ nhận dạng");
        verify(ai, times(1)).reply(eq(owner.getId()), eq(true), anyMap());
    }

    private JsonNode start(String mode) throws Exception {
        return request(PATH, Map.of("requestId", id(), "mode", mode, "topic", "Daily Life"), 200);
    }

    private JsonNode play(String base, String turn) throws Exception {
        speech(base, turn);
        return request(base + "/turns/" + turn + "/played", Map.of("replayAvailable", true), 200);
    }

    private void speech(String base, String turn) throws Exception {
        mvc.perform(post(base + "/turns/" + turn + "/speech").with(user(DictaLabPrincipal.from(owner))).with(csrf()))
                .andExpect(status().isOk()).andExpect(content().bytes(wav())).andExpect(header().string("Cache-Control", "no-store"));
    }

    private JsonNode upload(String base, String requestId, byte[] wav) throws Exception {
        return json.readTree(mvc.perform(post(base + "/turns").with(user(DictaLabPrincipal.from(owner))).with(csrf())
                .contentType("audio/wav").header("X-Request-Id", requestId).content(wav)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray());
    }

    private JsonNode request(String url, Map<String, ?> body, int statusCode) throws Exception {
        var req = post(url).with(user(DictaLabPrincipal.from(owner))).with(csrf());
        if (body != null) req.contentType("application/json").content(json.writeValueAsString(body));
        return json.readTree(mvc.perform(req).andExpect(status().is(statusCode)).andReturn().getResponse().getContentAsByteArray());
    }

    private static String as(JsonNode node, String key) { return node.path(key).asText(); }
    private static String id() { return UUID.randomUUID().toString(); }

    private static byte[] wav() {
        return ByteBuffer.allocate(48).putInt(0x52494646).order(ByteOrder.LITTLE_ENDIAN).putInt(40)
                .order(ByteOrder.BIG_ENDIAN).putInt(0x57415645).putInt(0x666d7420).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(16).putShort((short) 1).putShort((short) 1).putInt(16000).putInt(32000)
                .putShort((short) 2).putShort((short) 16).order(ByteOrder.BIG_ENDIAN).putInt(0x64617461)
                .order(ByteOrder.LITTLE_ENDIAN).putInt(4).putShort((short) 4000).putShort((short) -4000).array();
    }
}
