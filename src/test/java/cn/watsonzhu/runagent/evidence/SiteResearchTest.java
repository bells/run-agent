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
import cn.watsonzhu.runagent.service.SiteChatRoute.Intent;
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

    private SiteResearch research(String text, String host, String selection) {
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
            return new ChatResponse(List.of(new Generation(new AssistantMessage("""
                    {"passages":[{"source":0,"quote":"%s"}]}
                    """.formatted(selection)))));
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
