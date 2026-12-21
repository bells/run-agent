package cn.watsonzhu.runagent.evidence;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import cn.watsonzhu.runagent.agent.RunAgentService;
import cn.watsonzhu.runagent.model.CitedGeneration;
import cn.watsonzhu.runagent.model.CitedBookAnswer;
import cn.watsonzhu.runagent.controller.PrivateChatController;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.Bundle;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.EvidenceStatus;
import cn.watsonzhu.runagent.observability.SiteChatMetrics;
import cn.watsonzhu.runagent.prompt.PromptCatalog;
import cn.watsonzhu.runagent.marathon.MarathonChat;
import cn.watsonzhu.runagent.service.AdviceCandidate;
import cn.watsonzhu.runagent.service.AdvicePlan;
import cn.watsonzhu.runagent.service.AdvicePlanner;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter;
import cn.watsonzhu.runagent.service.SiteChatRoute.Mode;
import cn.watsonzhu.runagent.service.SiteChatRoute.Intent;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import cn.watsonzhu.runagent.service.SiteTrainingChat;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import static cn.watsonzhu.runagent.service.AdviceCandidate.Topic.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SiteResearchTest {
    private static final String TOKEN = "a".repeat(48);
    private static final String QUOTE = "Running shoes should fit comfortably throughout the run.";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-12T16:30:00Z"), ZoneOffset.UTC);
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger reviews = new AtomicInteger();
    private final RunningEvidenceService books = mock(RunningEvidenceService.class);
    private final RunAgentService coach = mock(RunAgentService.class);
    private final SiteTrainingChat training = mock(SiteTrainingChat.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private SiteResearch research(String text, String host, String... selections) {
        var client = WebClient.builder().exchangeFunction(request -> {
            calls.incrementAndGet();
            assertThat(request.url().getHost()).isEqualTo("api.tavily.com");
            return Mono.just(ClientResponse.create(HttpStatus.OK).header("Content-Type", "application/json")
                    .body("""
                            {"results":[{"url":"https://%s/facts","content":"%s"}]}
                            """.formatted(host, text)).build());
        }).build();
        ChatModel model = prompt -> {
            reviews.incrementAndGet();
            assertThat(prompt.getUserMessage().getText()).contains(text).doesNotContain("私密", "12345");
            var passages = java.util.Arrays.stream(selections)
                    .map(quote -> new OwnerResearchAgent.Passage(0, quote)).toList();
            var selection = new OwnerResearchAgent.Selection(passages);
            return new ChatResponse(List.of(new Generation(new AssistantMessage(
                    new tools.jackson.databind.json.JsonMapper().writeValueAsString(selection)))));
        };
        var prompts = mock(PromptCatalog.class);
        when(prompts.ownerResearchPrompt()).thenReturn("review");
        return new SiteResearch(client, "test", CLOCK, 1, 1, new OwnerResearchAgent(model, ObservationRegistry.NOOP, prompts));
    }

    private WebTestClient client(SiteResearch web) {
        return WebTestClient.bindToController(new PrivateChatController(coach, TOKEN, books, true, 10, Optional.empty(),
                training, new SiteChatMetrics(meters), null, Optional.of(web))).build();
    }

    @Test
    void unknownVocabularyStillSearchesByValidatedPublicIntent() {
        var web = research("Unrelated text about weather and other sports.", "sports.example");
        var router = mock(SiteChatIntentRouter.class);
        when(router.enabled()).thenReturn(true);
        when(router.mode()).thenReturn(Mode.OFF);
        when(router.resolve(anyString(), anyList())).thenReturn(Optional.of(new SiteChatIntentRouter.Decision(
                Intent.GEAR_AND_METRICS, null, false, false, null, null)));
        when(books.collect(anyString(), any())).thenReturn(Bundle.empty());
        var controller = new PrivateChatController(coach, TOKEN, books, true, 10, Optional.empty(),
                training, new SiteChatMetrics(meters), router, Optional.of(web));
        WebTestClient.bindToController(controller).build().post().uri("/api/v1/chat")
                .bodyValue(Map.of("message", "跑步时触地触底的左右平衡怎么看？"))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("没有找到"));
        assertThat(calls).hasValue(1);
        assertThat(web.fallback(Intent.INJURY_AND_SCIENCE).orElseThrow().domains()).contains("nih.gov");
        assertThat(web.fallback(Intent.OWNER_ACTIVITY)).isEmpty();
        assertThat(web.fallback(Intent.RACE_AND_ATHLETE_INFO)).isEmpty();
        verifyNoInteractions(coach);
    }

    @Test
    void fillsOnlyHighestPriorityGapWithFixedTermsAndTrustedNutritionHosts() {
        var web = research("Carbohydrate fueling guideline from promotional landing page.", "nih.gov.example", "");
        var local = new TopicEvidence(new Bundle(Bundle.empty().evidence(), "私密膝痛原文"), Map.of(
                FUELING, new TopicEvidence.Coverage(TopicEvidence.Status.PARTIAL, List.of("E1")),
                RACE_PREP, new TopicEvidence.Coverage(TopicEvidence.Status.MISSING, List.of())));
        var selected = web.plan(TopicEvidenceTest.plan(RACE_PREP, FUELING), local).orElseThrow();
        assertThat(selected.terms()).isEqualTo("endurance carbohydrate fueling");
        assertThat(selected.domains()).contains("nih.gov");
        assertThat(web.search(selected, false).status()).isEqualTo(EvidenceStatus.NO_MATCH);
        assertThat(calls).hasValue(1);
        var missing = new TopicEvidence(Bundle.empty(), Map.of(
                SUPPLEMENT, new TopicEvidence.Coverage(TopicEvidence.Status.UNAVAILABLE, List.of())));
        assertThat(web.plan(TopicEvidenceTest.plan(SUPPLEMENT), missing).orElseThrow().domains()).contains("nih.gov");
        assertThat(web.plan(TopicEvidenceTest.plan(WEATHER), local)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void fullModeRestrictsBothUnclassifiedFuelingAndInjuryGearToHealthHosts(boolean injury) {
        var web = research(injury ? QUOTE : "Carbohydrate fueling requires practice before a race.", "nih.gov.example", "");
        var router = mock(SiteChatIntentRouter.class);
        when(router.enabled()).thenReturn(injury);
        when(router.mode()).thenReturn(Mode.FULL);
        if (injury) {
            var advice = new AdviceCandidate(AdviceCandidate.Relation.NEW, null, null, null, null, null, null,
                    List.of(GEAR), null, null, null, null, null, null);
            when(router.resolve(anyString(), anyList())).thenReturn(Optional.of(new SiteChatIntentRouter.Decision(
                    Intent.INJURY_AND_SCIENCE, null, false, false, null, null, advice)));
            when(books.collectForChat(any(AdvicePlan.class))).thenReturn(new TopicEvidence(Bundle.empty(),
                    Map.of(GEAR, new TopicEvidence.Coverage(TopicEvidence.Status.MISSING, List.of()))));
        } else {
            when(books.collect(anyString(), any())).thenReturn(Bundle.empty());
        }
        var client = WebTestClient.bindToController(new PrivateChatController(coach, TOKEN, books, true, 10,
                Optional.empty(), training, new SiteChatMetrics(meters), router, Optional.of(web))).build();
        client.post().uri("/api/v1/chat").bodyValue(Map.of("message", injury ? "膝痛时跑鞋怎么选？" : "半马怎么准备，补给呢？"))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.content")
                .value(String.class, answer -> assertThat(answer).contains("没有找到").doesNotContain("example"));
        assertThat(calls).hasValue(1);
        verifyNoInteractions(coach);
    }

    @Test
    void healthDomainsApplyWhenOnlyTheClassifierRecognizesTheInjury() {
        var web = research(QUOTE, "sports.example", QUOTE);
        var decision = new SiteChatIntentRouter.Decision(Intent.INJURY_AND_SCIENCE, null, false, false, null, null,
                new AdviceCandidate(AdviceCandidate.Relation.NEW, null, null, null, null, null, null,
                        List.of(GEAR), null, null, null, null, null, null));
        var advice = AdvicePlanner.resolve("跑鞋磨脚怎么办", List.of(), AdviceContext.NONE, Optional.of(decision));
        var local = new TopicEvidence(Bundle.empty(), Map.of(
                GEAR, new TopicEvidence.Coverage(TopicEvidence.Status.MISSING, List.of())));
        assertThat(web.plan(advice, local).orElseThrow().domains()).contains("nih.gov");
        for (var mode : List.of(Mode.OFF, Mode.WEATHER)) {
            assertThat(web.plan(Intent.PERSONAL_TRAINING_DECISION, "半马怎么准备，补给呢？", mode)
                    .orElseThrow().domains()).isEmpty();
        }
    }

    @Test
    void namedSupplementSearchCannotUseADifferentProductFromATrustedHost() {
        var web = research("Iron supplement safety should be discussed with a clinician.", "www.nih.gov", "");
        var advice = AdvicePlanner.resolve(
                "深圳林晓说的是肌酸", List.of(), AdviceContext.NONE, Optional.empty());
        var missing = new TopicEvidence(Bundle.empty(), Map.of(
                SUPPLEMENT, new TopicEvidence.Coverage(TopicEvidence.Status.MISSING, List.of())));
        var plan = web.plan(advice, missing).orElseThrow();
        assertThat(plan.terms()).isEqualTo("sports creatine supplement safety");
        assertThat(plan.domains()).contains("nih.gov");
        assertThat(web.search(plan, false).status()).isEqualTo(EvidenceStatus.NO_MATCH);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ownerReviewRechecksTheNamedSupplementBeforeDeduplicatingQuotes(boolean includesCreatine) {
        var iron = "Iron supplement safety should be discussed with a clinician.";
        var creatine = "Creatine safety depends on the individual's circumstances.";
        var web = research(iron + " " + creatine, "www.nih.gov",
                includesCreatine ? new String[]{iron, creatine} : new String[]{iron});
        var advice = AdvicePlanner.resolve("我指的是肌酸", List.of(), AdviceContext.NONE, Optional.empty());
        var missing = new TopicEvidence(Bundle.empty(), Map.of(
                SUPPLEMENT, new TopicEvidence.Coverage(TopicEvidence.Status.MISSING, List.of())));
        var report = web.search(web.plan(advice, missing).orElseThrow(), true);
        assertThat(report.status()).isEqualTo(includesCreatine ? EvidenceStatus.READY : EvidenceStatus.NO_MATCH);
        assertThat(report.context()).doesNotContain(iron);
        if (includesCreatine) assertThat(report.context()).contains(creatine);
        else assertThat(report.pages()).isEmpty();
        assertThat(calls).hasValue(1);
        assertThat(reviews).hasValue(1);
    }

    private static final SiteChatIntentRouter.Activity OWNER_COUNT = new SiteChatIntentRouter.Activity(
            SiteChatIntentRouter.Subject.SITE_OWNER, SiteChatIntentRouter.Metric.RUN_COUNT,
            SiteChatIntentRouter.Period.YEAR_TO_DATE, "今年", null, null, null, null);

    private WebTestClient full(SiteResearch web, MarathonChat race, boolean stats) {
        var router = mock(SiteChatIntentRouter.class);
        when(router.enabled()).thenReturn(true);
        when(router.mode()).thenReturn(Mode.FULL);
        var candidate = new AdviceCandidate(AdviceCandidate.Relation.NEW, null, null, null, null, null, null,
                List.of(RACE_PREP, FUELING), AdviceCandidate.Nutrition.FUELING,
                new AdviceCandidate.TextRef(0, "补给"), null, null, null, null);
        var decision = new SiteChatIntentRouter.Decision(stats ? Intent.OWNER_ACTIVITY : Intent.PERSONAL_TRAINING_DECISION,
                stats ? OWNER_COUNT : null, stats, false, null, null, candidate);
        when(router.resolve(anyString(), anyList())).thenReturn(Optional.of(decision));
        return WebTestClient.bindToController(new PrivateChatController(coach, TOKEN, books, true, 10, Optional.ofNullable(race),
                training, new SiteChatMetrics(meters), router, Optional.ofNullable(web))).build();
    }

    private TopicEvidence partial() {
        var candidate = new RunningEvidenceService.CitationCandidate("sample", new RunningEvidenceService.Source("样书", null));
        var bundle = new Bundle(Bundle.empty().evidence(), "[E1] 赛前减量合成材料", List.of("赛前减量合成材料"), List.of(candidate));
        return new TopicEvidence(bundle, Map.of(
                FUELING, new TopicEvidence.Coverage(TopicEvidence.Status.MISSING, List.of()),
                RACE_PREP, new TopicEvidence.Coverage(TopicEvidence.Status.SUPPORTED, List.of("E1"))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void mixesPublicSourcesAndBookCitationsWithoutPrefetchingOrRepeatingSearch(boolean racePath) {
        String text = "Carbohydrate fueling requires practice before a race.";
        var web = research(text, "www.nih.gov", text);
        String question = "朋友明早半马，补给怎么安排？";
        var race = mock(MarathonChat.class);
        var draft = new CitedGeneration(new CitedBookAnswer(List.of(
                new CitedBookAnswer.Paragraph("赛前适当减量。", List.of("E1")),
                new CitedBookAnswer.Paragraph("未经训练的补给不宜临时尝试。", List.of()))), CitedGeneration.Outcome.PARSED);
        when(books.citationsEnabled()).thenReturn(true);
        if (racePath) {
            var day = java.time.LocalDate.of(2026, 12, 20);
            var raceDay = AdviceContext.forRacePreparation("深圳", day);
            var reply = new MarathonChat.Reply("核验赛历", "event", true, raceDay, "", false, MarathonChat.EvidenceOutcome.SOURCED,
                    new MarathonChat.RacePreparation("青溪半马", day), new MarathonChat.VerifiedRace("深圳", day, null, day.minusDays(1)));
            when(race.query(eq(question), any(), eq(false), any(), any(AdvicePlan.class))).thenReturn(Optional.of(reply));
            when(books.collectForChat(any(AdvicePlan.class), isNull(), eq(raceDay))).thenReturn(partial());
            when(coach.citedSiteAdvice(eq(question), argThat(s -> s.contains(text) && s.contains("[E1]")), anyList(),
                    any(Intent.class), argThat(AdviceAnswer::forecast))).thenReturn(draft);
        } else {
            when(books.collectForChat(any(AdvicePlan.class))).thenReturn(partial());
            when(coach.citedSiteAdvice(eq(question), argThat(s -> s.contains(text) && s.contains("[E1]")), anyList(),
                    any(Intent.class), any(AdviceAnswer.class))).thenReturn(draft);
        }
        full(web, racePath ? race : null, false).post().uri("/api/v1/chat").bodyValue(Map.of("message", question))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.content")
                .value(String.class, answer -> assertThat(answer).contains("减量", "样书", "https://www.nih.gov/facts")
                        .doesNotContain("合成材料", text))
                .jsonPath("$.evidence.knowledge.citations[0].chunkId").isEqualTo("sample");
        verify(books, never()).collect(any(), any());
        verify(books, never()).collectForChat(anyString(), any());
        verify(race, never()).preparationNotice(any(), anyBoolean(), anyString());
        assertThat(calls).hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"禁止联网", "只看书里", "只参考《样书》", "不要上网", "关闭补查"})
    void respectsLocalOnlyAndDisabledSearch(String preference) {
        var web = research(QUOTE, "www.nih.gov", QUOTE);
        when(books.collectForChat(any(AdvicePlan.class))).thenReturn(partial());
        when(coach.siteAdvice(anyString(), contains("[E1]"), anyList(), any(Intent.class), any(AdviceAnswer.class))).thenReturn("赛前减量。");
        full(preference.equals("关闭补查") ? null : web, null, false).post().uri("/api/v1/chat")
                .bodyValue(Map.of("message", preference + "，朋友半马补给怎么安排？"))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.content").isEqualTo("赛前减量。");
        assertThat(calls).hasValue(0);
        verify(books).collectForChat(any(AdvicePlan.class));
    }

    @Test
    void privateStatsWithAdviceStayOutOfPublicResearchAndModelEvidence() {
        String question = "站主今年跑了多少次，半马补给怎么安排？";
        when(training.answer(OWNER_COUNT, true)).thenReturn(Optional.of("合成私有统计"));
        when(books.collectForChat(any(AdvicePlan.class))).thenReturn(partial());
        when(coach.siteAdvice(eq(question), argThat(text -> text.contains("[E1]") && !text.contains("合成私有统计")),
                anyList(), any(Intent.class), any(AdviceAnswer.class))).thenReturn("赛前减量。");
        full(research(QUOTE, "www.nih.gov", QUOTE), null, true).post().uri("/api/v1/chat")
                .headers(h -> h.setBearerAuth(TOKEN)).bodyValue(Map.of("message", question))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.content")
                .value(String.class, answer -> assertThat(answer).contains("合成私有统计", "赛前减量"));
        verify(training).answer(OWNER_COUNT, true);
        verifyNoMoreInteractions(training);
        assertThat(calls).hasValue(0);
    }

    @Test
    void sameQuestionUsesVisitorGraphAndOwnerReviewerWithoutSendingPrivateTerms() {
        var web = research(QUOTE + " Unrelated text.", "sports.example", QUOTE);
        String question = "私密12345 跑鞋怎么选？";
        assertThat(web.plan(Intent.GEAR_AND_METRICS, question).orElseThrow().terms()).doesNotContain("12345", "私密");
        when(books.collect(question, AdviceContext.NONE)).thenReturn(Bundle.empty());
        when(coach.privateChat(eq(question), contains(QUOTE))).thenReturn("试穿时优先确认舒适度。");
        var client = client(web);
        for (boolean owner : List.of(false, true)) {
            client.post().uri("/api/v1/chat").headers(h -> { if (owner) h.setBearerAuth(TOKEN); })
                    .bodyValue(Map.of("message", question)).exchange().expectStatus().isOk().expectBody()
                    .jsonPath("$.content").value(String.class, text -> assertThat(text)
                            .contains("舒适度", "https://sports.example/facts").doesNotContain("Unrelated"));
            assertThat(meters.get("runagent.chat.path.duration").tag("path", owner ? "owner_supervisor" : "visitor_workflow")
                    .tag("outcome", "sourced").timer().count()).isOne();
        }
        verify(coach).privateChat(eq(question), contains("Unrelated text"));
        verify(coach).privateChat(eq(question), endsWith(QUOTE));
        assertThat(reviews).hasValue(1);
        assertThat(calls).hasValue(2);
        verifyNoInteractions(training);
    }

    @Test
    void rejectsInventedQuotesAndExhaustedQuotas() {
        var web = research(QUOTE, "sports.example", "An invented answer about running shoes and fit.");
        var plan = web.plan(Intent.GEAR_AND_METRICS, "跑鞋").orElseThrow();
        assertThat(web.search(plan, true).status()).isEqualTo(EvidenceStatus.NO_MATCH);
        assertThat(web.search(plan, true).status()).isEqualTo(EvidenceStatus.UNAVAILABLE);
        assertThat(calls).hasValue(1);
    }

    @Test
    void unrelatedHealthDomainDoesNotBecomeAdvice() {
        var web = research("Plantar fasciitis treatment advertisement for running.", "mayoclinic.org.example", "");
        when(books.collect(anyString(), any())).thenReturn(Bundle.empty());
        client(web).post().uri("/api/v1/chat").bodyValue(Map.of("message", "足底筋膜炎怎么预防？"))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.content").value(String.class,
                        text -> assertThat(text).contains("没有找到").doesNotContain("example"));
        assertThat(calls).hasValue(1);
        verifyNoInteractions(coach, training);
    }

    @Test
    void relevantBooksAndOffTopicQuestionsDoNotCallSearch() {
        var web = research(QUOTE, "sports.example", QUOTE);
        when(books.collect(anyString(), any())).thenReturn(new Bundle(Bundle.empty().evidence(), "book", List.of("选择跑鞋")));
        when(coach.privateChat("跑鞋怎么选", "book")).thenReturn("先试穿。");
        client(web).post().uri("/api/v1/chat").bodyValue(Map.of("message", "跑鞋怎么选"))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.content").isEqualTo("先试穿。");
        client(web).post().uri("/api/v1/chat").bodyValue(Map.of("message", "篮球比赛谁赢了"))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.content").value(String.class,
                        text -> assertThat(text).contains("跑步"));
        assertThat(calls).hasValue(0);
        verify(books).collect(anyString(), any());
    }

    @Test
    void explicitInsufficientBookAnswerReplansOnceWithoutForwardingBookText() {
        var web = research(QUOTE, "sports.example", QUOTE);
        var candidate = new RunningEvidenceService.CitationCandidate("sample", new RunningEvidenceService.Source("样书", null));
        var bundle = new Bundle(Bundle.empty().evidence(), "book evidence", List.of("跑鞋样例"), List.of(candidate));
        when(books.citationsEnabled()).thenReturn(true);
        when(books.collectForChat("跑鞋怎么选", AdviceContext.NONE)).thenReturn(bundle);
        when(coach.privateChatWithBookCitations("跑鞋怎么选", "book evidence", List.of()))
                .thenReturn(new CitedGeneration(new CitedBookAnswer(List.of()), CitedGeneration.Outcome.PARSED));
        when(coach.privateChat(eq("跑鞋怎么选"), contains(QUOTE))).thenReturn("选择适合自己脚型的鞋。");
        client(web).post().uri("/api/v1/chat").bodyValue(Map.of("message", "跑鞋怎么选"))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.content").value(String.class,
                        text -> assertThat(text).contains("脚型", "sports.example").doesNotContain("book evidence"));
        assertThat(calls).hasValue(1);
        verify(coach, never()).privateChat("跑鞋怎么选", "book evidence");
    }

    @Test
    void authenticatedPlanAddsAPrivateBaselineOnlyAfterTheCoachResponds() {
        String question = "如何准备一个月后的半马？";
        var web = research(QUOTE, "sports.example", QUOTE);
        when(books.collect(question, AdviceContext.NONE)).thenReturn(
                new Bundle(Bundle.empty().evidence(), "course", List.of("半马训练")));
        when(training.recentTrainingBaseline()).thenReturn(Optional.of("站主近四周周均 35 公里"));
        when(coach.privateChat(question, "course")).thenReturn("先积累，再强化，赛前减量。");
        var api = client(web);
        for (boolean owner : List.of(false, true)) {
            api.post().uri("/api/v1/chat").headers(h -> { if (owner) h.setBearerAuth(TOKEN); })
                    .bodyValue(Map.of("message", question)).exchange().expectStatus().isOk().expectBody()
                    .jsonPath("$.content").value(String.class, text -> {
                        assertThat(text).contains("强化");
                        assertThat(text.contains("35 公里")).isEqualTo(owner);
                    });
        }
        verify(training).recentTrainingBaseline();
        assertThat(calls).hasValue(0);
    }

    @Test
    void streamedPublicReferencesAreAppendedByTheServerOnly() {
        var web = research(QUOTE, "sports.example", QUOTE);
        when(books.collect(anyString(), any())).thenReturn(Bundle.empty());
        when(coach.privateChat(eq("跑鞋怎么选"), contains(QUOTE))).thenReturn("优先试穿。");
        client(web).post().uri("/api/v1/chat").accept(org.springframework.http.MediaType.TEXT_EVENT_STREAM)
                .bodyValue(Map.of("message", "跑鞋怎么选")).exchange().expectStatus().isOk()
                .expectBody(String.class).value(body -> assertThat(body).contains("event:delta", "event:done",
                        "优先试穿", "https://sports.example/facts").doesNotContain("event:error", QUOTE));
    }
}
