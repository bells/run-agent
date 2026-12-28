package cn.watsonzhu.runagent.controller;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import cn.watsonzhu.runagent.config.RagProperties;
import cn.watsonzhu.runagent.evidence.EvidenceTestSupport;
import cn.watsonzhu.runagent.evidence.ForecastRequest;
import cn.watsonzhu.runagent.mcp.McpCatalog;
import cn.watsonzhu.runagent.observability.SiteChatMetrics;
import cn.watsonzhu.runagent.rag.KnowledgeSearchService;
import cn.watsonzhu.runagent.service.AdviceCandidate;
import cn.watsonzhu.runagent.service.AdvicePlanner;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter;
import cn.watsonzhu.runagent.service.SiteChatRoute;
import org.springframework.ai.tool.ToolCallback;

import cn.watsonzhu.runagent.agent.RunAgentService;
import cn.watsonzhu.runagent.evidence.AdviceContext;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService;
import cn.watsonzhu.runagent.marathon.MarathonChat;
import cn.watsonzhu.runagent.marathon.MarathonService;
import cn.watsonzhu.runagent.marathon.MarathonService.AthleteResult;
import cn.watsonzhu.runagent.marathon.MarathonService.PodiumResult;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.reactive.server.WebTestClient;

import static cn.watsonzhu.runagent.marathon.MarathonData.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class MarathonChatControllerTest {
    private static final String TOKEN = "a".repeat(48);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-21T02:00:00Z"), ZoneOffset.UTC);
    private final RunAgentService agent = mock(RunAgentService.class);
    private final RunningEvidenceService evidence = mock(RunningEvidenceService.class);
    private final MarathonService marathons = mock(MarathonService.class);
    private final WebTestClient client = WebTestClient.bindToController(new PrivateChatController(agent, TOKEN,
            evidence, true, 10, new MarathonChat(marathons, CLOCK))).build();

    private ForecastRequest raceRequest(String question) {
        var clock = Clock.fixed(Instant.parse("2026-12-26T05:21:00Z"), ZoneOffset.UTC);
        var race = new MarathonChat(marathons, clock).query(question, AdviceContext.NONE, false).orElseThrow();
        var plan = AdvicePlanner.resolve(question, List.of(), new AdviceContext("北京", null), Optional.empty());
        return race.forecast(plan);
    }

    @Test
    void verifiedRaceCannotReactivateConflictingWindows() {
        calendar(LocalTime.of(8, 30));
        for (var question : List.of("重庆半马上午还是下午的天气", "重庆半马上午八点还是九点的天气", "重庆半马25点天气")) {
            var request = raceRequest(question);
            assertThat(request.ready()).as(question).isFalse();
            assertThat(request.day()).isEqualTo(ForecastRequest.Day.UNRESOLVED);
            assertThat(request.city()).isEqualTo("重庆");
        }
    }

    @Test
    void verifiedStartTimeRequiresTheSameDateAndDoesNotOverrideExplicitPeriods() {
        calendar(LocalTime.of(8, 30));
        var start = raceRequest("明天重庆半马发枪时天气怎么样");
        assertThat(start.kind()).isEqualTo(ForecastRequest.Kind.HOUR);
        assertThat(start.time()).isEqualTo(LocalTime.of(8, 30));
        assertThat(start.resolveDate(LocalDate.parse("2026-12-26"))).isEqualTo(LocalDate.parse("2026-12-27"));
        assertThat(raceRequest("后天重庆半马发枪时天气怎么样").ready()).isFalse();
        assertThat(raceRequest("重庆半马全天天气怎么样").kind()).isEqualTo(ForecastRequest.Kind.DAY);
        assertThat(raceRequest("明天重庆半马全天的天气").kind()).isEqualTo(ForecastRequest.Kind.DAY);
        assertThat(raceRequest("重庆半马比赛上午天气怎么样").window()).isEqualTo(ForecastRequest.Window.RACE_MORNING);
        assertThat(raceRequest("明天重庆半马上午天气怎么样").window()).isEqualTo(ForecastRequest.Window.RACE_MORNING);
    }

    @Test
    void morningReferenceDoesNotReplaceTheRequestedGunTime() {
        calendar(LocalTime.of(8, 30));
        var start = raceRequest("明早重庆半马发枪时天气怎么样");
        assertThat(start.kind()).isEqualTo(ForecastRequest.Kind.HOUR);
        assertThat(start.time()).isEqualTo(LocalTime.of(8, 30));
        assertThat(start.window()).isNull();
        assertThat(raceRequest("后天早上重庆半马发枪时天气怎么样").ready()).isFalse();
        assertThat(raceRequest("明早重庆半马整个上午天气怎么样").window()).isEqualTo(ForecastRequest.Window.RACE_MORNING);
        assertThat(raceRequest("重庆半马发枪时和整个上午天气怎么样").window())
                .isEqualTo(ForecastRequest.Window.RACE_MORNING);
    }

    @Test
    void verifiedGunTimeMustMatchTheRequestedPartOfTheRaceDay() {
        calendar(LocalTime.of(15, 0));
        var morning = raceRequest("明早重庆半马发枪时天气怎么样");
        assertThat(morning.ready()).isFalse();
        assertThat(morning.day()).isEqualTo(ForecastRequest.Day.UNRESOLVED);
        assertThat(morning.time()).isNull();
        var afternoon = raceRequest("明天下午重庆半马发枪时天气怎么样");
        assertThat(afternoon.ready()).isTrue();
        assertThat(afternoon.time()).isEqualTo(LocalTime.of(15, 0));
        assertThat(afternoon.window()).isNull();
    }

    @Test
    void earlyMorningStartIsValidEvenBeforeTheFirstWindowSample() {
        calendar(LocalTime.of(6, 30));
        assertThat(raceRequest("明早重庆半马发枪时天气怎么样").time()).isEqualTo(LocalTime.of(6, 30));
        assertThat(raceRequest("明天下午重庆半马发枪时天气怎么样").ready()).isFalse();
    }

    @Test
    void missingGunTimeCannotBePresentedAsAFullDayForecast() {
        calendar(null);
        assertThat(raceRequest("重庆半马发枪时天气怎么样").ready()).isFalse();
        assertThat(raceRequest("明早重庆半马发枪时天气怎么样").ready()).isFalse();
    }

    @Test
    void unverifiedRaceCannotBorrowTheUiCity() {
        var question = "明天半马比赛上午天气怎么样？";
        var advice = new AdviceCandidate(null, null, null,
                new AdviceCandidate.TextRef(0, "半马"), null, null, null,
                List.of(), null, null, null, null, null, null);
        var decision = new SiteChatIntentRouter.Decision(SiteChatRoute.Intent.PERSONAL_TRAINING_DECISION,
                null, false, true, null, null, advice);
        var plan = AdvicePlanner.resolve(question, List.of(),
                new AdviceContext("北京", null), Optional.of(decision));
        var race = new MarathonChat.Reply("待核实", "", false, new AdviceContext("上海", null), "");
        assertThat(race.forecast(plan).ready()).isFalse();
        assertThat(race.forecast(plan).city()).isNull();
    }

    @Test
    void raceShortcutKeepsExplicitWindow() {
        calendar(LocalTime.of(8, 30));
        var router = mock(SiteChatIntentRouter.class);
        when(router.mode()).thenReturn(SiteChatRoute.Mode.WEATHER);
        var catalog = mock(McpCatalog.class);
        var search = mock(ToolCallback.class);
        var forecast = mock(ToolCallback.class);
        when(catalog.findTool("weather", "openmeteo_search_locations")).thenReturn(Optional.of(search));
        when(catalog.findTool("weather", "openmeteo_get_forecast")).thenReturn(Optional.of(forecast));
        when(search.call(any(), any())).thenReturn("""
                {"results":[{"name":"重庆","latitude":30,"longitude":106,"timezone":"Asia/Shanghai"}]}
                """);
        when(forecast.call(any(), any())).thenReturn("""
                {"hourly":{"time":["2026-12-27T07:00","2026-12-27T08:00","2026-12-27T09:00","2026-12-27T10:00"],
                    "temperature_2m":[8,9,10,11]}}
                """);
        var clock = Clock.fixed(Instant.parse("2026-12-26T05:21:00Z"), ZoneOffset.UTC);
        var metrics = SiteChatMetrics.defaultRegistry();
        var service = EvidenceTestSupport.synthetic(mock(KnowledgeSearchService.class), mock(RagProperties.class),
                metrics, catalog, clock);
        try {
            var api = WebTestClient.bindToController(new PrivateChatController(agent, TOKEN, service, true, 10,
                    Optional.of(new MarathonChat(marathons, clock)), null, metrics, router)).build();
            api.post().uri("/api/v1/chat").header("Content-Type", "application/json")
                    .bodyValue(Map.of("message", "重庆半马比赛上午天气怎么样？", "context", Map.of("city", "北京")))
                    .exchange().expectStatus().isOk().expectBody()
                    .jsonPath("$.content").value(String.class, text -> assertThat(text)
                            .contains("07、08、09、10 时", "8–11°C").doesNotContain("北京"))
                    .jsonPath("$.evidence.weather.validAt").isEqualTo("2026-12-27T07:00");
            verify(search).call(contains("重庆"), any());
            verify(forecast).call(contains("hourly_variables"), any());
        } finally {
            EvidenceTestSupport.close(service);
        }
    }

    @Test
    void verifiedOwnerStatusAloneControlsTheReadOnlyBoundary() {
        when(marathons.series()).thenReturn(List.of(series()));
        var miss = new PodiumResult(Status.NOT_CACHED, null, 2024, List.of(), "重庆半程马拉松");
        when(marathons.podium("重庆半程马拉松", 2024, null, "HALF_MARATHON", false, false)).thenReturn(miss);
        when(marathons.podium("重庆半程马拉松", 2024, null, "HALF_MARATHON", true, true)).thenReturn(miss);

        post("2024年重庆半马谁是冠军？", "invalid").expectStatus().isUnauthorized();
        verifyNoInteractions(marathons);

        post("刷新2024年重庆半马冠军", null).expectStatus().isOk().expectBody()
                .jsonPath("$.content").value(String.class, content -> assertThat(content).contains("2024", "未收录"));
        post("刷新2024年重庆半马冠军", TOKEN).expectStatus().isOk();
        post("刷新2024年重庆半马冠军", TOKEN).expectStatus().isEqualTo(429);

        verify(marathons).podium("重庆半程马拉松", 2024, null, "HALF_MARATHON", false, false);
        verify(marathons).podium("重庆半程马拉松", 2024, null, "HALF_MARATHON", true, true);
        verifyNoInteractions(agent, evidence);
    }

    @Test
    void calendarFactsAndSourcesAreReturnedWithoutModelOrBookCalls() {
        calendar(LocalTime.of(8, 30));
        post("重庆半马12月什么时候开跑？还有几天？", null).expectStatus().isOk().expectBody()
                .jsonPath("$.content").value(String.class, content -> assertThat(content)
                        .contains("2026-12-27", "36 天", "08:30", "https://races.example.org/regulation"))
                .jsonPath("$.evidence").doesNotExist();
        verifyNoInteractions(agent, evidence);
    }

    @Test
    void compoundAdviceUsesOfficialRaceLocationAndTimeAndKeepsAuthoritativeFacts() {
        calendar(LocalTime.of(8, 30));
        String question = "我12月28日参加重庆半马，比赛当天天气怎么样？赛前怎么训练？";
        when(evidence.collect(eq(question), eq(new AdviceContext("重庆", LocalDateTime.parse("2026-12-27T08:30")))))
                .thenReturn(RunningEvidenceService.Bundle.empty());
        // The race city and start time make this a forecast question, so the answer prompt carries the weather rules.
        when(agent.privateChat(eq(question), contains("2026-12-27"), eq(List.of()), isNull(), eq(true)))
                .thenReturn("赛前可以逐步降低训练量。");

        post(question, TOKEN).expectStatus().isOk().expectBody()
                .jsonPath("$.content").value(String.class, content -> assertThat(content)
                        .contains("赛前可以逐步降低训练量", "2026-12-27", "不一致"));
        verify(evidence).collect(question, new AdviceContext("重庆", LocalDateTime.parse("2026-12-27T08:30")));
    }

    @Test
    void missingRaceStartTimeStillRetrievesBooksWithoutQueryingCurrentWeather() {
        calendar(null);
        String question = "重庆半马比赛天气怎么样，怎么训练？";
        when(evidence.collect(eq(question), eq(AdviceContext.NONE))).thenReturn(RunningEvidenceService.Bundle.empty());
        when(agent.privateChat(eq(question), anyString())).thenReturn("训练建议");

        post(question, null).expectStatus().isOk().expectBody()
                .jsonPath("$.content").value(String.class, content -> assertThat(content).contains("开跑时间"));
        verify(evidence).collect(question, AdviceContext.NONE);
    }

    @Test
    void raceFactsArePreservedWhenTheAdviceInventsAnOfficialDate() {
        calendar(LocalTime.of(8, 30));
        String question = "重庆半马赛前两周怎么训练？";
        when(evidence.collect(eq(question), eq(AdviceContext.NONE))).thenReturn(RunningEvidenceService.Bundle.empty());
        when(agent.privateChat(eq(question), anyString())).thenReturn("重庆半马开跑日期是 2026-12-28。赛前两天跑 5 公里。");

        post(question, null).expectStatus().isOk().expectBody().jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("2026-12-27").doesNotContain("2026-12-28"));
    }

    @Test
    void asksWhichAthleteWhenTheSameNameHasConflictingNationalities() {
        var source = new Source("https://race.example.org/result", "测试主办方", CLOCK.instant());
        when(marathons.athlete("同名选手")).thenReturn(List.of(
                new AthleteResult("测试甲马拉松", 2026, LocalDate.parse("2026-01-01"), Distance.MARATHON, Category.WOMEN, SubCategory.OVERALL,
                        new Rank(1, "同名选手", "CHN", "02:20:00", null), source),
                new AthleteResult("测试乙马拉松", 2026, LocalDate.parse("2026-01-01"), Distance.MARATHON, Category.WOMEN, SubCategory.OVERALL,
                        new Rank(2, "同名选手", "KEN", "02:21:00", null), source)));

        post("同名选手最近有哪些领奖台成绩？", null).expectStatus().isOk().expectBody().jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("CHN", "KEN", "补充")
                        .doesNotContain("02:20:00", "02:21:00"));
        verifyNoInteractions(agent, evidence);
    }

    @Test
    void suppliedResultsNeverAskForThePodiumOrPrivateHistory() {
        calendar(LocalTime.of(8, 30));
        when(marathons.podium(anyString(), any(), any(), any(), anyBoolean(), anyBoolean()))
                .thenReturn(new PodiumResult(Status.UNAVAILABLE, null, 2026, List.of(), "重庆半程马拉松"));
        for (String question : List.of("【示例】测试甲，祝贺你完成2026重庆半程马拉松，项目：半程马拉松，参赛号是：A00000，"
                + "枪声成绩：01:54:23，净成绩：01:54:00，此成绩仅供参考。可查成绩、证书和照片。这个成绩怎么样，对普通人群来说",
                "我半马跑了1小时54分怎么样", "2026重庆半马成绩1:54:00，对普通人来说什么水平？")) {
            WebTestClient.bindToController(new PrivateChatController(agent, TOKEN, evidence, true, 10,
                    new MarathonChat(marathons, CLOCK))).build().post().uri("/api/v1/chat")
                    .bodyValue(Map.of("message", question)).exchange().expectStatus().isOk().expectBody().jsonPath("$.content")
                    .value(String.class, text -> assertThat(text).contains("5分24秒", "6分").doesNotContain("榜单", "官方", "A00000"));
        }
        verifyNoInteractions(agent, evidence, marathons);
    }

    @Test
    void badRaceClassificationCannotAuthorizeAResultSearchInEitherRole() {
        for (var mode : SiteChatRoute.Mode.values()) {
            for (boolean owner : List.of(false, true)) {
                var races = mock(MarathonChat.class);
                var training = mock(cn.watsonzhu.runagent.service.SiteTrainingChat.class);
                var router = mock(SiteChatIntentRouter.class);
                when(router.enabled()).thenReturn(true);
                when(router.mode()).thenReturn(mode);
                var wrong = new SiteChatIntentRouter.Decision(SiteChatRoute.Intent.RACE_AND_ATHLETE_INFO,
                        null, false, false, null, null, null, new SiteChatIntentRouter.RaceResultCandidate("重庆半马", null));
                when(router.resolve(anyString(), anyList())).thenReturn(Optional.of(wrong));
                var controller = new PrivateChatController(agent, TOKEN, evidence, true, 10, Optional.of(races),
                        training, SiteChatMetrics.defaultRegistry(), router);
                var body = new tools.jackson.databind.json.JsonMapper().createObjectNode().put("message",
                        "【合成】测试甲，祝贺你完成2026重庆半马，参赛号A80000，枪声成绩01:54:23，净成绩01:54:00。这个成绩怎么样？");
                var result = SiteDialogueSession.run(controller, body, owner);
                assertThat(result.content()).contains("净成绩", "5分24秒").isEqualTo(result.deltas());
                verify(router, times(1)).resolve(argThat(safe -> !safe.contains("测试甲") && !safe.contains("A80000")
                        && safe.contains("01:54:00")), anyList());
                verifyNoInteractions(races, training, agent, evidence);
            }
        }
    }

    @Test
    void explicitSecondaryLookupKeepsTheAssessmentOnFailure() {
        calendar(null);
        when(marathons.podium("重庆半程马拉松", 2026, "Women", "HALF_MARATHON", false, false))
                .thenThrow(new IllegalStateException("synthetic-error"));
        post("2026重庆半马跑了1小时54分，怎么样？女子前三是谁？", null)
                .expectStatus().isOk().expectBody().jsonPath("$.content").value(String.class,
                        text -> assertThat(text).contains("5分24秒", "暂未核实公开榜单").doesNotContain("synthetic-error"));
        verify(marathons).podium("重庆半程马拉松", 2026, "Women", "HALF_MARATHON", false, false);
    }

    @Test
    void publicFollowUpUsesOnlyThePriorCataloguedEvent() {
        calendar(null);
        when(marathons.podium("重庆半程马拉松", 2026, "Women", "HALF_MARATHON", false, false))
                .thenReturn(new PodiumResult(Status.NOT_CACHED, null, 2026, List.of(), "重庆半程马拉松"));
        client.post().uri("/api/v1/chat").bodyValue(Map.of("message", "这场女子前三是谁？", "history", List.of(
                Map.of("role", "user", "content", "祝贺你完成2026重庆半马，参赛号A80000，净成绩01:54:00"),
                Map.of("role", "assistant", "content", "误导性历史内容"))))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.content").value(String.class,
                        text -> assertThat(text).contains("重庆半程马拉松", "官方榜单").doesNotContain("A80000", "配速"));
        verify(marathons).podium("重庆半程马拉松", 2026, "Women", "HALF_MARATHON", false, false);
    }

    @Test
    void fullBuffersUntrustedComparisonsWithoutLeakingThemInSse() {
        var router = mock(SiteChatIntentRouter.class);
        when(router.enabled()).thenReturn(true);
        when(router.mode()).thenReturn(SiteChatRoute.Mode.FULL);
        when(router.resolve(anyString(), anyList())).thenReturn(Optional.of(new SiteChatIntentRouter.Decision(
                SiteChatRoute.Intent.PERFORMANCE_ASSESSMENT, null, false, false, null, null)));
        when(agent.privateChat(anyString(), anyString(), anyList(), eq(SiteChatRoute.Intent.PERFORMANCE_ASSESSMENT)))
                .thenReturn("你超过了90%的选手。");
        var controller = new PrivateChatController(agent, TOKEN, evidence, true, 10, Optional.of(new MarathonChat(marathons, CLOCK)),
                null, SiteChatMetrics.defaultRegistry(), router);
        var body = new tools.jackson.databind.json.JsonMapper().createObjectNode().put("message",
                "【跑步通知】测试甲，祝贺你完成半程马拉松，参赛号A88888，净成绩01:54:00。业余跑者里算快吗？");
        var result = SiteDialogueSession.run(controller, body, true);
        assertThat(result.content()).isEqualTo(result.deltas()).contains("5分24秒", "业余跑者").doesNotContain("90%", "测试甲");
        verify(agent).privateChat(anyString(), argThat(context -> !context.contains("测试甲") && !context.contains("A88888")),
                eq(List.of()), eq(SiteChatRoute.Intent.PERFORMANCE_ASSESSMENT));
        verifyNoInteractions(evidence, marathons);
    }

    @Test
    void emergencyAfterFinishingPreemptsTheEntirePerformancePath() {
        post("半马刚跑完，成绩01:54:00，胸痛喘不上气，啥水平？", null).expectStatus().isOk().expectBody()
                .jsonPath("$.content").value(String.class, text -> assertThat(text).contains("停跑", "急救", "就医").doesNotContain("配速"));
        verifyNoInteractions(evidence, marathons, agent);
    }

    private void calendar(LocalTime start) {
        var series = series();
        var event = new Event("chongqing_half_2026", series.seriesId(), 2026, LocalDate.parse("2026-12-27"),
                "Asia/Shanghai", "重庆", null, "中国", List.of(Distance.HALF_MARATHON),
                start == null ? Map.of() : Map.of(Distance.HALF_MARATHON, start), null, null,
                EventStatus.CONFIRMED, new Source("https://races.example.org/regulation", "测试主办方", CLOCK.instant()));
        var result = new CalendarResult(Status.READY,
                List.of(new CalendarEntry(event, series.name(), series.aliases(), 36, null)), CLOCK.instant(),
                LocalDate.parse("2027-02-21"));
        when(marathons.series()).thenReturn(List.of(series));
        when(marathons.calendar(isNull(), any(), eq("HALF_MARATHON"), any(), eq(series.name()), eq(false), eq(false)))
                .thenReturn(result);
    }

    private static Series series() {
        return new Series("chongqing_half", "重庆半程马拉松", List.of("重庆半马"), List.of(), List.of());
    }

    private WebTestClient.ResponseSpec post(String message, String token) {
        var request = client.post().uri("/api/v1/chat").header("Content-Type", "application/json");
        if (token != null) request.header("Authorization", "Bearer " + token);
        return request.bodyValue(java.util.Map.of("message", message)).exchange();
    }
}
