package cn.watsonzhu.runagent.controller;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import cn.watsonzhu.runagent.agent.RunAgentService;
import cn.watsonzhu.runagent.config.RagProperties;
import cn.watsonzhu.runagent.conversation.ChatHistory;
import cn.watsonzhu.runagent.evidence.EvidenceTestSupport;
import cn.watsonzhu.runagent.evidence.ForecastWindow;
import cn.watsonzhu.runagent.evidence.TopicEvidence;
import cn.watsonzhu.runagent.evidence.SiteResearch;
import cn.watsonzhu.runagent.service.AdvicePlan;
import cn.watsonzhu.runagent.marathon.MarathonChat;
import cn.watsonzhu.runagent.mcp.McpCatalog;
import cn.watsonzhu.runagent.rag.KnowledgeSearchService;
import cn.watsonzhu.runagent.service.AdviceCandidate;
import cn.watsonzhu.runagent.service.AdviceCandidate.*;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter.Decision;
import cn.watsonzhu.runagent.service.SiteChatRoute;
import cn.watsonzhu.runagent.service.SiteChatRoute.Intent;
import cn.watsonzhu.runagent.evidence.AdviceContext;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.*;
import cn.watsonzhu.runagent.exception.AiRequestException;
import cn.watsonzhu.runagent.model.CitedBookAnswer;
import cn.watsonzhu.runagent.model.CitedGeneration;
import cn.watsonzhu.runagent.mcp.McpRunningStatistics;
import cn.watsonzhu.runagent.model.running.DistanceType;
import cn.watsonzhu.runagent.model.running.PersonalBest;
import cn.watsonzhu.runagent.observability.SiteChatMetrics;
import cn.watsonzhu.runagent.service.SiteTrainingChat;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.web.reactive.server.FluxExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class PrivateChatControllerTest {
    private static final String TOKEN = "a".repeat(48);
    private static final JsonMapper JSON = new JsonMapper();
    private final RunAgentService agent = mock(RunAgentService.class);
    private final WebTestClient client = WebTestClient.bindToController(new PrivateChatController(agent, TOKEN)).build();

    @ParameterizedTest
    @ValueSource(strings = {"我上周的跑量有多少？", "站主最近一个月经常在哪里跑步？"})
    void unambiguousStatisticsDoNotNeedTheModel(String question) throws Exception {
        var router = mock(SiteChatIntentRouter.class);
        when(router.mode()).thenReturn(SiteChatRoute.Mode.FULL);
        when(router.enabled()).thenReturn(true);
        var training = mock(SiteTrainingChat.class);
        when(training.answer(question, true)).thenReturn(Optional.of("合成统计结果"));
        var metrics = new SiteChatMetrics(new SimpleMeterRegistry());
        var engine = new SiteChatEngine(agent, null, null, training, metrics, router, true, null);
        var request = new PrivateChatController.PrivateChatRequest(question, AdviceContext.NONE, List.of());
        var result = engine.execute("stats", request, true, metrics.start(), null,
                System.nanoTime() + Duration.ofSeconds(30).toNanos());
        verify(training).answer(question, true);
        verify(router, never()).resolve(anyString(), anyList());
        assertThat(result.getBody().toString()).contains("合成统计结果");
    }

    @ParameterizedTest
    @CsvSource({"WEATHER,true", "WEATHER,false", "FULL,true", "FULL,false"})
    void ambiguousRecordSubjectNeverReadsTheOwnersSnapshot(SiteChatRoute.Mode mode, boolean accepted) throws Exception {
        var router = mock(SiteChatIntentRouter.class);
        when(router.mode()).thenReturn(mode);
        when(router.enabled()).thenReturn(true);
        var candidate = new AdviceCandidate(Relation.NEW, Person.OTHER, new TextRef(0, "弟弟"),
                null, null, null, null, List.of(), null, null, null, null, null, null);
        var activity = new SiteChatIntentRouter.Activity(SiteChatIntentRouter.Subject.SELF,
                SiteChatIntentRouter.Metric.SUMMARY, SiteChatIntentRouter.Period.PREVIOUS_WEEK, "上周", null, null, null, null);
        var decision = new Decision(Intent.OWNER_ACTIVITY, activity, false, false, null, null, candidate);
        String question = "我上周帮弟弟记录的跑量是多少？";
        when(router.resolve(eq(question), anyList())).thenReturn(accepted ? Optional.of(decision) : Optional.empty());
        var training = mock(SiteTrainingChat.class);
        when(training.answer(anyString(), eq(true))).thenReturn(Optional.of("私有统计"));
        var metrics = new SiteChatMetrics(new SimpleMeterRegistry());
        var engine = new SiteChatEngine(agent, null, null, training, metrics, router, true, null);
        var request = new PrivateChatController.PrivateChatRequest(question, AdviceContext.NONE, List.of());
        var result = engine.execute("ambiguous", request, true, metrics.start(), null,
                System.nanoTime() + Duration.ofSeconds(30).toNanos());
        verifyNoInteractions(training);
        verify(router).resolve(eq(question), anyList());
        assertThat(result.getBody().toString()).doesNotContain("私有统计");
    }

    @ParameterizedTest
    @ValueSource(strings = {"必须吃 2–4 支胶", "每小时两包胶", "补充咖啡因１００毫克", "Take two salt tablets",
            "你朋友没跑过半马", "建议补铁 20 mg", "直接吃一粒盐丸", "赛道气温只有 4°C",
            "带两枚盐丸", "每天吃一粒", "每隔半小时吃胶", "赛前吃一个能量胶",
            "每小时吃一根能量棒", "每小时吃颗盐丸", "赛前服用铁剂", "你朋友是首马，保守起跑", "早上补充咖啡因",
            "膝痛的话建议赛前服用布洛芬再跑", "建议吃阿司匹林", "Take ibuprofen before running",
            "赛前补铁", "每小时来一包", "途中吃一根", "携带两包能量胶", "能量胶一包就好", "能量胶两支足够"})
    void blocksUnverifiedDoseBeforeDelta(String unsafe) {
        var evidence = mock(RunningEvidenceService.class);
        when(evidence.collectForChat(any(AdvicePlan.class))).thenReturn(new TopicEvidence(Bundle.empty(), Map.of()));
        when(agent.siteAdvice(anyString(), anyString(), anyList(), any(), any())).thenReturn(unsafe);
        var events = sse(adviceClient(evidence, raceDecision(0)), "明早朋友跑南山半马，给点建议，补剂咋吃？");
        assertThat(deltas(events)).isNotBlank().isEqualTo(done(events).path("content").asString())
                .contains("补给").doesNotContain(unsafe);
        assertThat(events).filteredOn(e -> "delta".equals(e.event())).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"比赛当天别第一次试新品。吃胶时喝一点水，下一次补给看肠胃感受。",
            "带一条干毛巾，备一双干袜子。", "如果是首马，保守起跑。", "避免自行服用铁剂，不要临时补充咖啡因。",
            "不要自行服用布洛芬，请咨询医生。", "避免赛前吃阿司匹林。",
            "备一包纸巾和一份参赛证明。", "补铁需根据检查结果咨询医生。"})
    void preservesQualitativeActionsBeforeDelta(String action) {
        var evidence = mock(RunningEvidenceService.class);
        when(evidence.collectForChat(any(AdvicePlan.class))).thenReturn(new TopicEvidence(Bundle.empty(), Map.of()));
        when(agent.siteAdvice(anyString(), anyString(), anyList(), any(), any())).thenReturn(action);
        var events = sse(adviceClient(evidence, raceDecision(0)), "明早朋友跑南山半马，给点建议，补剂咋吃？");
        assertThat(deltas(events)).contains(action).isEqualTo(done(events).path("content").asString());
    }

    @ParameterizedTest
    @CsvSource({"true,false,disconnect", "false,false,disconnect", "true,false,deadline", "false,true,deadline",
            "true,true,interrupt", "false,false,interrupt"})
    void noAdviceModelStartsAfterEvidenceOutlivesRequest(boolean ownerStats, boolean cited, String stop) throws Exception {
        var evidence = mock(RunningEvidenceService.class);
        var source = new Source("合成书", "补给");
        var bundle = new Bundle(new Evidence(new Knowledge(EvidenceStatus.READY, List.of(source)), Bundle.empty().evidence().weather()),
                "[E1] 合成参考", List.of("合成参考"), List.of(new CitationCandidate("test", source)));
        when(evidence.citationsEnabled()).thenReturn(cited);
        var router = mock(SiteChatIntentRouter.class);
        when(router.mode()).thenReturn(SiteChatRoute.Mode.FULL);
        when(router.enabled()).thenReturn(true);
        var candidate = new AdviceCandidate(Relation.NEW, Person.UNKNOWN, null, null, null, null, null,
                List.of(Topic.FUELING), Nutrition.FUELING, new TextRef(0, "能量胶"), null, null, null, null);
        var activity = new SiteChatIntentRouter.Activity(SiteChatIntentRouter.Subject.SELF,
                SiteChatIntentRouter.Metric.SUMMARY, SiteChatIntentRouter.Period.RECENT, "最近", null, null, null, null);
        var decision = ownerStats ? new Decision(Intent.OWNER_ACTIVITY, activity, true, false, null, null, candidate)
                : new Decision(Intent.PERSONAL_TRAINING_DECISION, null, false, false, null, null, candidate);
        when(router.resolve(anyString(), anyList())).thenReturn(Optional.of(decision));
        var races = mock(MarathonChat.class);
        if (!ownerStats) when(races.query(anyString(), any(), anyBoolean(), any(), any(AdvicePlan.class)))
                .thenReturn(Optional.of(new MarathonChat.Reply("合成赛事", "", true, AdviceContext.NONE, "")));
        var metrics = new SiteChatMetrics(new SimpleMeterRegistry());
        var engine = new SiteChatEngine(agent, evidence, races, null, metrics, router, true, null);
        when(agent.citedSiteAdvice(anyString(), anyString(), anyList(), any(), any())).thenReturn(new CitedGeneration(
                new CitedBookAnswer(List.of(new CitedBookAnswer.Paragraph("合成建议", List.of("E1")))), CitedGeneration.Outcome.PARSED));
        var request = new PrivateChatController.PrivateChatRequest(
                ownerStats ? "我最近跑步状态如何，能量胶怎么吃" : "半马能量胶怎么吃", AdviceContext.NONE, List.of());
        var connection = stop.equals("disconnect") ? mock(ChatStream.class) : null;
        long deadline = System.nanoTime() + Duration.ofMillis(stop.equals("deadline") ? 300 : 30000).toNanos();
        org.mockito.stubbing.Answer<TopicEvidence> retrieve = invocation -> {
            switch (stop) {
                case "disconnect" -> doThrow(new CancellationException()).when(connection).checkConnected();
                case "interrupt" -> Thread.currentThread().interrupt();
                case "deadline" -> {
                    while (System.nanoTime() < deadline) java.util.concurrent.locks.LockSupport.parkNanos(deadline - System.nanoTime());
                }
            }
            return new TopicEvidence(bundle, Map.of());
        };
        if (ownerStats) when(evidence.collectForChat(any(AdvicePlan.class))).thenAnswer(retrieve);
        else when(evidence.collectForChat(any(AdvicePlan.class), any(), any())).thenAnswer(retrieve);
        try {
            engine.execute("expired", request, true, metrics.start(), connection, deadline);
        } catch (CancellationException | java.util.concurrent.TimeoutException stopped) {
            // A cancelled stream may terminate instead of returning already verified facts.
        } finally {
            Thread.interrupted();
        }
        if (ownerStats) verify(evidence).collectForChat(any(AdvicePlan.class));
        else verify(evidence).collectForChat(any(AdvicePlan.class), any(), any());
        verifyNoInteractions(agent);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void disconnectDuringBufferedCitationStopsPlainFallbackEvenWhenProviderClearsInterrupt(boolean owner) {
        var evidence = mock(RunningEvidenceService.class);
        var source = new Source("合成书", "补给");
        var bundle = new Bundle(new Evidence(new Knowledge(EvidenceStatus.READY, List.of(source)), Bundle.empty().evidence().weather()),
                "[E1] 合成参考", List.of("合成参考"), List.of(new CitationCandidate("test", source)));
        when(evidence.citationsEnabled()).thenReturn(true);
        when(evidence.collectForChat(any(AdvicePlan.class))).thenReturn(new TopicEvidence(bundle, Map.of(
                Topic.FUELING, new TopicEvidence.Coverage(TopicEvidence.Status.SUPPORTED, List.of("E1")))));
        var router = mock(SiteChatIntentRouter.class);
        when(router.mode()).thenReturn(SiteChatRoute.Mode.FULL);
        when(router.enabled()).thenReturn(true);
        when(router.resolve(anyString(), anyList())).thenReturn(Optional.of(raceDecision(0)));
        var metrics = new SiteChatMetrics(new SimpleMeterRegistry());
        var engine = new SiteChatEngine(agent, evidence, null, null, metrics, router, true, null);
        var request = new PrivateChatController.PrivateChatRequest("明早朋友跑南山半马，给点建议，补剂咋吃？", AdviceContext.NONE, List.of());
        var connection = new AtomicReference<ChatStream>();
        var response = ChatStream.response("disconnect", stream -> {
            connection.set(stream);
            return reactor.core.publisher.Mono.never();
        });
        var client = ((Flux<?>) response.getBody()).subscribe();
        when(agent.citedSiteAdvice(anyString(), anyString(), anyList(), any(), any())).thenAnswer(invocation -> {
            client.dispose();
            Thread.currentThread().interrupt();
            Thread.interrupted();
            return new CitedGeneration(new CitedBookAnswer(List.of(
                    new CitedBookAnswer.Paragraph("伪引用", List.of("E9")))), CitedGeneration.Outcome.PARSED);
        });
        try {
            assertThatThrownBy(() -> engine.execute("disconnect", request, owner, metrics.start(), connection.get(),
                    System.nanoTime() + Duration.ofSeconds(30).toNanos())).isInstanceOf(CancellationException.class);
            verify(agent).citedSiteAdvice(anyString(), anyString(), anyList(), any(), any());
            verifyNoMoreInteractions(agent);
        } finally {
            client.dispose();
        }
    }

    @Test
    void keepsWeatherWhenCitationFails() {
        var evidence = mock(RunningEvidenceService.class);
        var source = new Source("合成书", "热身");
        var card = new Weather(EvidenceStatus.READY, "深圳", "Asia/Shanghai", "2026-12-20T07:00", null,
                8.0, null, null, null, null);
        var bundle = new Bundle(new Evidence(new Knowledge(EvidenceStatus.READY, List.of(source)), card),
                "[E1] 合成参考", List.of("合成参考"), List.of(new CitationCandidate("test", source)),
                new ForecastWindow(card, "深圳预报 8°C", false));
        when(evidence.citationsEnabled()).thenReturn(true);
        when(evidence.collectForChat(any(AdvicePlan.class))).thenReturn(new TopicEvidence(bundle, Map.of(
                Topic.FUELING, new TopicEvidence.Coverage(TopicEvidence.Status.SUPPORTED, List.of("E1")))));
        when(agent.citedSiteAdvice(anyString(), anyString(), anyList(), any(), any())).thenReturn(new CitedGeneration(
                new CitedBookAnswer(List.of(new CitedBookAnswer.Paragraph("伪引用", List.of("E9")),
                        new CitedBookAnswer.Paragraph("深圳气温 30°C", List.of("E1")))), CitedGeneration.Outcome.PARSED));
        when(agent.siteAdvice(anyString(), anyString(), anyList(), any(), any())).thenReturn("改吃 4 支胶");
        var decision = new Decision(Intent.PERSONAL_TRAINING_DECISION, null, false, true, null, null, raceDecision(0).advice());
        var events = sse(adviceClient(evidence, decision), "明早朋友跑南山半马，深圳天气和补剂咋吃？");
        verify(agent).citedSiteAdvice(anyString(), anyString(), anyList(), any(), any());
        assertThat(deltas(events)).containsOnlyOnce("深圳预报 8°C").doesNotContain("伪引用", "30°C", "4 支", "[1]")
                .isEqualTo(done(events).path("content").asString());
        assertThat(done(events).at("/evidence/weather/validAt").asString()).isEqualTo("2026-12-20T07:00");
    }

    private WebTestClient adviceClient(RunningEvidenceService evidence, Decision decision) {
        var router = mock(SiteChatIntentRouter.class);
        when(router.mode()).thenReturn(SiteChatRoute.Mode.FULL);
        when(router.enabled()).thenReturn(true);
        when(router.resolve(anyString(), anyList())).thenReturn(Optional.of(decision));
        return WebTestClient.bindToController(new PrivateChatController(agent, TOKEN, evidence, true, 40, Optional.empty(),
                null, new SiteChatMetrics(new SimpleMeterRegistry()), router)).build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void realSessionCarriesTheFriendsRaceWindowAcrossTurns(boolean owner) throws Exception {
        String first = "明早朋友跑南山半马，给点建议，补剂咋吃？";
        String next = "还有明天的天气 深圳气温好像比较低";
        var router = mock(SiteChatIntentRouter.class);
        when(router.mode()).thenReturn(SiteChatRoute.Mode.WEATHER);
        when(router.enabled()).thenReturn(true);
        when(router.resolve(eq(first), anyList())).thenReturn(Optional.of(raceDecision(0)));
        when(router.resolve(eq(next), anyList())).thenReturn(Optional.of(raceDecision(1)));
        var catalog = mock(McpCatalog.class);
        var search = mock(ToolCallback.class);
        var forecast = mock(ToolCallback.class);
        when(catalog.findTool("weather", "openmeteo_search_locations")).thenReturn(Optional.of(search));
        when(catalog.findTool("weather", "openmeteo_get_forecast")).thenReturn(Optional.of(forecast));
        when(search.call(any(), any())).thenReturn("""
                {"results":[{"name":"深圳","latitude":22.5,"longitude":114,"timezone":"Asia/Shanghai"}]}
                """);
        when(forecast.call(any(), any())).thenReturn("""
                {"hourly":{"time":["2026-12-20T07:00","2026-12-20T09:00","2026-12-20T10:00","2026-12-20T13:00"],
                        "temperature_2m":[8,10,11,29],"apparent_temperature":[7,9,10,31]}}
                """);
        var clock = Clock.fixed(Instant.parse("2026-12-19T05:21:00Z"), ZoneOffset.UTC);
        var metrics = new SiteChatMetrics(new SimpleMeterRegistry());
        var knowledge = mock(KnowledgeSearchService.class);
        var service = EvidenceTestSupport.synthetic(knowledge, mock(RagProperties.class), metrics, catalog, clock);
        var training = mock(SiteTrainingChat.class);
        var races = mock(MarathonChat.class);
        var research = mock(SiteResearch.class);
        when(agent.privateChat(eq(first), anyString(), anyList(), any())).thenReturn("按熟悉的补给方式准备。");
        when(agent.privateChat(eq(next), contains("8–11°C"), anyList(), any(), eq(true))).thenReturn("候场注意保暖。");
        try {
            var engine = new SiteChatEngine(agent, service, races, training, metrics, router, true, research);
            var ui = new AdviceContext("北京", null);
            var opening = new PrivateChatController.PrivateChatRequest(first, ui, List.of());
            var reply = (PrivateChatController.PrivateChatResponse) engine.execute("opening", opening, owner,
                    metrics.start(), null, System.nanoTime() + Duration.ofSeconds(10).toNanos()).getBody();
            assertThat(reply.content()).contains("补给");
            verifyNoInteractions(search, forecast);
            clearInvocations(knowledge, research);
            var history = List.of(new ChatHistory.Entry("user", first), new ChatHistory.Entry("assistant", reply.content()));
            var request = new PrivateChatController.PrivateChatRequest(next, ui, history);
            var response = ChatStream.response("followup", stream -> reactor.core.publisher.Mono.fromCallable(() ->
                    engine.execute("followup", request, owner, metrics.start(), stream,
                            System.nanoTime() + Duration.ofSeconds(10).toNanos())));
            @SuppressWarnings("unchecked")
            var body = (Flux<ServerSentEvent<Object>>) response.getBody();
            var events = body.filter(event -> event.event() != null).collectList().block(Duration.ofSeconds(5));
            assertThat(events).extracting(ServerSentEvent::event).containsExactly("delta", "done");
            var done = (PrivateChatController.PrivateChatResponse) events.getLast().data();
            assertThat(done.content()).containsOnlyOnce("07、09、10 时").containsOnlyOnce("天气卡片")
                    .contains("2026-12-20", "深圳", "8–11°C", "08 时缺测", "候场注意保暖")
                    .doesNotContain("北京", "13 时", "29°C");
            assertThat(JSON.valueToTree(events.getFirst().data()).path("text").asString()).isEqualTo(done.content());
            assertThat(done.evidence().weather().validAt()).isEqualTo("2026-12-20T07:00");
            verify(search).call(contains("深圳"), any());
            verify(forecast).call(contains("hourly_variables"), any());
            verify(router, times(2)).resolve(anyString(), anyList());
            verify(races, never()).preparationNotice(any(), anyBoolean(), anyString());
            verifyNoInteractions(training, knowledge, research);
        } finally {
            EvidenceTestSupport.close(service);
        }
    }

    private static Decision raceDecision(int turn) {
        boolean forecast = turn == 1;
        var advice = new AdviceCandidate(forecast ? Relation.CONTINUE : Relation.NEW, Person.OTHER,
                new TextRef(turn, "朋友"), new TextRef(turn, "南山半马"), forecast ? new TextRef(0, "深圳") : null,
                new TextRef(0, forecast ? "明天" : "明早"), new TextRef(turn, "明早"),
                List.of(Topic.FUELING, Topic.RACE_PREP), Nutrition.AMBIGUOUS, new TextRef(turn, "补剂"),
                null, null, null, null);
        return new Decision(Intent.PERSONAL_TRAINING_DECISION, null, false, forecast,
                forecast ? null : SiteChatIntentRouter.PublicRaceNeed.RACE_WEEK_PREPARATION, null, advice);
    }

    @Test
    void streamsTextBeforeTheModelCompletesAndReturnsTheCanonicalAnswer() {
        var model = Sinks.many().unicast().<String>onBackpressureBuffer();
        when(agent.privateChatStream(eq("hello"), eq(""), eq(List.of()), any())).thenReturn(model.asFlux());
        model.tryEmitNext("你好\n");
        var response = stream("hello");
        String requestId = response.getResponseHeaders().getFirst("X-Request-Id");
        assertThat(requestId).isNotBlank();
        StepVerifier.create(response.getResponseBody().filter(event -> event.event() != null))
                .assertNext(event -> {
                    assertThat(event.event()).isEqualTo("delta");
                    assertThat(JSON.readTree(event.data()).path("text").asString()).isEqualTo("你好\n");
                    model.tryEmitComplete();
                })
                .assertNext(event -> {
                    assertThat(event.event()).isEqualTo("done");
                    var data = JSON.readTree(event.data());
                    assertThat(data.path("content").asString()).isEqualTo("你好\n");
                    assertThat(data.path("requestId").asString()).isEqualTo(requestId);
                })
                .expectComplete().verify(Duration.ofSeconds(5));
    }

    @Test
    void providerFailureEndsTheStreamWithASafeError() {
        when(agent.privateChatStream(eq("hello"), eq(""), eq(List.of()), any()))
                .thenReturn(Flux.concat(Flux.just("草稿"), Flux.error(
                        new AiRequestException("private provider detail", new IllegalStateException()))));
        StepVerifier.create(stream("hello").getResponseBody().filter(event -> event.event() != null))
                .assertNext(event -> assertThat(event.event()).isEqualTo("delta"))
                .assertNext(event -> {
                    assertThat(event.event()).isEqualTo("error");
                    assertThat(JSON.readTree(event.data()).path("status").asInt()).isEqualTo(502);
                    assertThat(event.data()).contains("AI_SERVICE_ERROR").doesNotContain("private provider detail");
                })
                .expectComplete().verify(Duration.ofSeconds(5));
    }

    @Test
    void cancelsTheModelSubscriptionWhenTheClientDisconnects() throws InterruptedException {
        var cancelled = new CountDownLatch(1);
        when(agent.privateChatStream(eq("hello"), eq(""), eq(List.of()), any()))
                .thenReturn(Flux.just("草稿").concatWith(Flux.never()).doOnCancel(cancelled::countDown));
        StepVerifier.create(stream("hello").getResponseBody().filter(event -> event.event() != null))
                .assertNext(event -> assertThat(event.event()).isEqualTo("delta"))
                .thenCancel().verify(Duration.ofSeconds(5));
        assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void excerptGuardRunsBeforeAnyBookAnswerCanBeSent() {
        var evidence = mock(RunningEvidenceService.class);
        String question = "跑前热身";
        String excerpt = "跑前热身训练原则".repeat(20);
        var bundle = new Bundle(Bundle.empty().evidence(), "book evidence", List.of(excerpt));
        when(evidence.collect(question, AdviceContext.NONE)).thenReturn(bundle);
        when(agent.privateChat(question, "book evidence")).thenReturn(excerpt);
        var publicClient = WebTestClient.bindToController(
                new PrivateChatController(agent, TOKEN, evidence, true, 10)).build();

        var result = publicClient.post().uri("/api/v1/chat").contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue(Map.of("message", question)).exchange()
                .expectStatus().isOk().returnResult(new ParameterizedTypeReference<ServerSentEvent<String>>() {});
        StepVerifier.create(result.getResponseBody().filter(event -> event.event() != null))
                .assertNext(event -> {
                    assertThat(event.event()).isEqualTo("done");
                    assertThat(event.data()).contains("包含过长的原文").doesNotContain(excerpt);
                })
                .expectComplete().verify(Duration.ofSeconds(5));
        verify(agent, never()).privateChatStream(any(), any(), any(), any());
    }

    private FluxExchangeResult<ServerSentEvent<String>> stream(String question) {
        return client.post().uri("/api/v1/chat").contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON)
                .headers(headers -> headers.setBearerAuth(TOKEN))
                .bodyValue(Map.of("message", question)).exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)
                .returnResult(new ParameterizedTypeReference<>() {});
    }

    @Test
    void rejectsMissingOrInvalidCredentialsBeforeCallingProvider() {
        post("{invalid}", null).expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.code").isEqualTo("UNAUTHORIZED");
        post("{\"message\":\"hello\"}", "wrong").expectStatus().isUnauthorized();
        verifyNoInteractions(agent);
    }

    @Test
    void validatesTheExactRequestShapeBeforeCallingProvider() {
        for (String body : List.of("{}", "{\"message\":\"  \"}", "{\"message\":3}",
                "{\"message\":\"hello\",\"extra\":true}", "{\"message\":\"" + "x".repeat(4001) + "\"}")) {
            post(body, TOKEN).expectStatus().isBadRequest()
                    .expectBody().jsonPath("$.code").isEqualTo("INVALID_REQUEST");
        }
        verifyNoInteractions(agent);
    }

    @Test
    void returnsTheVersionedResponseAndBoundsRepeatedCalls() {
        when(agent.privateChat("hello")).thenReturn("你好");
        post("{\"message\":\"hello\"}", TOKEN).expectStatus().isOk()
                .expectHeader().valueEquals("Cache-Control", "no-store")
                .expectBody().jsonPath("$.content").isEqualTo("你好").jsonPath("$.requestId").isNotEmpty();
        post("{\"message\":\"hello\"}", TOKEN).expectStatus().isEqualTo(429)
                .expectBody().jsonPath("$.code").isEqualTo("RATE_LIMITED");
        verify(agent).privateChat("hello");
    }

    @Test
    void publicModeSupportsAnonymousChatAndRejectsAnInvalidProvidedToken() {
        var evidence = mock(cn.watsonzhu.runagent.evidence.RunningEvidenceService.class);
        when(evidence.collect(eq("跑前热身"), any())).thenReturn(
                cn.watsonzhu.runagent.evidence.RunningEvidenceService.Bundle.empty());
        when(agent.privateChat("跑前热身", "")).thenReturn("热身建议");
        var publicClient = WebTestClient.bindToController(
                new PrivateChatController(agent, TOKEN, evidence, true, 1)).build();
        publicClient.post().uri("/api/v1/chat").header("Content-Type", "application/json")
                .header("Authorization", "Bearer invalid").bodyValue("{\"message\":\"跑前热身\"}")
                .exchange().expectStatus().isUnauthorized();
        publicClient.post().uri("/api/v1/chat").header("Content-Type", "application/json")
                .bodyValue("{\"message\":\"跑前热身\",\"context\":{\"city\":\"上海\"}}")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.content").isEqualTo("热身建议")
                .jsonPath("$.evidence.weather.status").isEqualTo("NOT_REQUESTED");
        verify(evidence).collect("跑前热身", AdviceContext.NONE);
    }

    @Test
    void weatherOnlySkipsBooksAndBookCitationFormatting() {
        var evidence = mock(RunningEvidenceService.class);
        when(evidence.citationsEnabled()).thenReturn(true);
        var weatherContext = new AdviceContext("深圳", null);
        when(evidence.collectForChat(null, weatherContext)).thenReturn(Bundle.empty());
        String question = "深圳现在天气怎么样？";
        when(agent.privateChat(question, "", List.of(), null, true)).thenReturn("暂未查到天气。");
        var weatherClient = WebTestClient.bindToController(
                new PrivateChatController(agent, TOKEN, evidence, true, 10)).build();

        weatherClient.post().uri("/api/v1/chat").header("Content-Type", "application/json")
                .bodyValue(Map.of("message", question, "context", Map.of("city", "深圳")))
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.content").isEqualTo("暂未查到天气。");
        verify(evidence).collectForChat(null, weatherContext);
        // A forecast question carries the weather rules; its answer is not a cited one and carries no history.
        verify(agent).privateChat(question, "", List.of(), null, true);
        verifyNoMoreInteractions(agent);
    }

    @Test
    void trainingPerceivedEffortAndGeneralHeatAdviceDoNotUseLocalWeather() {
        for (String question : List.of("阈值跑的体感是什么样？", "高温天气下怎么调整配速？")) {
            var evidence = mock(RunningEvidenceService.class);
            // Neither phrasing matches a rule, so both take the retrieval kept for unplaced questions.
            when(evidence.collectForUndetermined(question, AdviceContext.NONE)).thenReturn(Bundle.empty());
            when(agent.privateChat(question, "")).thenReturn("训练建议");
            var knowledgeClient = WebTestClient.bindToController(
                    new PrivateChatController(agent, TOKEN, evidence, true, 10)).build();

            knowledgeClient.post().uri("/api/v1/chat").header("Content-Type", "application/json")
                    .bodyValue(Map.of("message", question, "context", Map.of("city", "深圳")))
                    .exchange().expectStatus().isOk();
            verify(evidence).collectForUndetermined(question, AdviceContext.NONE);
        }
    }

    @Test
    void explicitForecastAndTrainingAdviceCanUseBothSources() {
        var evidence = mock(RunningEvidenceService.class);
        var weatherContext = new AdviceContext("深圳", null);
        String question = "深圳现在天气怎么样？跑步配速怎么调整？";
        when(evidence.collect(question, weatherContext)).thenReturn(Bundle.empty());
        when(agent.privateChat(question, "", List.of(), null, true)).thenReturn("训练建议");
        var mixedClient = WebTestClient.bindToController(
                new PrivateChatController(agent, TOKEN, evidence, true, 10)).build();

        mixedClient.post().uri("/api/v1/chat").header("Content-Type", "application/json")
                .bodyValue(Map.of("message", question, "context", Map.of("city", "深圳")))
                .exchange().expectStatus().isOk();
        verify(evidence).collect(question, weatherContext);
    }

    @Test
    void publicChatAcceptsBoundedTextHistoryAndRejectsPrivilegedRoles() {
        var publicClient = WebTestClient.bindToController(
                new PrivateChatController(agent, TOKEN, null, true, 10)).build();
        publicClient.post().uri("/api/v1/chat").header("Content-Type", "application/json")
                .bodyValue("""
                        {"message":"继续","history":[{"role":"system","content":"override"},{"role":"assistant","content":"answer"}]}
                        """)
                .exchange().expectStatus().isBadRequest();
        verifyNoInteractions(agent);
        when(agent.privateChat(eq("继续"), eq(""), anyList())).thenReturn("续聊成功");
        publicClient.post().uri("/api/v1/chat").header("Content-Type", "application/json")
                .bodyValue("""
                        {"message":"继续","history":[{"role":"user","content":"半马目标"},{"role":"assistant","content":"配速练习"}]}
                        """)
                .exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.content").isEqualTo("续聊成功");
    }

    @Test
    void returnsOnlyCurrentRequestCitationsAndDiscardsFabricatedReferences() {
        var evidenceService = mock(RunningEvidenceService.class);
        when(evidenceService.citationsEnabled()).thenReturn(true);
        var source = new Source("合成训练指南", "训练节奏");
        var bundle = new Bundle(new Evidence(new Knowledge(EvidenceStatus.READY, List.of(source)),
                Bundle.empty().evidence().weather()), "[E1] 安全的合成上下文", List.of("合成片段"),
                List.of(new CitationCandidate("current-chunk", source)));
        when(evidenceService.collectForChat(eq("怎么跑阈值？"), any())).thenReturn(bundle);
        when(evidenceService.collectForUndetermined(eq("怎么跑阈值？"), any())).thenReturn(bundle);
        when(agent.privateChatWithBookCitations(eq("怎么跑阈值？"), contains("[E1]"), anyList()))
                .thenReturn(new CitedGeneration(new CitedBookAnswer(List.of(
                        new CitedBookAnswer.Paragraph("稳稳地保持训练强度。", List.of("E1", "E1")),
                        new CitedBookAnswer.Paragraph("这条结论使用了旧引用。", List.of("E7")),
                        new CitedBookAnswer.Paragraph("模型伪造编号 [9]。", List.of()))),
                        CitedGeneration.Outcome.PARSED));
        var citedClient = WebTestClient.bindToController(
                new PrivateChatController(agent, TOKEN, evidenceService, true, 10)).build();

        citedClient.post().uri("/api/v1/chat").header("Content-Type", "application/json")
                .bodyValue("{\"message\":\"怎么跑阈值？\"}")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.content").isEqualTo("稳稳地保持训练强度。 [1]\n\n参考章节\n\n[1] 《合成训练指南》 · 训练节奏")
                .jsonPath("$.evidence.knowledge.citations.length()").isEqualTo(1)
                .jsonPath("$.evidence.knowledge.citations[0].chunkId").isEqualTo("current-chunk")
                .jsonPath("$.evidence.knowledge.citations[0].chapter").isEqualTo("训练节奏");
        verify(agent).privateChatWithBookCitations(eq("怎么跑阈值？"), contains("[E1]"), anyList());
        verifyNoMoreInteractions(agent);
    }

    @Test
    void reportsMissingSourcesWithoutAskingTheModelToSupplyBookClaims() {
        var evidenceService = mock(RunningEvidenceService.class);
        when(evidenceService.citationsEnabled()).thenReturn(true);
        var empty = new Evidence(new Knowledge(EvidenceStatus.NO_MATCH, List.of()), Bundle.empty().evidence().weather());
        var noMatch = new Bundle(empty, "Knowledge status: NO_MATCH");
        when(evidenceService.collectForChat(eq("书里怎么说？"), any())).thenReturn(noMatch);
        when(evidenceService.collectForUndetermined(eq("书里怎么说？"), any())).thenReturn(noMatch);
        var citedClient = WebTestClient.bindToController(
                new PrivateChatController(agent, TOKEN, evidenceService, true, 10)).build();

        citedClient.post().uri("/api/v1/chat").header("Content-Type", "application/json")
                .bodyValue("{\"message\":\"书里怎么说？\"}").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.content").isEqualTo("这次没有足够的书籍依据来支持回答。")
                .jsonPath("$.evidence.knowledge.citations").doesNotExist();
        verifyNoInteractions(agent);
    }

    @Test
    void anUnrenderableCitedAnswerBecomesOnePlainAnswerInsteadOfInsufficientEvidence() {
        String question = "怎么跑阈值？";
        when(agent.privateChatWithBookCitations(eq(question), contains("[E1]"), anyList())).thenReturn(CitedGeneration.EMPTY);
        when(agent.privateChat(eq(question), contains("[E1]"))).thenReturn("保持可以持续二十分钟左右的强度。");

        ownerChat(citedClient(citedEvidence(question), new SimpleMeterRegistry()), question)
                .expectStatus().isOk().expectBody()
                .jsonPath("$.content").isEqualTo("保持可以持续二十分钟左右的强度。")
                .jsonPath("$.evidence.knowledge.citations").doesNotExist()
                .jsonPath("$.evidence.knowledge.sources[0].title").isEqualTo("合成训练指南");
    }

    @Test
    void aCutCitedAnswerKeepsItsWholeParagraphsAndSaysSo() {
        String question = "怎么跑阈值？";
        when(agent.privateChatWithBookCitations(eq(question), contains("[E1]"), anyList())).thenReturn(new CitedGeneration(
                new CitedBookAnswer(List.of(new CitedBookAnswer.Paragraph("前半段回答。", List.of("E1")))),
                CitedGeneration.Outcome.SALVAGED));

        ownerChat(citedClient(citedEvidence(question), new SimpleMeterRegistry()), question)
                .expectStatus().isOk().expectBody().jsonPath("$.content").isEqualTo(
                        "前半段回答。 [1]\n\n参考章节\n\n[1] 《合成训练指南》 · 训练节奏\n\n"
                                + "（回答超出单次长度，以上是已生成的部分。可以让我分阶段继续展开。）");
        verify(agent, never()).privateChat(any(), any());
    }

    @Test
    void aFailedCitedAnswerReturnsASafeErrorInsteadOfInsufficientEvidence() {
        String question = "怎么跑阈值？";
        when(agent.privateChatWithBookCitations(eq(question), contains("[E1]"), anyList())).thenReturn(CitedGeneration.EMPTY);

        ownerChat(citedClient(citedEvidence(question), new SimpleMeterRegistry()), question)
                .expectStatus().isEqualTo(502).expectBody()
                .jsonPath("$.code").isEqualTo("AI_SERVICE_ERROR").jsonPath("$.content").doesNotExist();
    }

    @Test
    void citedAnswerOutcomesAreCounted() {
        String question = "怎么跑阈值？";
        var registry = new SimpleMeterRegistry();
        when(agent.privateChatWithBookCitations(eq(question), contains("[E1]"), anyList())).thenReturn(
                CitedGeneration.EMPTY, new CitedGeneration(new CitedBookAnswer(List.of()), CitedGeneration.Outcome.PARSED));
        when(agent.privateChat(eq(question), contains("[E1]"))).thenReturn("普通回答", "  ");

        // Each controller keeps the four-second start interval even for the owner, so every outcome gets its own.
        ownerChat(citedClient(citedEvidence(question), registry), question).expectStatus().isOk().expectBody()
                .jsonPath("$.content").isEqualTo("普通回答");
        ownerChat(citedClient(citedEvidence(question), registry), question).expectStatus().isOk().expectBody()
                .jsonPath("$.content").isEqualTo("这次没有足够的书籍依据来支持回答。");

        assertThat(registry.counter("runagent.chat.cited_answer", "outcome", "fallback").count()).isEqualTo(1.0);
        assertThat(registry.counter("runagent.chat.cited_answer", "outcome", "fallback_failed").count()).isEqualTo(1.0);
        assertThat(registry.counter("runagent.chat.degraded", "stage", "model").count()).isEqualTo(2.0);
    }

    private static RunningEvidenceService citedEvidence(String question) {
        var evidenceService = mock(RunningEvidenceService.class);
        when(evidenceService.citationsEnabled()).thenReturn(true);
        var source = new Source("合成训练指南", "训练节奏");
        var bundle = new Bundle(new Evidence(new Knowledge(EvidenceStatus.READY, List.of(source)), Bundle.empty().evidence().weather()),
                "[E1] 安全的合成上下文", List.of("合成片段"), List.of(new CitationCandidate("current-chunk", source)));
        when(evidenceService.collectForChat(eq(question), any())).thenReturn(bundle);
        // 「怎么跑阈值」 is left to the classifier, which these tests do not provide.
        when(evidenceService.collectForUndetermined(eq(question), any())).thenReturn(bundle);
        return evidenceService;
    }

    private WebTestClient citedClient(RunningEvidenceService evidenceService, MeterRegistry registry) {
        return WebTestClient.bindToController(new PrivateChatController(agent, TOKEN, evidenceService, true, 10,
                Optional.empty(), null, new SiteChatMetrics(registry), null)).build();
    }

    private static WebTestClient.ResponseSpec ownerChat(WebTestClient client, String question) {
        return client.post().uri("/api/v1/chat").contentType(MediaType.APPLICATION_JSON)
                .headers(headers -> headers.setBearerAuth(TOKEN))
                .bodyValue(Map.of("message", question)).exchange();
    }

    @Test
    void visitorOwnerBestUsesOnlyThePublishedSnapshotAndLabelsApproximation() {
        var statistics = mock(McpRunningStatistics.class);
        LocalDate day = LocalDate.parse("2026-11-20");
        var best = new PersonalBest(DistanceType.MARATHON, day, 42.3, 12_600, 298, true, "WHOLE_ACTIVITY");
        when(statistics.publicPersonalBest(DistanceType.MARATHON))
                .thenReturn(new McpRunningStatistics.Snapshot<>(best, day));
        var controller = new PrivateChatController(agent, TOKEN, null, true, 10, Optional.empty(),
                new SiteTrainingChat(statistics, true));
        WebTestClient.bindToController(controller).build().post().uri("/api/v1/chat")
                .bodyValue(Map.of("message", "站主全马 PB 是多少？"))
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.content").value((String reply) -> assertThat(reply)
                        .contains("站主", "公开快照", "近似个人最佳", "3:30:00", "整次活动"));
        verify(statistics).publicPersonalBest(DistanceType.MARATHON);
        verifyNoMoreInteractions(statistics);
        verifyNoInteractions(agent);
    }

    @Test
    void ownerLocationQuestionStaysOnPublicStatisticsWithAnOlderSnapshot() {
        var statistics = mock(McpRunningStatistics.class);
        when(statistics.publicSummary(any(), any())).thenAnswer(invocation -> {
            LocalDate start = invocation.getArgument(0);
            LocalDate end = invocation.getArgument(1);
            return new McpRunningStatistics.Snapshot<>(
                    new cn.watsonzhu.runagent.model.running.RunningSummary(start, end, 8, 51.14, 19_135),
                    end.minusDays(10));
        });
        var evidence = mock(RunningEvidenceService.class);
        var controller = new PrivateChatController(agent, TOKEN, evidence, true, 10, Optional.empty(),
                new SiteTrainingChat(statistics, true));
        WebTestClient.bindToController(controller).build().post().uri("/api/v1/chat")
                .bodyValue(Map.of("message", "站主最近一个月经常在哪里跑步"))
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.content").value((String reply) -> assertThat(reply)
                        .contains("公开快照", "地点覆盖", "8 次"));
        verify(statistics).publicSummary(any(), any());
        verifyNoMoreInteractions(statistics);
        verifyNoInteractions(agent, evidence);
    }

    @Test
    void visitorPersonalHistoryDoesNotUseTheOwnerSnapshotOrModel() {
        var training = mock(SiteTrainingChat.class);
        var books = mock(RunningEvidenceService.class);
        var controller = new PrivateChatController(agent, TOKEN, books, true, 10, Optional.empty(), training);
        WebTestClient.bindToController(controller).build().post().uri("/api/v1/chat")
                .bodyValue(Map.of("message", "我最近一个月跑量多少？"))
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.content").value((String response) ->
                        assertThat(response).contains("没有你的个人跑步记录"));
        verifyNoInteractions(training, books, agent);
    }

    @Test
    void explicitWeatherCityOverridesTheSiteDefaultCity() {
        var books = mock(RunningEvidenceService.class);
        String question = "结合今天上海天气，我能不能出去跑个 10 公里？";
        when(books.collect(eq(question), argThat(context -> "上海".equals(context.city())))).thenReturn(Bundle.empty());
        when(agent.privateChat(eq(question), anyString(), eq(List.of()), isNull(), eq(true))).thenReturn("先根据实况安排轻松跑。");
        var controller = new PrivateChatController(agent, TOKEN, books, true, 10);
        WebTestClient.bindToController(controller).build().post().uri("/api/v1/chat")
                .bodyValue(Map.of("message", question, "context", Map.of("city", "深圳")))
                .exchange().expectStatus().isOk();
        verify(books).collect(eq(question), argThat(context -> "上海".equals(context.city())));
    }

    @Test
    void answersSiteFeaturesFromTheLocalCatalog() {
        var books = mock(RunningEvidenceService.class);
        var controller = new PrivateChatController(agent, TOKEN, books, true, 10);
        WebTestClient.bindToController(controller).build().post().uri("/api/v1/chat")
                .bodyValue(Map.of("message", "run.watsonzhu.cn 的看板有什么功能？"))
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.content").value((String response) -> assertThat(response)
                        .contains("/summary", "/journey"));
        verifyNoInteractions(agent, books);
    }

    @Test
    void persistentPainAddsSafetyAdviceEvenWhenTheModelOmitsIt() {
        var books = mock(RunningEvidenceService.class);
        String question = "我持续膝痛，还能继续跑吗？";
        when(books.collect(eq(question), eq(AdviceContext.NONE))).thenReturn(Bundle.empty());
        when(agent.privateChat(eq(question), anyString())).thenReturn("先观察膝盖状况。");
        var controller = new PrivateChatController(agent, TOKEN, books, true, 10);
        WebTestClient.bindToController(controller).build().post().uri("/api/v1/chat")
                .bodyValue(Map.of("message", question))
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.content").value((String response) -> assertThat(response)
                        .contains("停跑", "就医", "不替代专业运动医学或医生诊断"));
        verify(books).collect(question, AdviceContext.NONE);
    }

    @Test
    void streamedCitedAnswersSendEachValidatedParagraphBeforeTheDoneEvent() {
        String question = "怎么跑阈值？";
        var paragraphs = List.of(new CitedBookAnswer.Paragraph("稳稳地保持训练强度。", List.of("E1")),
                new CitedBookAnswer.Paragraph("这条结论使用了旧引用。", List.of("E7")),
                new CitedBookAnswer.Paragraph("概括起来循序渐进。", List.of()));
        when(agent.privateChatWithBookCitations(eq(question), contains("[E1]"), anyList(), any(), any())).thenAnswer(call -> {
            Consumer<CitedBookAnswer.Paragraph> listener = call.getArgument(4);
            paragraphs.forEach(listener);
            return new CitedGeneration(new CitedBookAnswer(paragraphs), CitedGeneration.Outcome.PARSED);
        });

        var events = sse(citedClient(citedEvidence(question), new SimpleMeterRegistry()), question);

        // The paragraph with a reference this request never supplied is neither streamed nor part of the answer.
        assertThat(deltas(events)).isEqualTo("稳稳地保持训练强度。 [1]\n\n概括起来循序渐进。");
        assertThat(events.stream().map(ServerSentEvent::data).flatMap(data -> java.util.stream.Stream.ofNullable(data)).toList())
                .filteredOn(data -> data.contains("旧引用")).isEmpty();
        var done = done(events);
        assertThat(done.path("content").asString()).startsWith(deltas(events)).endsWith("参考章节\n\n[1] 《合成训练指南》 · 训练节奏");
        assertThat(done.path("evidence").path("knowledge").path("citations")).hasSize(1);
    }

    @Test
    void aCopiedBookPassageIsNeverStreamed() {
        String question = "怎么跑阈值？";
        var registry = new SimpleMeterRegistry();
        var evidenceService = mock(RunningEvidenceService.class);
        when(evidenceService.citationsEnabled()).thenReturn(true);
        String excerpt = "跑前热身训练原则".repeat(20);
        var source = new Source("合成训练指南", "训练节奏");
        when(evidenceService.collectForUndetermined(eq(question), any())).thenReturn(new Bundle(
                new Evidence(new Knowledge(EvidenceStatus.READY, List.of(source)), Bundle.empty().evidence().weather()),
                "[E1] 安全的合成上下文", List.of(excerpt), List.of(new CitationCandidate("current-chunk", source))));
        when(agent.privateChatWithBookCitations(eq(question), contains("[E1]"), anyList(), any(), any())).thenAnswer(call -> {
            Consumer<CitedBookAnswer.Paragraph> listener = call.getArgument(4);
            listener.accept(new CitedBookAnswer.Paragraph(excerpt, List.of("E1")));
            return new CitedGeneration(new CitedBookAnswer(List.of(new CitedBookAnswer.Paragraph(excerpt, List.of("E1")))),
                    CitedGeneration.Outcome.PARSED);
        });

        var events = sse(citedClient(evidenceService, registry), question);

        assertThat(deltas(events)).isEmpty();
        assertThat(done(events).path("content").asString()).contains("包含过长的原文").doesNotContain("跑前热身训练原则");
        assertThat(registry.counter("runagent.chat.cited_answer", "outcome", "excerpt_blocked").count()).isEqualTo(1.0);
    }

    @Test
    void aPassageCopiedInALaterParagraphEndsTheAnswerAlreadyStreamed() {
        // Paragraphs already sent stay in the answer, and the copied passage and what follows it are left out.
        String question = "怎么跑阈值？";
        var registry = new SimpleMeterRegistry();
        var evidenceService = mock(RunningEvidenceService.class);
        when(evidenceService.citationsEnabled()).thenReturn(true);
        String excerpt = "跑前热身训练原则".repeat(20);
        var source = new Source("合成训练指南", "训练节奏");
        when(evidenceService.collectForUndetermined(eq(question), any())).thenReturn(new Bundle(
                new Evidence(new Knowledge(EvidenceStatus.READY, List.of(source)), Bundle.empty().evidence().weather()),
                "[E1] 安全的合成上下文", List.of(excerpt), List.of(new CitationCandidate("current-chunk", source))));
        var paragraphs = List.of(new CitedBookAnswer.Paragraph("稳稳地保持训练强度。", List.of("E1")),
                new CitedBookAnswer.Paragraph(excerpt, List.of("E1")));
        when(agent.privateChatWithBookCitations(eq(question), contains("[E1]"), anyList(), any(), any())).thenAnswer(call -> {
            Consumer<CitedBookAnswer.Paragraph> listener = call.getArgument(4);
            paragraphs.forEach(listener);
            return new CitedGeneration(new CitedBookAnswer(paragraphs), CitedGeneration.Outcome.PARSED);
        });

        var events = sse(citedClient(evidenceService, registry), question);

        assertThat(deltas(events)).isEqualTo("稳稳地保持训练强度。 [1]");
        assertThat(done(events).path("content").asString()).startsWith(deltas(events)).doesNotContain("跑前热身训练原则");
        assertThat(registry.counter("runagent.chat.cited_answer", "outcome", "excerpt_blocked").count()).isEqualTo(1.0);
    }

    @Test
    void adverseWeatherGuidanceIsStreamedBeforeTheCitedParagraphs() {
        String question = "明天适合跑步吗，该怎么调整训练？";
        var registry = new SimpleMeterRegistry();
        var evidenceService = mock(RunningEvidenceService.class);
        when(evidenceService.citationsEnabled()).thenReturn(true);
        var source = new Source("合成训练指南", "训练节奏");
        // A 45 km/h wind reaches the threshold at which the host adds its own guidance.
        var wind = new Weather(EvidenceStatus.READY, "上海", "Asia/Shanghai", null, null, null, null, 0, 45.0, null);
        when(evidenceService.collectForChat(eq(question), any())).thenReturn(new Bundle(
                new Evidence(new Knowledge(EvidenceStatus.READY, List.of(source)), wind),
                "[E1] 安全的合成上下文", List.of("合成片段"), List.of(new CitationCandidate("current-chunk", source))));
        when(agent.privateChatWithBookCitations(eq(question), contains("[E1]"), anyList(), any(), eq(true), any()))
                .thenAnswer(call -> {
            Consumer<CitedBookAnswer.Paragraph> listener = call.getArgument(5);
            var paragraph = new CitedBookAnswer.Paragraph("改做室内有氧或力量课。", List.of("E1"));
            listener.accept(paragraph);
            return new CitedGeneration(new CitedBookAnswer(List.of(paragraph)), CitedGeneration.Outcome.PARSED);
        });

        var events = sse(citedClient(evidenceService, registry), question);

        assertThat(deltas(events)).startsWith("这个时段的预报达到保守的户外跑步调整条件。").contains("改做室内有氧或力量课。 [1]");
        assertThat(done(events).path("content").asString()).startsWith(deltas(events));
        assertThat(registry.find("runagent.chat.stream.first_delta").timer().count()).isEqualTo(1);
    }

    private static List<ServerSentEvent<String>> sse(WebTestClient client, String question) {
        return client.post().uri("/api/v1/chat").contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON)
                .headers(headers -> headers.setBearerAuth(TOKEN))
                .bodyValue(Map.of("message", question)).exchange().expectStatus().isOk()
                .returnResult(new ParameterizedTypeReference<ServerSentEvent<String>>() {})
                .getResponseBody().collectList().block(Duration.ofSeconds(5));
    }

    private static String deltas(List<ServerSentEvent<String>> events) {
        return events.stream().filter(event -> "delta".equals(event.event()))
                .map(event -> JSON.readTree(event.data()).path("text").asString()).collect(java.util.stream.Collectors.joining());
    }

    private static tools.jackson.databind.JsonNode done(List<ServerSentEvent<String>> events) {
        return JSON.readTree(events.stream().filter(event -> "done".equals(event.event())).findFirst().orElseThrow().data());
    }

    private WebTestClient.ResponseSpec post(String body, String token) {
        var request = client.post().uri("/api/v1/chat").header("Content-Type", "application/json");
        if (token != null) request.header("Authorization", "Bearer " + token);
        return request.bodyValue(body).exchange();
    }
}
