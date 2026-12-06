package cn.watsonzhu.runagent.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

import cn.watsonzhu.runagent.exception.AiRequestException;
import cn.watsonzhu.runagent.exception.StructuredOutputException;
import cn.watsonzhu.runagent.marathon.MarathonData.CalendarResult;
import cn.watsonzhu.runagent.marathon.MarathonData.Status;
import cn.watsonzhu.runagent.marathon.MarathonService;
import cn.watsonzhu.runagent.marathon.MarathonService.PodiumResult;
import cn.watsonzhu.runagent.marathon.MarathonTools;
import cn.watsonzhu.runagent.model.CitedBookAnswer;
import cn.watsonzhu.runagent.model.CitedGeneration;
import cn.watsonzhu.runagent.model.RunningIntent;
import cn.watsonzhu.runagent.model.RunningIntentType;
import cn.watsonzhu.runagent.model.running.RunningSummary;
import cn.watsonzhu.runagent.prompt.PromptCatalog;
import cn.watsonzhu.runagent.tool.RunningTools;
import cn.watsonzhu.runagent.service.RunningDataService;
import cn.watsonzhu.runagent.service.SiteChatRoute.Intent;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.mock;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import cn.watsonzhu.runagent.exception.AgentLimitException;
import cn.watsonzhu.runagent.model.running.RunningActivitySummary;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.core.io.ByteArrayResource;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

/** 用本地 StubChatModel 观察 Spring AI 的请求与回合，不依赖真实模型或 API Key。 */
class RunAgentServiceTest {

    @Test
    void legacyAgentExecutesBothReadOnlyMarathonToolsAndIncludesThemInTheTrace() {
        MarathonService marathons = mock(MarathonService.class);
        when(marathons.calendar("重庆", "2026-12", "HALF_MARATHON", null, null, true, true))
                .thenReturn(new CalendarResult(Status.NO_MATCH, List.of(), null, null));
        when(marathons.podium("重庆半马", 2025, "Women", null, false, false))
                .thenReturn(new PodiumResult(Status.NOT_CACHED, null, 2025, List.of(), "重庆半程马拉松"));
        AtomicInteger rounds = new AtomicInteger();
        ChatModel model = new ChatModel() {
            @Override public ToolCallingChatOptions getOptions() {
                return ToolCallingChatOptions.builder().build();
            }

            @Override public ChatResponse call(Prompt prompt) {
                return switch (rounds.getAndIncrement()) {
                    case 0 -> toolCall("query_upcoming_marathons",
                            "{\"city\":\"重庆\",\"month\":\"2026-12\",\"distance\":\"HALF_MARATHON\","
                                    + "\"featured\":true,\"domestic_only\":true}");
                    case 1 -> {
                        assertThat(prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                                .map(ToolResponseMessage.class::cast).flatMap(message -> message.getResponses().stream())
                                .map(ToolResponseMessage.ToolResponse::responseData)).anyMatch(text -> text.contains("NO_MATCH"));
                        yield toolCall("get_marathon_podium_results",
                                "{\"race_name\":\"重庆半马\",\"year\":2025,\"category\":\"Women\"}");
                    }
                    default -> {
                        assertThat(prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                                .map(ToolResponseMessage.class::cast).flatMap(message -> message.getResponses().stream())
                                .map(ToolResponseMessage.ToolResponse::responseData)).anyMatch(text -> text.contains("NOT_CACHED"));
                        yield response("暂无已核验的成绩。");
                    }
                };
            }
        };
        var service = new RunAgentService(ChatClient.builder(model), new PromptCatalog(resource("chat"), resource("intent")),
                () -> new org.springframework.ai.tool.ToolCallback[0], memory(),
                cn.watsonzhu.runagent.observability.ObservationTestSupport.noop(), Optional.of(new MarathonTools(marathons)));

        var result = service.agent("race", "12月有哪些国内重点半马，重庆的？去年重庆半马女子组前三是谁？");

        assertThat(result.toolCallCount()).isEqualTo(2);
        assertThat(result.content()).contains("暂无已核验的成绩");
        verify(marathons).podium("重庆半马", 2025, "Women", null, false, false);
    }

