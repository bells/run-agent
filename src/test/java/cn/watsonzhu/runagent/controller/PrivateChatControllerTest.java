package cn.watsonzhu.runagent.controller;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import cn.watsonzhu.runagent.agent.RunAgentService;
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
import static org.mockito.Mockito.*;

class PrivateChatControllerTest {
    private static final String TOKEN = "a".repeat(48);
    private static final JsonMapper JSON = new JsonMapper();
    private final RunAgentService agent = mock(RunAgentService.class);
    private final WebTestClient client = WebTestClient.bindToController(new PrivateChatController(agent, TOKEN)).build();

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
