package cn.watsonzhu.runagent.controller;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import cn.watsonzhu.runagent.agent.RunAgentService;
import cn.watsonzhu.runagent.conversation.ChatHistory;
import cn.watsonzhu.runagent.conversation.ConversationStore;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.*;
import cn.watsonzhu.runagent.marathon.MarathonChat;
import cn.watsonzhu.runagent.marathon.RaceCountry;
import cn.watsonzhu.runagent.evidence.AdviceContext;
import cn.watsonzhu.runagent.evidence.ForecastWindow;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService;
import cn.watsonzhu.runagent.observability.SiteChatMetrics;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter;
import cn.watsonzhu.runagent.service.SiteChatRoute;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import cn.watsonzhu.runagent.mcp.McpRunningStatistics;
import cn.watsonzhu.runagent.model.running.RunningSummary;
import cn.watsonzhu.runagent.service.SiteTrainingChat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ConversationControllerTest {
    private static final String BASE = "/api/v1/conversations";
    private static final String TOKEN = "a".repeat(48);
    private static final String ID = UUID.randomUUID().toString();
    private final RunAgentService agent = mock(RunAgentService.class);
    @TempDir Path directory;

    @Test
    void replayDoesNotRefetchWeather() throws IOException {
        var mapper = new JsonMapper();
        var store = new ConversationStore(directory.toString(), mapper);
        var router = mock(SiteChatIntentRouter.class);
        when(router.mode()).thenReturn(SiteChatRoute.Mode.WEATHER);
        var evidence = mock(RunningEvidenceService.class);
        var card = new Weather(EvidenceStatus.READY, "深圳", "Asia/Shanghai", "2026-12-20T07:00", null,
                8.0, null, null, null, null);
        when(evidence.collectForecast(any(), any(), anyBoolean())).thenReturn(new Bundle(
                new Evidence(Bundle.empty().evidence().knowledge(), card), "", List.of(), List.of(),
                new ForecastWindow(card, "深圳预报 8°C", false)));
        when(agent.privateChat(anyString(), anyString(), anyList(), any(), eq(true))).thenReturn("气温 29°C。");
        var chat = new PrivateChatController(agent, TOKEN, evidence, true, 40, Optional.empty(),
                null, new SiteChatMetrics(new SimpleMeterRegistry()), router);
        var client = WebTestClient.bindToController(new ConversationController(store, chat, TOKEN)).build();
        String turnId = UUID.randomUUID().toString();
        String body = request(turnId, "深圳明早天气如何", true);
        var saved = sendStream(client, body).filter(e -> "done".equals(e.event())).single().block(Duration.ofSeconds(5));
        var answer = mapper.readTree(saved.data());
        assertThat(answer.path("answer").asString()).containsOnlyOnce("深圳预报 8°C").doesNotContain("29°C");
        assertThat(store.findTurn(ID, turnId).requestId()).isEqualTo(answer.path("requestId").asString());
        var replay = sendStream(client, body).filter(e -> e.event() != null).single().block(Duration.ofSeconds(5));
        assertThat(mapper.readTree(replay.data())).isEqualTo(answer);
        verify(evidence).collectForecast(any(), any(), anyBoolean());
        verify(agent).privateChat(anyString(), anyString(), anyList(), any(), eq(true));
    }

    @Test
    void ownerTurnAndVisitorUseOnlyTheirOwnRequestCountry() throws Exception {
        var marathon = mock(MarathonChat.class);
        when(marathon.query(eq("上马国内成绩"), any(), anyBoolean(), any())).thenAnswer(call -> {
            RaceCountry country = call.getArgument(3);
            return Optional.of(new MarathonChat.Reply(country.name(), "", false,
                    AdviceContext.NONE, "", false, MarathonChat.EvidenceOutcome.SOURCED));
        });
        var chat = new PrivateChatController(agent, TOKEN, null, true, 10, marathon);
        var store = new ConversationStore(directory.toString(), new JsonMapper());
        var client = WebTestClient.bindToController(chat, new ConversationController(store, chat, TOKEN)).build();
        client.post().uri(BASE + "/" + ID + "/turns").contentType(MediaType.APPLICATION_JSON)
                .headers(headers -> headers.setBearerAuth(TOKEN)).header("X-Vercel-IP-Country", "JP")
                .bodyValue(request(UUID.randomUUID().toString(), "上马国内成绩", true))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.answer").isEqualTo("日本");
        client.post().uri("/api/v1/chat").contentType(MediaType.APPLICATION_JSON).header("X-Vercel-IP-Country", "CN")
                .bodyValue(java.util.Map.of("message", "上马国内成绩"))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.content").isEqualTo("中国");
        verifyNoInteractions(agent);
    }

    @Test
    void streamCompletesAfterSavingAndReplaysWithTheOriginalRequestId() throws IOException {
        var mapper = new JsonMapper();
        var store = new ConversationStore(directory.toString(), mapper);
        var client = client(store);
        String turnId = UUID.randomUUID().toString();
        String body = request(turnId, "你好", true).replace("{", "{\"askedAt\":1700000000000,");
        when(agent.privateChatStream(eq("你好"), eq(""), eq(List.of()), any())).thenReturn(Flux.just("合成", "回答"));

        var saved = sendStream(client, body).filter(event -> "done".equals(event.event())).single().block(Duration.ofSeconds(5));
        var answer = mapper.readTree(saved.data());
        assertThat(answer.path("answer").asString()).isEqualTo("合成回答");
        var stored = store.findTurn(ID, turnId);
        assertThat(answer.path("askedAt").longValue()).isEqualTo(1700000000000L);
        assertThat(stored.askedAt()).isEqualTo(1700000000000L);
        assertThat(stored.requestId()).isEqualTo(answer.path("requestId").asString());

        StepVerifier.create(sendStream(client, body).filter(event -> event.event() != null))
                .assertNext(event -> {
                    assertThat(event.event()).isEqualTo("done");
                    assertThat(mapper.readTree(event.data())).isEqualTo(answer);
                })
                .expectComplete().verify(Duration.ofSeconds(5));
        verify(agent, times(1)).privateChatStream(eq("你好"), eq(""), eq(List.of()), any());
    }

    @Test
    void cancelledStreamDoesNotSaveAnIncompleteTurn() throws IOException, InterruptedException {
        var store = new ConversationStore(directory.toString(), new JsonMapper());
        var cancelled = new CountDownLatch(1);
        String turnId = UUID.randomUUID().toString();
        when(agent.privateChatStream(eq("你好"), eq(""), eq(List.of()), any()))
                .thenReturn(Flux.just("草稿").concatWith(Flux.never()).doOnCancel(cancelled::countDown));

        StepVerifier.create(sendStream(client(store), request(turnId, "你好", true)).filter(event -> event.event() != null))
                .assertNext(event -> assertThat(event.event()).isEqualTo("delta"))
                .thenCancel().verify(Duration.ofSeconds(5));
        assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(store.findTurn(ID, turnId)).isNull();
    }

    @Test
    void privateTrainingTurnReplaysButDoesNotEnterModelHistory() throws Exception {
        var store = new ConversationStore(directory.toString(), new JsonMapper());
        var statistics = mock(McpRunningStatistics.class);
        when(statistics.summary(any(), any())).thenAnswer(call -> {
            LocalDate start = call.getArgument(0);
            LocalDate end = call.getArgument(1);
            return new McpRunningStatistics.Snapshot<>(new RunningSummary(start, end, 3, 42.25, 15210), end);
        });
        var chat = new PrivateChatController(agent, TOKEN, null, true, 10, Optional.empty(),
                new SiteTrainingChat(statistics, true));
        var client = WebTestClient.bindToController(new ConversationController(store, chat, TOKEN)).build();
        String question = "站主最近一个月跑了多少";
        String first = request(UUID.randomUUID().toString(), question, true);

        for (int attempt = 0; attempt < 2; attempt++) {
            send(client, first).expectStatus().isOk().expectBody()
                    .jsonPath("$.answer").value(String.class, content -> assertThat(content).contains("42.25 公里"));
        }
        verify(statistics, times(1)).summary(any(), any());
        verifyNoInteractions(agent);

        var restartedStore = new ConversationStore(directory.toString(), new JsonMapper());
        var restarted = client(restartedStore);
        restarted.get().uri(BASE + "/" + ID).headers(headers -> headers.setBearerAuth(TOKEN))
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].answer").value(String.class, content -> assertThat(content).contains("42.25 公里"));
        var history = List.of(new ChatHistory.Entry("user", question),
                new ChatHistory.Entry("assistant", "已在站主会话中显示跑步统计。"));
        when(agent.privateChat("怎样安排恢复跑？", "", history)).thenReturn("保持轻松强度。");
        send(restarted, request(UUID.randomUUID().toString(), "怎样安排恢复跑？", false))
                .expectStatus().isOk().expectBody().jsonPath("$.answer").isEqualTo("保持轻松强度。");
        verify(agent).privateChat("怎样安排恢复跑？", "", history);
    }

    @Test
    void savesReplaysAndResumesAcrossInstancesThenDeletesWithoutResurrection() throws Exception {
        var store = new ConversationStore(directory.toString(), new JsonMapper());
        var client = client(store);
        String firstTurn = UUID.randomUUID().toString();
        String first = request(firstTurn, "半马目标", true).replace("{", "{\"askedAt\":1700000000000,");
        for (String invalid : List.of("0", "-1", "1.5", "null", "\"123\"", "99999999999999999999")) {
            send(client, first.replace("1700000000000", invalid)).expectStatus().isBadRequest();
        }
        client.get().uri(BASE).exchange().expectStatus().isUnauthorized();
        client.get().uri(BASE + "/" + ID).exchange().expectStatus().isUnauthorized();
        client.delete().uri(BASE + "/" + ID).exchange().expectStatus().isUnauthorized();
        client.post().uri(BASE + "/" + ID + "/turns").header("Content-Type", "application/json")
                .bodyValue(first).exchange().expectStatus().isUnauthorized();
        verifyNoInteractions(agent);

        when(agent.privateChat("半马目标")).thenReturn("每周训练三次");
        var firstResponse = send(client, first).expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
                .expectBody().jsonPath("$.id").isEqualTo(firstTurn).jsonPath("$.answer").isEqualTo("每周训练三次")
                .jsonPath("$.requestId").isNotEmpty().returnResult();
        String requestId = firstResponse.getResponseHeaders().getFirst("X-Request-Id");
        assertThat(requestId).matches("[a-f0-9-]{36}");
        send(client, first.replace("1700000000000", "1700000000001")).expectStatus().isOk()
                .expectHeader().valueEquals("X-Request-Id", requestId)
                .expectBody().jsonPath("$.askedAt").isEqualTo(1700000000000L).jsonPath("$.requestId").isEqualTo(requestId);
        send(client, request(firstTurn, "另一个问题", true)).expectStatus().isEqualTo(409);
        verify(agent, times(1)).privateChat("半马目标");

        var restarted = client(new ConversationStore(directory.toString(), new JsonMapper()));
        restarted.get().uri(BASE).headers(headers -> headers.setBearerAuth(TOKEN))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$[0].title").isEqualTo("半马目标");
        restarted.get().uri(BASE + "/" + ID).headers(headers -> headers.setBearerAuth(TOKEN))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$[0].answer").isEqualTo("每周训练三次")
                .jsonPath("$[0].askedAt").isEqualTo(1700000000000L)
                .jsonPath("$[0].requestId").isEqualTo(requestId);
        var history = List.of(new ChatHistory.Entry("user", "半马目标", 1700000000000L),
                new ChatHistory.Entry("assistant", "每周训练三次"));
        when(agent.privateChat("那长跑呢", "", history)).thenReturn("周日安排长跑");
        send(restarted, request(UUID.randomUUID().toString(), "那长跑呢", false))
                .expectStatus().isOk().expectBody().jsonPath("$.answer").isEqualTo("周日安排长跑");

        restarted.delete().uri(BASE + "/" + ID).headers(headers -> headers.setBearerAuth(TOKEN))
                .exchange().expectStatus().isNoContent();
        restarted.get().uri(BASE + "/" + ID).headers(headers -> headers.setBearerAuth(TOKEN))
                .exchange().expectStatus().isNotFound();
        send(restarted, first).expectStatus().isNotFound();
        restarted.get().uri(BASE).headers(headers -> headers.setBearerAuth(TOKEN))
                .exchange().expectStatus().isOk().expectBody().json("[]");
        verify(agent, times(1)).privateChat("半马目标");
    }

    @Test
    void deletingWhileTheFirstAnswerIsPendingPreventsItsStorage() throws Exception {
        var client = client(new ConversationStore(directory.toString(), new JsonMapper()));
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        String body = request(UUID.randomUUID().toString(), "训练计划", true);
        when(agent.privateChat("训练计划")).thenAnswer(ignored -> {
            started.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return "计划";
        });

        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = workers.submit(() -> send(client, body).expectStatus().isNotFound());
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                client.delete().uri(BASE + "/" + ID).headers(headers -> headers.setBearerAuth(TOKEN))
                        .exchange().expectStatus().isNoContent();
            } finally {
                release.countDown();
            }
            pending.get(5, TimeUnit.SECONDS);
        }
        client.get().uri(BASE + "/" + ID).headers(headers -> headers.setBearerAuth(TOKEN))
                .exchange().expectStatus().isNotFound();
    }

    @Test
    void reloadsBothPreCitationTurnsAndPersistedCitationSnapshots() throws Exception {
        var store = new ConversationStore(directory.toString(), new JsonMapper());
        var source = new Source("合成指南", "配速");
        var evidence = new Evidence(new Knowledge(EvidenceStatus.READY, List.of(source)), Bundle.empty().evidence().weather());
        var citation = new Citation(1, "original-chunk", source.title(), source.chapter());
        var old = new ConversationStore.Turn(UUID.randomUUID().toString(), "旧问题", "旧回答", evidence, null, null);
        var newer = new ConversationStore.Turn(UUID.randomUUID().toString(), "新问题", "新回答 [1]", evidence.withCitations(List.of(citation)), UUID.randomUUID().toString(), null);
        assertThat(store.append(ID, true, old)).isTrue();
        assertThat(store.append(ID, false, newer)).isTrue();

        var reopened = new ConversationStore(directory.toString(), new JsonMapper());
        assertThat(reopened.findTurn(ID, old.id())).isEqualTo(old);
        assertThat(reopened.findTurn(ID, newer.id())).isEqualTo(newer);
    }

    @Test
    void migratesTheOldSQLiteSchemaAndKeepsOldAnswersWithoutAnId() throws Exception {
        String turnId = UUID.randomUUID().toString();
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("conversations.sqlite"));
             var statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE conversations (id TEXT PRIMARY KEY, title TEXT, updated_at INTEGER NOT NULL)");
            statement.executeUpdate("""
                    CREATE TABLE conversation_turns (
                        sequence INTEGER PRIMARY KEY, conversation_id TEXT NOT NULL REFERENCES conversations(id),
                        id TEXT NOT NULL, question TEXT NOT NULL, answer TEXT NOT NULL, evidence TEXT,
                        UNIQUE(conversation_id, id)
                    )
                    """);
            statement.executeUpdate("INSERT INTO conversations VALUES ('%s', '旧问题', 1)".formatted(ID));
            statement.executeUpdate("INSERT INTO conversation_turns VALUES (1, '%s', '%s', '旧问题', '旧回答', NULL)"
                    .formatted(ID, turnId));
        }

        var client = client(new ConversationStore(directory.toString(), new JsonMapper()));
        client.get().uri(BASE + "/" + ID).headers(headers -> headers.setBearerAuth(TOKEN))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$[0].answer").isEqualTo("旧回答")
                .jsonPath("$[0].askedAt").doesNotHaveJsonPath().jsonPath("$[0].requestId").doesNotHaveJsonPath();
        when(agent.privateChat(eq("新问题"), eq(""), anyList())).thenReturn("新回答");
        send(client, request(UUID.randomUUID().toString(), "新问题", false))
                .expectStatus().isOk().expectBody().jsonPath("$.requestId").isNotEmpty();
    }

    private WebTestClient client(ConversationStore store) {
        return WebTestClient.bindToController(
                new ConversationController(store, new PrivateChatController(agent, TOKEN), TOKEN)
        ).build();
    }

    private static String request(String id, String message, boolean create) {
        return """
                {"clientTurnId":"%s","message":"%s","create":%s}
                """.formatted(id, message, create);
    }

    private static WebTestClient.ResponseSpec send(WebTestClient client, String body) {
        return client.post().uri(BASE + "/" + ID + "/turns").header("Content-Type", "application/json")
                .headers(headers -> headers.setBearerAuth(TOKEN)).bodyValue(body).exchange();
    }

    private static Flux<ServerSentEvent<String>> sendStream(WebTestClient client, String body) {
        return client.post().uri(BASE + "/" + ID + "/turns").contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM).headers(headers -> headers.setBearerAuth(TOKEN))
                .bodyValue(body).exchange().expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)
                .returnResult(new ParameterizedTypeReference<ServerSentEvent<String>>() {}).getResponseBody();
    }
}