    @Test
    void agentExecutesThreeDynamicToolCallsAndCountsThem() {
        RunningDataService data = mock(RunningDataService.class);
        LocalDate recentStart = LocalDate.of(2026, 8, 1);
        LocalDate recentEnd = LocalDate.of(2026, 8, 30);
        LocalDate previousStart = LocalDate.of(2026, 7, 2);
        LocalDate previousEnd = LocalDate.of(2026, 7, 31);
        when(data.summarize(recentStart, recentEnd))
                .thenReturn(new RunningSummary(recentStart, recentEnd, 5, 50, 18000));
        when(data.summarize(previousStart, previousEnd))
                .thenReturn(new RunningSummary(previousStart, previousEnd, 3, 30, 12000));
        when(data.recentRuns(recentStart, recentEnd, 5))
                .thenReturn(List.of(new RunningActivitySummary(1, recentEnd, 10, 3600, 360)));
        AtomicInteger requests = new AtomicInteger();
        ChatModel model = new ChatModel() {
            @Override public ToolCallingChatOptions getOptions() {
                return ToolCallingChatOptions.builder().build();
            }
            @Override public ChatResponse call(Prompt prompt) {
                int round = requests.getAndIncrement();
                assertThat(prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance).count())
                        .isEqualTo(round);
                return switch (round) {
                    case 0 -> toolCall("getRunningSummary", "{" +
                            "\"startDate\":\"2026-08-01\",\"endDate\":\"2026-08-30\"}");
                    case 1 -> toolCall("getRunningSummary", "{" +
                            "\"startDate\":\"2026-07-02\",\"endDate\":\"2026-07-31\"}");
                    case 2 -> toolCall("getRecentRuns", "{" +
                            "\"startDate\":\"2026-08-01\",\"endDate\":\"2026-08-30\",\"limit\":5}");
                    default -> response("Recent period improved based on retrieved data.");
                };
            }
            @Override public Flux<ChatResponse> stream(Prompt prompt) {
                return Flux.error(new UnsupportedOperationException());
            }
        };
        var result = serviceWith(model, data).agent("comparison", "compare two periods and recent runs");
        assertThat(result.conversationId()).isEqualTo("comparison");
        assertThat(result.executionId()).isNotBlank();
        assertThat(result.toolCallCount()).isEqualTo(3);
        assertThat(result.content()).contains("improved");
        assertThat(requests.get()).isEqualTo(4);
        verify(data).summarize(recentStart, recentEnd);
        verify(data).summarize(previousStart, previousEnd);
        verify(data).recentRuns(recentStart, recentEnd, 5);
    }

    @Test
    void agentStopsWhenFrameworkToolLimitIsExceeded() {
        RunningDataService data = mock(RunningDataService.class);
        LocalDate start = LocalDate.of(2026, 8, 1);
        LocalDate end = LocalDate.of(2026, 8, 31);
        when(data.summarize(start, end)).thenReturn(new RunningSummary(start, end, 1, 5, 1500));
        AtomicInteger requests = new AtomicInteger();
        ChatModel model = new ChatModel() {
            @Override public ToolCallingChatOptions getOptions() {
                return ToolCallingChatOptions.builder().build();
            }
            @Override public ChatResponse call(Prompt prompt) {
                requests.incrementAndGet();
                return toolCall("getRunningSummary",
                        "{\"startDate\":\"2026-08-01\",\"endDate\":\"2026-08-31\"}");
            }
            @Override public Flux<ChatResponse> stream(Prompt prompt) {
                return Flux.error(new UnsupportedOperationException());
            }
        };
        var manager = ToolCallingManager.builder().maxCallsPerTool(2).maxTotalToolCalls(3).build();
        var builder = ChatClient.builder(model, ObservationRegistry.NOOP, null, null,
                ToolCallingAdvisor.builder().toolCallingManager(manager));
        var prompts = new PromptCatalog(resource("chat"), resource("intent"));
        var service = new RunAgentService(builder, prompts, () -> org.springframework.ai.support.ToolCallbacks.from(new RunningTools(data)), memory(), cn.watsonzhu.runagent.observability.ObservationTestSupport.noop());
        assertThatThrownBy(() -> service.agent("limit", "keep checking"))
                .isInstanceOf(AgentLimitException.class);
        assertThat(requests.get()).isEqualTo(3);
        org.mockito.Mockito.verify(data, org.mockito.Mockito.times(2)).summarize(start, end);
    }

    @Test
    void agentRetrievesConversationMemoryWhileToolsRemainAvailable() {
        RunningDataService data = mock(RunningDataService.class);
        LocalDate start = LocalDate.of(2026, 8, 1);
        LocalDate end = LocalDate.of(2026, 8, 31);
        when(data.summarize(start, end)).thenReturn(new RunningSummary(start, end, 2, 15, 3600));
        AtomicInteger calls = new AtomicInteger();
        ChatModel model = new ChatModel() {
            @Override public ToolCallingChatOptions getOptions() {
                return ToolCallingChatOptions.builder().build();
            }
            @Override public ChatResponse call(Prompt prompt) {
                int call = calls.getAndIncrement();
                if (call == 2) {
                    assertThat(prompt.getInstructions()).anyMatch(message ->
                            message instanceof UserMessage && message.getText().equals("first period"));
                    assertThat(prompt.getInstructions()).anyMatch(message ->
                            message instanceof AssistantMessage && message.getText().equals("First answer"));
                    assertThat(prompt.getInstructions()).noneMatch(ToolResponseMessage.class::isInstance);
                }
                if (call == 4) {
                    assertThat(prompt.getInstructions()).noneMatch(message ->
                            message instanceof UserMessage && message.getText().equals("first period"));
                }
                return switch (call) {
                    case 0, 2 -> toolCall("getRunningSummary",
                            "{\"startDate\":\"2026-08-01\",\"endDate\":\"2026-08-31\"}");
                    case 1 -> response("First answer");
                    case 3 -> response("Follow-up answer");
                    default -> response("Other conversation");
                };
            }
            @Override public Flux<ChatResponse> stream(Prompt prompt) {
                return Flux.error(new UnsupportedOperationException());
            }
        };
        ChatMemory memory = memory();
        PromptCatalog prompts = new PromptCatalog(resource("Chat"), resource("Intent"));
        RunAgentService service = new RunAgentService(ChatClient.builder(model), prompts, () -> org.springframework.ai.support.ToolCallbacks.from(new RunningTools(data)), memory, cn.watsonzhu.runagent.observability.ObservationTestSupport.noop());
        var first = service.agent("A", "first period");
        var second = service.agent("A", "follow up");
        var other = service.agent("B", "separate");

        assertThat(first.conversationId()).isEqualTo("A");
        assertThat(second.conversationId()).isEqualTo("A");
        assertThat(second.executionId()).isNotEqualTo(first.executionId());
        assertThat(first.toolCallCount()).isEqualTo(1);
        assertThat(second.toolCallCount()).isEqualTo(1);
        assertThat(other.conversationId()).isEqualTo("B");
        assertThat(memory.get("A")).hasSize(4).noneMatch(ToolResponseMessage.class::isInstance);
        assertThat(memory.get("B")).hasSize(2);
        org.mockito.Mockito.verify(data, org.mockito.Mockito.times(2)).summarize(start, end);
    }

    @Test
    void agentGeneratesConversationIdWhenMissing() {
        RunAgentService service = serviceWith(new StubChatModel("hello"));
        var first = service.agent(null, "hello");
        var second = service.agent(null, "hello again");
        assertThat(first.conversationId()).matches("[a-f0-9-]{36}");
        assertThat(second.conversationId()).isNotEqualTo(first.conversationId());
        assertThat(second.executionId()).isNotEqualTo(first.executionId());
    }

    @Test
    void chatUsesAStubChatModelWithoutExternalCalls() {
        RunningDataService data = mock(RunningDataService.class);
        RunAgentService service = serviceWith(new StubChatModel("stub answer"), data);

        assertThat(service.chat("What is an easy run?")).isEqualTo("stub answer");
        verifyNoInteractions(data);
    }

    @Test
    void chatExecutesRegisteredToolThenReturnsModelAnswer() {
        RunningDataService data = mock(RunningDataService.class);
        LocalDate start = LocalDate.of(2026, 8, 1);
        LocalDate end = LocalDate.of(2026, 8, 31);
        when(data.summarize(start, end)).thenReturn(new RunningSummary(start, end, 2, 15.0, 3600));
        AtomicInteger calls = new AtomicInteger();
        ChatModel model = new ChatModel() {
            @Override
            public ToolCallingChatOptions getOptions() {
                // 测试模型也要声明支持 ToolCallingChatOptions，ChatClient 才会携带工具定义。
                return ToolCallingChatOptions.builder().build();
            }

            @Override
            public ChatResponse call(Prompt prompt) {
                // 第一回合模拟模型选择 Tool；第二回合检查 Spring AI 已把 Java 执行结果放回对话。
                if (calls.getAndIncrement() == 0) {
                    return new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                            .content("")
                            .toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function",
                                    "getRunningSummary", "{\"startDate\":\"2026-08-01\",\"endDate\":\"2026-08-31\"}")))
                            .build())));
                }
                assertThat(prompt.getInstructions()).anyMatch(ToolResponseMessage.class::isInstance);
                ToolResponseMessage toolResult = prompt.getInstructions().stream()
                        .filter(ToolResponseMessage.class::isInstance)
                        .map(ToolResponseMessage.class::cast)
                        .findFirst().orElseThrow();
                assertThat(toolResult.getResponses().getFirst().responseData())
                        .contains("runCount", "totalDistanceKm", "totalDurationSeconds")
                        .doesNotContain("summary_polyline");
                return response("You ran 15 km in August.");
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                return Flux.error(new UnsupportedOperationException());
            }
        };

        assertThat(serviceWith(model, data).chat("How far did I run in August?"))
                .isEqualTo("You ran 15 km in August.");
        assertThat(calls.get()).isEqualTo(2);
        verify(data).summarize(start, end);
    }

    @Test
    void streamingExecutesToolBeforeEmittingFinalAnswer() {
        RunningDataService data = mock(RunningDataService.class);
        LocalDate start = LocalDate.of(2026, 8, 1);
        LocalDate end = LocalDate.of(2026, 8, 31);
        when(data.summarize(start, end)).thenReturn(new RunningSummary(start, end, 2, 15.0, 3600));
        AtomicInteger calls = new AtomicInteger();
        ChatModel model = new ChatModel() {
            @Override
            public ToolCallingChatOptions getOptions() {
                return ToolCallingChatOptions.builder().build();
            }

            @Override
            public ChatResponse call(Prompt prompt) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                if (calls.getAndIncrement() == 0) {
                    return Flux.just(toolCallResponse());
                }
                assertThat(prompt.getInstructions()).anyMatch(ToolResponseMessage.class::isInstance);
                return Flux.just(response("You ran 15 km in August."));
            }
        };

        StepVerifier.create(serviceWith(model, data).stream("How far did I run in August?"))
                .expectNext("You ran 15 km in August.")
                .verifyComplete();
        assertThat(calls.get()).isEqualTo(2);
        verify(data).summarize(start, end);
    }

    @Test
    void streamUsesTheReactiveChatModelStream() {
        RunAgentService service = serviceWith(new StubChatModel("unused", "Hello", " runner"));

        StepVerifier.create(service.stream("hello"))
                .expectNext("Hello", " runner")
                .verifyComplete();
    }

    @Test
    void streamingErrorIsSanitizedAndCancellationPropagates() {
        AtomicBoolean cancelled = new AtomicBoolean();
        ChatModel model = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                if (prompt.getContents().contains("fail")) {
                    return Flux.error(new IllegalStateException("private provider detail"));
                }
                return Flux.<ChatResponse>never().doOnCancel(() -> cancelled.set(true));
            }
        };
        RunAgentService service = serviceWith(model);

        StepVerifier.create(service.stream("fail"))
                .expectError(AiRequestException.class)
                .verify();
        StepVerifier.create(service.stream("wait"))
                .thenCancel()
                .verify();
        assertThat(cancelled.get()).isTrue();
    }

    @Test
    void parseRunningIntentUsesSpringAiEntityMapping() {
        String structuredResponse = """
                {
                  "intent": "RUNNING_ANALYSIS",
                  "startDate": "2026-08-01",
                  "endDate": "2026-08-31",
                  "originalQuestion": "model value"
                }
                """;
        RunAgentService service = serviceWith(new StubChatModel(structuredResponse));

        RunningIntent intent = service.parseRunningIntent("帮我分析最近一个月的跑步情况");

        assertThat(intent.intent()).isEqualTo(RunningIntentType.RUNNING_ANALYSIS);
        assertThat(intent.startDate()).isEqualTo(LocalDate.of(2026, 8, 1));
        assertThat(intent.endDate()).isEqualTo(LocalDate.of(2026, 8, 31));
        assertThat(intent.originalQuestion()).isEqualTo("帮我分析最近一个月的跑步情况");
    }

    @Test
    void normalizeIntentPreservesDatesAndUsesExactQuestion() {
        RunningIntent modelResult = new RunningIntent(
                RunningIntentType.RUNNING_ANALYSIS,
                LocalDate.of(2026, 8, 1),
                LocalDate.of(2026, 8, 31),
                "model changed this value");

        RunningIntent normalized = RunAgentService.normalizeIntent(modelResult, "帮我分析最近一个月的跑步情况");

        assertThat(normalized.intent()).isEqualTo(RunningIntentType.RUNNING_ANALYSIS);
        assertThat(normalized.startDate()).isEqualTo(LocalDate.of(2026, 8, 1));
        assertThat(normalized.endDate()).isEqualTo(LocalDate.of(2026, 8, 31));
        assertThat(normalized.originalQuestion()).isEqualTo("帮我分析最近一个月的跑步情况");
    }

    @Test
    void normalizeIntentRejectsAnInvalidDateRange() {
        RunningIntent modelResult = new RunningIntent(
                RunningIntentType.RUNNING_SUMMARY,
                LocalDate.of(2026, 8, 31),
                LocalDate.of(2026, 8, 1),
                null);

        assertThatThrownBy(() -> RunAgentService.normalizeIntent(modelResult, "question"))
                .isInstanceOf(StructuredOutputException.class)
                .hasMessageContaining("startDate");
    }

    @Test
    void runningIntentDefaultsMissingTypeToUnknown() {
        RunningIntent intent = new RunningIntent(null, null, null, "question");

        assertThat(intent.intent()).isEqualTo(RunningIntentType.UNKNOWN);
    }

    @Test
    void citedAnswersRequestAWiderOutputLimitAndThinkingCanBeDisabled() throws Exception {
        var requests = new java.util.ArrayList<tools.jackson.databind.JsonNode>();
        var server = gateway(requests, () -> reply("{\"paragraphs\":[{\"text\":\"先建立每周的轻松跑基础。\",\"sourceRefs\":[\"E1\"]}]}", "stop"));
        try {
            var model = model(server);
            var generation = siteChat(model, true).privateChatWithBookCitations("半马怎么练", "[E1] 合成资料", List.of());
            siteChat(model, true).privateChat("半马怎么练", "[E1] 合成资料");
            siteChat(model, false).privateChat("你好");

            assertThat(generation.outcome()).isEqualTo(CitedGeneration.Outcome.PARSED);
            assertThat(requests.stream().map(request -> request.path("max_tokens").asInt())).containsExactly(3000, 1500, 1500);
            assertThat(requests.get(0).path("thinking").path("type").asString()).isEqualTo("disabled");
            assertThat(requests.get(1).path("thinking").path("type").asString()).isEqualTo("disabled");
            assertThat(requests.get(2).has("thinking")).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aCompletionCutByTheOutputLimitKeepsItsWholeParagraphs() throws Exception {
        var requests = new java.util.ArrayList<tools.jackson.databind.JsonNode>();
        var server = gateway(requests, () -> reply(
                "{\"paragraphs\":[{\"text\":\"先建立每周的轻松跑基础。\",\"sourceRefs\":[\"E1\"]},{\"text\":\"随后加入每周一节的阈值课", "length"));
        try {
            var generation = siteChat(model(server), false)
                    .privateChatWithBookCitations("半马怎么练", "[E1] 合成资料", List.of());

            assertThat(generation.outcome()).isEqualTo(CitedGeneration.Outcome.SALVAGED);
            assertThat(generation.answer().paragraphs()).hasSize(1);
            assertThat(generation.answer().paragraphs().getFirst().text()).isEqualTo("先建立每周的轻松跑基础。");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aStreamedCitedAnswerHandsOverEachWholeParagraphWhileTheModelIsStillWriting() throws Exception {
        var hold = new java.util.concurrent.CountDownLatch(1);
        var server = streamGateway(hold, false, 200,
                "{\"paragraphs\":[{\"text\":\"先建立每周的轻松跑基础。\",\"sourceRefs\":[\"E1\"]},",
                "{\"text\":\"随后加入每周一节的阈值课。\",\"sourceRefs\":[]}]}");
        try {
            var paragraphs = new java.util.concurrent.CopyOnWriteArrayList<CitedBookAnswer.Paragraph>();
            var generation = java.util.concurrent.CompletableFuture.supplyAsync(() -> siteChat(model(server), false)
                    .privateChatWithBookCitations("半马怎么练", "[E1] 合成资料", List.of(), Intent.PERSONAL_TRAINING_DECISION, paragraphs::add));
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (paragraphs.isEmpty() && System.nanoTime() < deadline) Thread.sleep(20);

            // The provider is holding its last chunk, so the first paragraph left before the completion ended.
            assertThat(paragraphs).hasSize(1);
            assertThat(generation).isNotDone();
            hold.countDown();
            var result = generation.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(result.outcome()).isEqualTo(CitedGeneration.Outcome.PARSED);
            assertThat(paragraphs).hasSize(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aStreamedCitedAnswerKeepsTheFinishReasonAndUsageFromTheProvidersLastFrames() throws Exception {
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(RunAgentService.class);
        logger.addAppender(logs);
        logs.start();
        try {
            var reported = streamGateway(true, null, false, 200,
                    "{\"paragraphs\":[{\"text\":\"先建立每周的轻松跑基础。\",\"sourceRefs\":[\"E1\"]}]}");
            var silent = streamGateway(null, false, 200,
                    "{\"paragraphs\":[{\"text\":\"先建立每周的轻松跑基础。\",\"sourceRefs\":[\"E1\"]}]}");
            try {
                var service = siteChat(model(reported), false);
                assertThat(service.privateChatWithBookCitations("半马怎么练", "[E1] 合成资料", List.of(),
                        Intent.PERSONAL_TRAINING_DECISION, paragraph -> { }).outcome()).isEqualTo(CitedGeneration.Outcome.PARSED);
                assertThat(siteChat(model(silent), false).privateChatWithBookCitations("半马怎么练", "[E1] 合成资料", List.of(),
                        Intent.PERSONAL_TRAINING_DECISION, paragraph -> { }).outcome()).isEqualTo(CitedGeneration.Outcome.PARSED);
            } finally {
                reported.stop(0);
                silent.stop(0);
            }
            var lines = logs.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .filter(line -> line.startsWith("Site chat answer")).toList();
            assertThat(lines).hasSize(2);
            assertThat(lines.get(0)).startsWith("Site chat answer cited=true finishReason=STOP promptTokens=12 completionTokens=34 ");
            // A provider that reports no usage leaves the cost unknown; it is never logged as zero.
            assertThat(lines.get(1)).startsWith("Site chat answer cited=true finishReason=none promptTokens=unknown completionTokens=unknown ");
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test
    void aStreamThatEndsInsideAParagraphKeepsTheWholeOnes() throws Exception {
        var server = streamGateway(null, true, 200,
                "{\"paragraphs\":[{\"text\":\"先建立每周的轻松跑基础。\",\"sourceRefs\":[\"E1\"]},{\"text\":\"随后加入每周一节的阈值课");
        try {
            var generation = siteChat(model(server), false).privateChatWithBookCitations("半马怎么练", "[E1] 合成资料", List.of(),
                    Intent.PERSONAL_TRAINING_DECISION, paragraph -> { });

            assertThat(generation.outcome()).isEqualTo(CitedGeneration.Outcome.SALVAGED);
            assertThat(generation.answer().paragraphs()).hasSize(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aStreamThatFailsBeforeAnyParagraphIsARequestFailure() throws Exception {
        var server = streamGateway(null, false, 500);
        try {
            assertThatThrownBy(() -> siteChat(model(server), false).privateChatWithBookCitations("半马怎么练", "[E1] 合成资料",
                    List.of(), Intent.PERSONAL_TRAINING_DECISION, paragraph -> { })).isInstanceOf(AiRequestException.class);
        } finally {
            server.stop(0);
        }
    }

    /** Streams OpenAI-compatible chunks. hold parks the provider after the first chunk; drop ends without a final marker. */
    private static com.sun.net.httpserver.HttpServer streamGateway(java.util.concurrent.CountDownLatch hold, boolean drop,
                                                                   int status, String... chunks) throws java.io.IOException {
        return streamGateway(false, hold, drop, status, chunks);
    }

    /** reported adds the finish and usage frames a provider sends after the last content chunk. */
    private static com.sun.net.httpserver.HttpServer streamGateway(boolean reported, java.util.concurrent.CountDownLatch hold,
                                                                   boolean drop, int status, String... chunks)
            throws java.io.IOException {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            if (status != 200) {
                exchange.sendResponseHeaders(status, -1);
                exchange.close();
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var stream = exchange.getResponseBody()) {
                for (int i = 0; i < chunks.length; i++) {
                    if (i == 1) hold.await();
                    stream.write((chunk(chunks[i]) + "\n").getBytes(StandardCharsets.UTF_8));
                    stream.flush();
                }
                if (reported) {
                    stream.write(finalFrame("stop", null).getBytes(StandardCharsets.UTF_8));
                    stream.write(finalFrame(null, new int[] {12, 34}).getBytes(StandardCharsets.UTF_8));
                }
                if (!drop) stream.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (java.io.IOException closed) {
                // The parser had every paragraph and cancelled the request.
            }
        });
        server.start();
        return server;
    }

    private static String chunk(String content) {
        var chunk = new tools.jackson.databind.json.JsonMapper().createObjectNode();
        chunk.put("id", "synthetic").put("object", "chat.completion.chunk").put("created", 0).put("model", "synthetic");
        var choice = chunk.putArray("choices").addObject();
        choice.put("index", 0);
        choice.putObject("delta").put("content", content);
        choice.putNull("finish_reason");
        return "data: " + chunk + "\n\n";
    }

    private static String finalFrame(String finishReason, int[] tokens) {
        var frame = new tools.jackson.databind.json.JsonMapper().createObjectNode();
        frame.put("id", "synthetic").put("object", "chat.completion.chunk").put("created", 0).put("model", "synthetic");
        if (finishReason == null) {
            frame.putArray("choices");
            frame.putObject("usage").put("prompt_tokens", tokens[0]).put("completion_tokens", tokens[1])
                    .put("total_tokens", tokens[0] + tokens[1]);
        } else {
            var choice = frame.putArray("choices").addObject();
            choice.put("index", 0);
            choice.putObject("delta");
            choice.put("finish_reason", finishReason);
        }
        return "data: " + frame + "\n\n";
    }

    private static com.sun.net.httpserver.HttpServer gateway(List<tools.jackson.databind.JsonNode> requests,
            java.util.function.Supplier<String> reply) throws java.io.IOException {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requests.add(new tools.jackson.databind.json.JsonMapper().readTree(exchange.getRequestBody().readAllBytes()));
            byte[] body = reply.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var stream = exchange.getResponseBody()) {
                stream.write(body);
            }
        });
        server.start();
        return server;
    }

    private static String reply(String content, String finishReason) {
        return new tools.jackson.databind.json.JsonMapper().writeValueAsString(Map.of("id", "synthetic",
                "object", "chat.completion", "created", 0, "model", "synthetic", "choices",
                List.of(Map.of("index", 0, "message", Map.of("role", "assistant", "content", content),
                        "finish_reason", finishReason))));
    }

    private static org.springframework.ai.openai.OpenAiChatModel model(com.sun.net.httpserver.HttpServer server) {
        return org.springframework.ai.openai.OpenAiChatModel.builder().options(org.springframework.ai.openai.OpenAiChatOptions
                .builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                .apiKey("synthetic-key").model("synthetic").maxRetries(0).build()).build();
    }

    private static RunAgentService siteChat(org.springframework.ai.openai.OpenAiChatModel model, boolean disableThinking) {
        return new RunAgentService(ChatClient.builder(model), new PromptCatalog(resource("chat"), resource("intent")),
                () -> new org.springframework.ai.tool.ToolCallback[0], memory(),
                cn.watsonzhu.runagent.observability.ObservationTestSupport.noop(), Optional.empty(), disableThinking);
    }

    private static RunAgentService serviceWith(ChatModel chatModel) {
        return serviceWith(chatModel, mock(RunningDataService.class));
    }

    private static RunAgentService serviceWith(ChatModel chatModel, RunningDataService data) {
        PromptCatalog prompts = new PromptCatalog(
                resource("You are RunAgent."),
                resource("Classify the running intent. Today is {{CURRENT_DATE}}."));
        return new RunAgentService(ChatClient.builder(chatModel), prompts,
                () -> org.springframework.ai.support.ToolCallbacks.from(new RunningTools(data)), memory(), cn.watsonzhu.runagent.observability.ObservationTestSupport.noop());
    }

    private static ChatMemory memory() {
        return MessageWindowChatMemory.builder().maxMessages(20).build();
    }

    private static ByteArrayResource resource(String content) {
        return new ByteArrayResource(content.getBytes(StandardCharsets.UTF_8));
    }

    private static ChatResponse response(String content) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(content))));
    }

    private static ChatResponse toolCallResponse() {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", "getRunningSummary",
                        "{\"startDate\":\"2026-08-01\",\"endDate\":\"2026-08-31\"}")))
                .build())));
    }

    private static ChatResponse toolCall(String name, String arguments) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", name, arguments)))
                .build())));
    }

    private static final class StubChatModel implements ChatModel {

        private final String callContent;
        private final List<String> streamContent;

        private StubChatModel(String callContent, String... streamContent) {
            this.callContent = callContent;
            this.streamContent = List.of(streamContent);
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            return response(callContent);
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.fromIterable(streamContent).map(RunAgentServiceTest::response);
        }
    }
}
