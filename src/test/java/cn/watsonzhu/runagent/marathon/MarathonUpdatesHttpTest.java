package cn.watsonzhu.runagent.marathon;

import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import cn.watsonzhu.runagent.agent.RunAgentService;
import cn.watsonzhu.runagent.controller.PrivateChatController;
import cn.watsonzhu.runagent.evidence.AdviceContext;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService;
import cn.watsonzhu.runagent.prompt.PromptCatalog;
import cn.watsonzhu.runagent.model.CitedBookAnswer;
import cn.watsonzhu.runagent.model.CitedGeneration;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import static cn.watsonzhu.runagent.marathon.MarathonUpdates.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class MarathonUpdatesHttpTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-28T08:00:00Z"), ZoneOffset.UTC);
    private final RunAgentService agent = mock(RunAgentService.class);
    private final RunningEvidenceService evidence = mock(RunningEvidenceService.class);
    private final MarathonService calendar = mock(MarathonService.class);

    @Test
    void shortVictoryQuestionSurvivesMissingClassifierAndUsesShanghaiYesterday() {
        Clock now = Clock.fixed(Instant.parse("2026-12-12T16:02:00Z"), ZoneOffset.UTC);
        var updates = new MarathonUpdates(now, 1, 1, query -> {
            assertThat(query.from()).isEqualTo("2026-12-12");
            assertThat(query.to()).isEqualTo(query.from());
            assertThat(query.searchText()).contains("2026年12月12日", "何杰", "名次");
            String quote = "12月12日，在2026年云河马拉松赛中，何杰以1小时11分07秒的成绩获得半程马拉松男子组亚军。";
            return new Lookup(List.of(new Source("赛报", URI.create("https://sports.example/result"), query.from(), quote)),
                    List.of(new Finding(0, Fact.RANK, "2", "云河马拉松", query.from(), quote)));
        });
        post(updates, now, Map.of("message", "何杰昨天夺冠了吗")).expectStatus().isOk().expectBody()
                .jsonPath("$.content").value(String.class, text -> assertThat(text)
                        .startsWith("没有夺冠").contains("亚军", "男子半马", "1:11:07", "2026-12-12"));
        verifyNoInteractions(agent, evidence);
    }

    @Test
    void routesTodaysEliteAthleteQuestionToTheCurrentEditionRoster() {
        var clock = Clock.fixed(Instant.parse("2026-12-06T00:00:00Z"), ZoneOffset.UTC);
        when(calendar.series()).thenReturn(List.of(new MarathonData.Series("sh", "上海马拉松",
                List.of("上马", "Shanghai Marathon"), List.of(), List.of("worldathletics.org"))));
        var updates = new MarathonUpdates(clock, 1, 1, query -> {
            assertThat(query).extracting(Query::subject, Query::kind, Query::year)
                    .containsExactly("上海马拉松", Kind.LINEUP, 2026);
            return new Lookup(List.of(new Source("Shanghai Marathon fields",
                    URI.create("https://worldathletics.org/2026/shanghai-marathon"), LocalDate.of(2026, 12, 4),
                    "Leading entries Women Ada North (KEN) 2:19:09 Men Jin Yang (CHN) 2:08:01")), List.of());
        });

        post(updates, clock, Map.of("message", "今天上海马拉松的精英运动员有哪些"))
                .expectStatus().isOk().expectBody().jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("赛前公布", "女子参赛名单",
                        "Ada North", "男子参赛名单", "Jin Yang", "worldathletics.org"));
        verifyNoInteractions(agent, evidence);
    }

    @Test
    void invalidBookReferencesKeepTheRaceWeekChecklistAndIndependentEvidence() {
        var clock = Clock.fixed(Instant.parse("2026-12-04T07:00:00Z"), ZoneOffset.UTC);
        String question = "后天参加深圳马拉松，赛前要注意什么？";
        var source = new RunningEvidenceService.Source("合成跑步书", "赛前");
        var candidate = new RunningEvidenceService.CitationCandidate("current-chunk", source);
        when(evidence.citationsEnabled()).thenReturn(true);
        when(evidence.collectForChat(anyString(), eq(AdviceContext.forRacePreparation("深圳", LocalDate.parse("2026-12-06")))))
                .thenReturn(new RunningEvidenceService.Bundle(RunningEvidenceService.Bundle.empty().evidence(),
                        "[E1] 合成资料", List.of("合成资料"), List.of(candidate)));
        when(agent.privateChatWithBookCitations(eq(question), anyString(), anyList(), any(), eq(true))).thenReturn(
                new CitedGeneration(new CitedBookAnswer(List.of(new CitedBookAnswer.Paragraph("伪造的归因", List.of("E9")))),
                        CitedGeneration.Outcome.PARSED));
        post(null, clock, Map.of("message", question)).expectStatus().isOk().expectBody()
                .jsonPath("$.content").value(String.class, content -> assertThat(content)
                        .contains("深圳马拉松", "检录", "比赛日").doesNotContain("书籍依据", "伪造的归因"));
    }

    @Test
    void raceWeekAnswerUsesScopedNoticeAndLocalForecastEvenWithoutBookMatches() {
        var clock = Clock.fixed(Instant.parse("2026-12-04T07:00:00Z"), ZoneOffset.UTC);
        LocalDate day = LocalDate.parse("2026-12-06");
        String question = "我朋友后天要参加深圳马拉松，明后天要注意什么";
        String notice = "组委会公告：运动员检录入口调整至东门。";
        var updates = new MarathonUpdates(clock, 1, 1, query -> {
            assertThat(query.kind()).isEqualTo(Kind.BRIEFING);
            assertThat(query.searchText()).contains("深圳马拉松", "2026年12月6日", "公告").doesNotContain("我朋友");
            return new Lookup(List.of(new Source("2026深圳马拉松组委会公告", URI.create("https://news.example/notice"),
                    day.minusDays(2), notice)), List.of(new Finding(0, Fact.RACE_NOTICE, null, null, null, notice)));
        });
        var weather = new RunningEvidenceService.Weather(RunningEvidenceService.EvidenceStatus.READY, "深圳", "Asia/Shanghai",
                null, null, null, null, null, null, null, null, null, List.of(
                    new RunningEvidenceService.DailyForecast(day.minusDays(1), 18.0, 26.0, 10, null),
                    new RunningEvidenceService.DailyForecast(day, 20.0, 28.0, null, null)));
        when(evidence.citationsEnabled()).thenReturn(true);
        when(evidence.collectForChat(contains("补水"), eq(AdviceContext.forRacePreparation("深圳", day))))
                .thenReturn(new RunningEvidenceService.Bundle(new RunningEvidenceService.Evidence(
                        new RunningEvidenceService.Knowledge(RunningEvidenceService.EvidenceStatus.NO_MATCH, List.of()),
                        weather), "Weather status: READY. Daily maximum 28 C."));
        when(agent.privateChat(eq(question), anyString(), eq(List.of()), isNull(), eq(true))).thenAnswer(invocation -> {
            String input = invocation.getArgument(1);
            assertThat(input).contains("检录入口调整至东门", "Daily maximum 28 C", "2026-12-06");
            return "赛前一天确认路线。比赛日预留到场时间，随体感调整配速。";
        });
        post(updates, clock, Map.of("message", question, "history", List.of(
                Map.of("role", "user", "content", "站主今年跑了多少次？"),
                Map.of("role", "assistant", "content", "上一轮统计不应用于朋友的备赛建议")))).expectStatus().isOk().expectBody()
                .jsonPath("$.content").value(String.class, reply -> assertThat(reply)
                        .contains("https://news.example/notice", "检录入口调整至东门", "2026-12-05", "最高气温 28", "随体感调整配速")
                        .doesNotContain("书籍依据", "湿度", "null"))
                .jsonPath("$.evidence.knowledge.status").isEqualTo("NO_MATCH");
    }

    @Test
    void recordsSourcedAndMissingRaceAnswersAsDifferentBusinessOutcomes() {
        var meters = new SimpleMeterRegistry();
        Metrics.addRegistry(meters);
        try {
            for (boolean sourced : List.of(true, false)) {
                var updates = new MarathonUpdates(CLOCK, 12, 24, query -> {
                    if (!sourced) return new Lookup(List.of(), List.of());
                    String quote = "2026年11月27日，林向川在青溪马拉松获得男子半程马拉松冠军。";
                    return new Lookup(List.of(new Source("2026青溪马拉松", URI.create("https://sport.example/rank"),
                            query.from(), quote)), List.of(new Finding(0, Fact.RANK, "1", "青溪马拉松", query.from(), quote)));
                });
                ChatModel model = prompt -> completion("""
                        {"intent":"ATHLETE_RESULT","athlete":"林向川","dateText":"昨天","field":"RANK"}
                        """);
                post(updates, CLOCK, Map.of("message", "昨天林向川夺冠了吗？"), model).expectStatus().isOk();
            }
            assertThat(meters.get("runagent.chat.duration").tags("intent", "race_and_athlete_info", "outcome", "sourced")
                    .timer().count()).isEqualTo(1);
            assertThat(meters.get("runagent.chat.duration").tags("intent", "race_and_athlete_info", "outcome", "no_evidence")
                    .timer().count()).isEqualTo(1);
        } finally {
            Metrics.removeRegistry(meters);
            meters.close();
        }
    }

    @Test
    void sameDayChampionQuestionsUseRaceEvidenceWithoutRequiringAFinishTime() {
        LocalDate day = LocalDate.parse("2026-11-29");
        var calls = new AtomicInteger();
        String quote = "11月29日，张水华在仙游马拉松获得女子半程马拉松冠军。";
        for (String message : List.of("今天张水华夺冠了吗", "昨天张水华跑马拉松夺冠了吗")) {
            Clock clock = Clock.fixed(Instant.parse(message.startsWith("今天")
                    ? "2026-11-29T14:00:00Z" : "2026-11-30T13:00:00Z"), ZoneOffset.UTC);
            var updates = new MarathonUpdates(clock, 12, 24, query -> {
                calls.incrementAndGet();
                assertThat(query).extracting(Query::kind, Query::subject, Query::from, Query::to, Query::project)
                        .containsExactly(Kind.ATHLETE_RESULT, "张水华", day, day, null);
                return new Lookup(List.of(new Source("2026仙游马拉松赛报",
                        URI.create("https://sport.example/report"), day, quote)),
                        List.of(new Finding(0, Fact.RANK, "1", "仙游马拉松", day, quote)));
            });
            ChatModel router = prompt -> {
                assertThat(prompt.getUserMessage().getText()).contains(message);
                assertThat(prompt.getSystemMessage().getText()).contains(LocalDate.now(clock.withZone(CHINA)).toString());
                return completion("""
                        {"intent":"ATHLETE_RESULT","athlete":"张水华","dateText":"%s","field":"RANK"}
                        """.formatted(message.substring(0, 2)));
            };
            post(updates, clock, Map.of("message", message), router).expectStatus().isOk().expectBody()
                    .jsonPath("$.content").value((String reply) -> assertThat(reply)
                            .contains("2026-11-29", "仙游马拉松", "半马", "冠军", "https://sport.example/report"));
        }
        assertThat(calls).hasValue(2);
        verifyNoInteractions(agent, evidence);
    }

    @Test
    void acceptsAnUnlistedRunnerAndUsesRankEvidenceAcrossTheRaceReportLead() {
        String message = "昨儿林向川拿第一没";
        LocalDate day = LocalDate.parse("2026-11-27");
        String quote = "11月27日，2026青溪马拉松举行。林向川以1小时16分46秒的成绩获得男子半程马拉松冠军。";
        ChatModel router = prompt -> completion("""
                {"intent":"ATHLETE_RESULT","athlete":"林向川","dateText":"昨儿","field":"RANK"}
                """);
        ChatModel extractor = prompt -> {
            assertThat(prompt.getUserMessage().getText()).contains("林向川", "2026年11月27日", "名次");
            return completion("""
                    {"findings":[{"source":0,"fact":"RANK","value":"1","race":"青溪马拉松",
                    "date":"2026-11-27","quote":"%s"}]}
                    """.formatted(quote));
        };
        var search = WebClient.builder().exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .body("""
                        {"results":[{"title":"2026青溪马拉松赛报","url":"https://sport.example/runner",
                        "content":"%s","published_date":"Fri, 27 Nov 2026 10:05:00 GMT"}]}
                        """.formatted(quote)).build())).build();
        var remote = new MarathonUpdatesClient("test", extractor, ObservationRegistry.NOOP, search, false);
        var updates = new MarathonUpdates(CLOCK, 12, 24, remote::lookup);
        post(updates, CLOCK, Map.of("message", message), router).expectStatus().isOk().expectBody()
                .jsonPath("$.content").value((String reply) -> assertThat(reply)
                        .contains("林向川", day.toString(), "半马", "冠军", "https://sport.example/runner"));
        verifyNoInteractions(agent, evidence);
    }

    @Test
    void groundsAShortFollowUpInRecentDialogueAndKeepsTheRequestedTimingType() {
        LocalDate day = LocalDate.parse("2026-11-27");
        String quote = "2026年11月27日，林向川在青溪马拉松以枪声成绩1:17:45完成女子半程马拉松，净成绩1:16:46。";
        for (Fact field : List.of(Fact.GUN_TIME, Fact.NET_TIME)) {
            String expected = field == Fact.GUN_TIME ? "1:17:45" : "1:16:46";
            String otherTiming = field == Fact.GUN_TIME ? "1:16:46" : "1:17:45";
            String message = "她" + field.label + "多少？";
            var updates = new MarathonUpdates(CLOCK, 12, 24, query -> {
                assertThat(query).extracting(Query::subject, Query::from, Query::race, Query::requested)
                        .containsExactly("林向川", day, "青溪马拉松", Set.of(field));
                return new Lookup(List.of(new Source("2026青溪马拉松", URI.create("https://sport.example/runner"), day, quote)),
                        List.of(new Finding(0, field, expected, "青溪马拉松", day, quote),
                                new Finding(0, field, otherTiming, "青溪马拉松", day, quote)));
            });
            ChatModel router = prompt -> {
                assertThat(prompt.getUserMessage().getText()).contains("林向川", message);
                return completion("""
                        {"intent":"ATHLETE_RESULT","athlete":"林向川","race":"青溪马拉松","dateText":"2026-11-27",
                        "field":"%s"}
                        """.formatted(field));
            };
            post(updates, CLOCK, Map.of("message", message, "history", List.of(
                            Map.of("role", "user", "content", "林向川昨天跑得怎么样？"),
                            Map.of("role", "assistant", "content", "林向川于 2026-11-27 参加青溪马拉松。"))), router)
                    .expectStatus().isOk().expectBody().jsonPath("$.content").value((String reply) -> assertThat(reply)
                            .contains(field.label, expected).doesNotContain(otherTiming));
        }
        verifyNoInteractions(agent, evidence);
    }

    @Test
    void correctsTheModelDateAndRoutesAScopedRunnerQuestionBeforeTheRaceWidePodium() {
        when(calendar.series()).thenReturn(List.of(new MarathonData.Series("qingxi", "青溪马拉松", List.of(), List.of(), List.of())));
        var updates = new MarathonUpdates(CLOCK, 12, 24, query -> {
            assertThat(query).extracting(Query::subject, Query::from, Query::to, Query::race)
                    .containsExactly("张水华", LocalDate.parse("2026-11-16"), LocalDate.parse("2026-11-22"), "青溪马拉松");
            return new Lookup(List.of(), List.of());
        });
        ChatModel router = prompt -> {
            assertThat(prompt.getUserMessage().getText()).doesNotContain("无关的之前问题", "无关的之前回答");
            return completion("""
                    {"intent":"ATHLETE_RESULT","athlete":"张水华","race":"青溪马拉松","dateText":"上周",
                    "from":"2026-05-01","to":"2026-05-02","field":"RANK"}
                    """);
        };
        post(updates, CLOCK, Map.of("message", "上周青溪马拉松张水华的女子组成绩？", "history", List.of(
                        Map.of("role", "user", "content", "无关的之前问题"),
                        Map.of("role", "assistant", "content", "无关的之前回答"))), router)
                .expectStatus().isOk().expectBody().jsonPath("$.content").value((String reply) -> assertThat(reply)
                        .contains("张水华", "2026-11-16", "2026-11-22", "青溪马拉松"));
        verify(calendar, never()).podium(any(), any(), any(), any(), anyBoolean(), anyBoolean());
    }

    @Test
    void asksOnlyForMissingIdentityAndDoesNotGuessFromAnUngroundedModelResult() {
        var updates = new MarathonUpdates(CLOCK, 12, 24, query -> {
            throw new AssertionError("ambiguous query must not search");
        });
        ChatModel router = prompt -> completion("""
                {"intent":"ATHLETE_RESULT","athlete":"林向川","dateText":"昨天","field":"RANK"}
                """);
        post(updates, CLOCK, Map.of("message", "她昨天拿第一了吗？"), router).expectStatus().isOk().expectBody()
                .jsonPath("$.content").value((String reply) -> assertThat(reply).contains("补充姓名"));
        verifyNoInteractions(agent, evidence);
    }

    @Test
    void doesNotInferVictoryFromFinishTimeOrAnotherRunnersResult() {
        var updates = new MarathonUpdates(CLOCK, 12, 24, query -> {
            var day = query.from();
            String quote = "11月27日，林向川在青溪马拉松以1:16:46完赛，周小云获得女子半马冠军。";
            String attributed = "11月27日，青溪马拉松结束。林向川说周小云拿下女子半马冠军。";
            String otherEvent = "11月27日，青溪马拉松结束。林向川在临海半程马拉松获得冠军。";
            String ambiguousEvent = "11月27日，青溪马拉松开赛。11月27日，临海马拉松开赛。林向川夺冠。";
            String runnerUp = "11月27日，林向川在青溪马拉松获得第2名落后于男子组冠军王小明。";
            return new Lookup(List.of(new Source("2026青溪马拉松", URI.create("https://sport.example/runner"), day, quote),
                            new Source("2026青溪马拉松", URI.create("https://sport.example/quote"), day, attributed),
                            new Source("2026青溪马拉松", URI.create("https://sport.example/other"), day, otherEvent),
                            new Source("2026赛报", URI.create("https://sport.example/ambiguous"), day, ambiguousEvent),
                            new Source("2026青溪马拉松", URI.create("https://sport.example/runner-up"), day, runnerUp)),
                    List.of(new Finding(0, Fact.RESULT, "1:16:46", "青溪马拉松", day, quote),
                            new Finding(0, Fact.RANK, "1", "青溪马拉松", day, quote),
                            new Finding(1, Fact.RANK, "1", "青溪马拉松", day, attributed),
                            new Finding(2, Fact.RANK, "1", "青溪马拉松", day, otherEvent),
                            new Finding(3, Fact.RANK, "1", "青溪马拉松", day, ambiguousEvent),
                            new Finding(4, Fact.RANK, "1", "青溪马拉松", day, runnerUp)));
        });
        ChatModel router = prompt -> completion("""
                {"intent":"ATHLETE_RESULT","athlete":"林向川","dateText":"昨天","field":"RANK"}
                """);
        post(updates, CLOCK, Map.of("message", "林向川昨天夺冠了吗？"), router).expectStatus().isOk().expectBody()
                .jsonPath("$.content").value((String reply) -> assertThat(reply).contains("未查到可核验", "名次")
                        .doesNotContain("冠军", "1:16:46"));
        verifyNoInteractions(agent, evidence);
    }

    @Test
    void theStandaloneClassifierKeepsARunnersResultAheadOfTheRaceWidePodium() {
        // No site classifier is wired here, so the athlete-result router decides on its own. It runs ahead of the
        // race rules, so the runner's own result wins over the race-wide podium the rules would answer with.
        var searched = new AtomicReference<Query>();
        var updates = new MarathonUpdates(CLOCK, 12, 24, query -> {
            searched.set(query);
            var day = query.from();
            String quote = "11月27日，青溪马拉松，林晓以2:48:10获得女子组第六名。";
            return new Lookup(List.of(new Source("2026青溪马拉松", URI.create("https://sport.example/runner"), day, quote)),
                    List.of(new Finding(0, Fact.RANK, "6", "青溪马拉松", day, quote)));
        });
        ChatModel router = prompt -> completion("""
                {"intent":"ATHLETE_RESULT","athlete":"林晓","race":"青溪马拉松","dateText":"上周","from":"2026-11-23",
                 "to":"2026-11-29","projectText":"女子","field":"FINISH_TIME"}
                """);
        // The race rules read the calendar and the podiums. Nothing there may be read for this question.
        when(calendar.calendar(any(), any(), any(), any(), anyString(), anyBoolean(), anyBoolean()))
                .thenAnswer(call -> { throw new AssertionError("the race-wide rules must not answer a runner's result"); });
        when(calendar.podium(anyString(), any(), any(), any(), anyBoolean(), anyBoolean()))
                .thenAnswer(call -> { throw new AssertionError("the race-wide rules must not answer a runner's result"); });

        post(updates, CLOCK, Map.of("message", "上周青溪马拉松林晓的女子成绩？"), router).expectStatus().isOk().expectBody()
                .jsonPath("$.content").value((String reply) -> assertThat(reply).contains("林晓").doesNotContain("总榜"));

        assertThat(searched.get().subject()).isEqualTo("林晓");
        assertThat(searched.get().kind()).isEqualTo(Kind.ATHLETE_RESULT);
    }

    @Test
    void retainsTrainingFlowWhenTheClassifierDeclinesOrIsUnavailable() {
        var updates = new MarathonUpdates(CLOCK, 12, 24, query -> {
            throw new AssertionError("general training must not trigger a race search");
        });
        String training = "张水华那样的配速我能照着练吗？";
        when(agent.privateChat(training)).thenReturn("按你的当前能力安排训练。");
        for (ChatModel model : List.<ChatModel>of(
                prompt -> completion("""
                        {"intent":"OTHER"}
                        """),
                prompt -> { throw new IllegalStateException("unavailable"); })) {
            post(updates, CLOCK, Map.of("message", training), model).expectStatus().isOk().expectBody()
                    .jsonPath("$.content").isEqualTo("按你的当前能力安排训练。");
        }
    }

    @Test
    void anonymousAthleteQuestionUsesShanghaiDateAndSkipsBooksWeatherAndGeneralModel() {
        var captured = new AtomicReference<Query>();
        var updates = new MarathonUpdates(CLOCK, 12, 24, query -> {
            captured.set(query);
            String quote = "张水华表示，11月29日将参加仙游半程马拉松。";
            return new Lookup(List.of(new Source("2026年马拉松赛后报道", URI.create("https://sport.example/runner"), null, quote)),
                    List.of(new Finding(0, Fact.PLAN, null, "仙游半程马拉松", LocalDate.parse("2026-11-29"), quote)));
        });
        var chat = new MarathonChat(calendar, CLOCK, null, null, updates, router(prompt -> {
            throw new AssertionError("the race rule should answer without classification");
        }));
        var controller = new PrivateChatController(agent, "a".repeat(48), evidence, true, 10, Optional.of(chat));
        WebTestClient.bindToController(controller).build().post().uri("/api/v1/chat")
                .bodyValue(Map.of("message", "张水华，明天准备参加哪场马拉松？", "context", Map.of("city", "深圳")))
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.content").value((String reply) -> assertThat(reply).contains("仙游半程马拉松", "2026-11-29"))
                .jsonPath("$.evidence").doesNotExist();

        assertThat(captured.get().searchText()).contains("张水华", "2026年11月29日").doesNotContain("深圳");
        verifyNoInteractions(agent, evidence);
    }

    @Test
    void searchesOnlyTheMissingFieldAndReusesVerifiedFactsAfterRestart(@TempDir Path directory) {
        var official = URI.create("https://race.example.org/applications");
        var applications = new Query(Kind.REGISTRATION, "上海马拉松", 2026, null, null,
                null, List.of("上马"), List.of("race.example.org"), Set.of(Fact.APPLICATIONS));
        try (var first = new MarathonFactStore(directory, CLOCK)) {
            String quote = "预报名人数为10万人。";
            var updates = new MarathonUpdates(CLOCK, 12, 24, query -> new Lookup(
                    List.of(new Source("2026上海马拉松", official, LocalDate.parse("2026-09-01"), quote)),
                    List.of(new Finding(0, Fact.APPLICATIONS, "10万", null, null, quote))), first);
            assertThat(updates.answer(applications, false)).contains("10万");
        }

        var requests = new AtomicInteger();
        WebClient tavily = WebClient.builder().exchangeFunction(request -> {
            requests.incrementAndGet();
            assertThat(request.url()).isEqualTo(URI.create("https://api.tavily.com/search"));
            return Mono.just(ClientResponse.create(HttpStatus.OK)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body("""
                            {"results":[
                              {"title":"2025上海马拉松","url":"https://race.example.org/old","published_date":"2025-09-01",
                               "content":"2025上海马拉松中签率为15%。"},
                              {"title":"2026上海马拉松","url":"https://race.example.org/current","published_date":"2026-09-01",
                               "content":"2026上海马拉松中签率为12.5%。"},
                              {"title":"2026上海马拉松","url":"https://race.example.org/undated",
                               "content":"2026上海马拉松中签率为60%。"}
                            ]}
                            """).build());
        }).build();
        ChatModel extraction = prompt -> {
            assertThat(prompt.getUserMessage().getText())
                    .contains("Scoped query: 上海马拉松 2026 中签率").doesNotContain("预报名人数");
            return new ChatResponse(List.of(new Generation(new AssistantMessage("""
                    {"findings":[
                      {"source":0,"fact":"LOTTERY_RATE","value":"15%","quote":"2025上海马拉松中签率为15%。"},
                      {"source":1,"fact":"LOTTERY_RATE","value":"12.5%","quote":"2026上海马拉松中签率为12.5%。"},
                      {"source":2,"fact":"LOTTERY_RATE","value":"60%","quote":"2026上海马拉松中签率为60%。"}
                    ]}
                    """))));
        };
        var remote = new MarathonUpdatesClient("test-key", extraction, ObservationRegistry.NOOP, tavily, false);

        when(calendar.series()).thenReturn(List.of(new MarathonData.Series("sh", "上海马拉松", List.of("上马"),
                List.of(), List.of("race.example.org"))));
        String message = "今年上海马拉松预报名人数和中签率是多少？";
        try (var store = new MarathonFactStore(directory, CLOCK)) {
            var updates = new MarathonUpdates(CLOCK, 12, 24, remote::lookup, store);
            post(updates, message).expectStatus().isOk().expectBody()
                    .jsonPath("$.content").value((String reply) -> assertThat(reply)
                            .contains("10万", "12.5%", "https://race.example.org/current", "2026-09-01")
                            .doesNotContain("15%", "60%", "/old", "/undated"));
        }
        try (var restartedStore = new MarathonFactStore(directory, CLOCK)) {
            var restarted = new MarathonUpdates(CLOCK, 12, 24, remote::lookup, restartedStore);
            post(restarted, message).expectStatus().isOk().expectBody()
                    .jsonPath("$.content").value((String reply) -> assertThat(reply).contains("10万", "12.5%"));
        }
        assertThat(requests).hasValue(1);
        verifyNoInteractions(agent, evidence);
    }

    private WebTestClient.ResponseSpec post(MarathonUpdates updates, String message) {
        return post(updates, CLOCK, Map.of("message", message));
    }

    private WebTestClient.ResponseSpec post(MarathonUpdates updates, Clock clock, Map<String, ?> body) {
        return post(updates, clock, body, null);
    }

    private WebTestClient.ResponseSpec post(MarathonUpdates updates, Clock clock, Map<String, ?> body, ChatModel model) {
        var chat = new MarathonChat(calendar, clock, null, null, updates, model == null ? null : router(model));
        var controller = new PrivateChatController(agent, "a".repeat(48), evidence, true, 10, Optional.of(chat));
        return WebTestClient.bindToController(controller).build().post().uri("/api/v1/chat")
                .bodyValue(body).exchange();
    }

    private static AthleteResultRouter router(ChatModel model) {
        var prompts = new PromptCatalog(new ClassPathResource("prompts/run-agent-system.txt"),
                new ClassPathResource("prompts/running-intent-system.txt"));
        return new AthleteResultRouter(model, ObservationRegistry.NOOP, prompts, false);
    }

    private static ChatResponse completion(String json) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(json))));
    }

    @Test
    void recognizesNamedRacesAndSendsOnlyMissingPublicRaceFieldsToSearch() {
        var captured = new AtomicReference<Query>();
        var updates = new MarathonUpdates(CLOCK, 12, 24, query -> {
            captured.set(query);
            return new Lookup(List.of(), List.of());
        });
        when(calendar.series()).thenReturn(List.of(new MarathonData.Series("sh", "上海马拉松", List.of("上马"),
                List.of(), List.of("shang-ma.com"))));
        when(calendar.calendar(nullable(String.class), nullable(String.class), nullable(String.class),
                nullable(Integer.class), nullable(String.class), anyBoolean(), anyBoolean()))
                .thenReturn(new MarathonData.CalendarResult(MarathonData.Status.NO_MATCH, List.of(), null, null));
        var chat = new MarathonChat(calendar, CLOCK, null, null, updates);

        assertThat(chat.query("上马有哪些名将要参加？", AdviceContext.NONE, false)).isPresent();
        assertThat(captured.get()).extracting(Query::subject, Query::kind, Query::year)
                .containsExactly("上海马拉松", Kind.LINEUP, 2026);
        assertThat(chat.query("2025年青溪马拉松报名多少人？", AdviceContext.NONE, false)).isPresent();
        assertThat(captured.get()).extracting(Query::subject, Query::kind, Query::year)
                .containsExactly("青溪马拉松", Kind.REGISTRATION, 2025);
        captured.set(null);
        chat.query("上马报名什么时候截止？", AdviceContext.NONE, false);
        assertThat(captured.get()).extracting(Query::kind).isEqualTo(Kind.SCHEDULE);
        assertThat(captured.get().searchText()).contains("报名截止");
        captured.set(null);
        chat.query("我明天跑半马怎么补给？", AdviceContext.NONE, false);
        chat.query("我朋友明天参加哪场马拉松？", AdviceContext.NONE, false);
        chat.query("同事张三明天参加哪场马拉松？", AdviceContext.NONE, false);
        chat.query("我想了解青溪马拉松报名人数", AdviceContext.NONE, false);
        assertThat(captured.get()).isNull();
    }

    @Test
    void usesTheNextCalendarEditionUnlessTheQuestionNamesAYear() {
        var captured = new AtomicReference<Query>();
        var updates = new MarathonUpdates(CLOCK, 12, 24, query -> {
            captured.set(query);
            return new Lookup(List.of(), List.of());
        });
        var series = new MarathonData.Series("test_marathon", "青溪马拉松", List.of("青溪"), List.of(), List.of());
        when(calendar.series()).thenReturn(List.of(series));
        var event = new MarathonData.Event("test_marathon_2027", "test_marathon", 2027, LocalDate.parse("2027-01-09"),
                "Asia/Shanghai", "青溪", null, "中国", List.of(MarathonData.Distance.MARATHON), Map.of(), null,
                null, MarathonData.EventStatus.CONFIRMED,
                new MarathonData.Source("https://race.example.org/schedule", "测试组委会", CLOCK.instant()));
        var entry = new MarathonData.CalendarEntry(event, series.name(), series.aliases(), 42, null);
        when(calendar.calendar(null, null, null, 1, "青溪马拉松", false, false))
                .thenReturn(new MarathonData.CalendarResult(MarathonData.Status.READY, List.of(entry), CLOCK.instant(),
                        event.raceDate()));
        var chat = new MarathonChat(calendar, CLOCK, null, null, updates);

        assertThat(chat.query("本届青溪马拉松报名多少人？", AdviceContext.NONE, false)).isPresent();
        assertThat(captured.get().year()).isEqualTo(2027);
        assertThat(chat.query("2026年青溪马拉松报名多少人？", AdviceContext.NONE, false)).isPresent();
        assertThat(captured.get().year()).isEqualTo(2026);
    }

}
