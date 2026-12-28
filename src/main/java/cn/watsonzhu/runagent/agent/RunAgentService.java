package cn.watsonzhu.runagent.agent;

import java.io.IOException;
import java.io.Reader;
import java.time.Duration;
import cn.watsonzhu.runagent.evidence.AdviceAnswer;
import cn.watsonzhu.runagent.service.SiteChatRoute;
import cn.watsonzhu.runagent.service.SiteChatRoute.Intent;
import cn.watsonzhu.runagent.observability.RunAgentObservation;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import cn.watsonzhu.runagent.exception.AiRequestException;
import cn.watsonzhu.runagent.exception.AgentLimitException;
import cn.watsonzhu.runagent.exception.StructuredOutputException;
import cn.watsonzhu.runagent.marathon.MarathonTools;
import cn.watsonzhu.runagent.model.CitedBookAnswer;
import cn.watsonzhu.runagent.model.CitedGeneration;
import cn.watsonzhu.runagent.model.RunningIntent;
import cn.watsonzhu.runagent.model.AgentResponse;
import cn.watsonzhu.runagent.prompt.PromptCatalog;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.messages.UserMessage;
import cn.watsonzhu.runagent.conversation.ChatHistory;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.model.tool.ToolCallLimitExceededException;
import org.springframework.ai.model.tool.ToolCallLimitExceededException;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

/** 集中管理模型调用；Controller 只处理 HTTP，Tool 和数据读取也各有独立职责。 */
@Service
public class RunAgentService {

    private static final Logger log = LoggerFactory.getLogger(RunAgentService.class);
    // 引用回答在可见文本外还带 JSON 结构，输出上限需要比普通回答更宽，否则长回答会在中途被截断。
    private static final int ANSWER_MAX_TOKENS = 1500;
    private static final int CITED_MAX_TOKENS = 3000;

    private final RunAgentObservation observations;
    private final ChatClient chatClient;
    private final PromptCatalog prompts;
    private final ToolCallbackProvider tools;
    private final ToolCallback[] marathonTools;
    private final ChatMemory chatMemory;
    private final MessageChatMemoryAdvisor memoryAdvisor;
    private final boolean answerDisableThinking;

    public RunAgentService(ChatClient.Builder chatClientBuilder, PromptCatalog prompts,
                           @Qualifier("agentTools") ToolCallbackProvider tools,
                           ChatMemory chatMemory, RunAgentObservation observations) {
        this(chatClientBuilder, prompts, tools, chatMemory, observations, Optional.empty());
    }

    public RunAgentService(ChatClient.Builder chatClientBuilder, PromptCatalog prompts,
                           @Qualifier("agentTools") ToolCallbackProvider tools,
                           ChatMemory chatMemory, RunAgentObservation observations, Optional<MarathonTools> marathons) {
        this(chatClientBuilder, prompts, tools, chatMemory, observations, marathons, false);
    }

    @Autowired
    public RunAgentService(ChatClient.Builder chatClientBuilder, PromptCatalog prompts,
                           @Qualifier("agentTools") ToolCallbackProvider tools,
                           ChatMemory chatMemory, RunAgentObservation observations, Optional<MarathonTools> marathons,
                           @Value("${run-agent.private-chat.answer-disable-thinking:false}") boolean answerDisableThinking) {
        this.answerDisableThinking = answerDisableThinking;
        this.observations = observations;
        this.chatClient = chatClientBuilder.build();
        this.prompts = prompts;
        this.tools = tools;
        this.marathonTools = marathons.map(ToolCallbacks::from).orElseGet(() -> new ToolCallback[0]);
        this.chatMemory = chatMemory;
        this.memoryAdvisor = MessageChatMemoryAdvisor.builder(chatMemory).build();
    }

    public String chat(String message) {
        long startedAt = System.nanoTime();
        log.info("AI chat request started");
        try {
            // .tools() 提供工具定义；模型只会请求调用，Spring AI 的 ToolCallingAdvisor 才会执行 Java 方法并再次请求模型。
            // 普通 Chat 只需要最终文本；ToolContext 是 Java 工具方法所需的应用侧上下文，不会进入模型参数。
            String content = chatClient.prompt()
                    .system(prompts.chatSystemPrompt())
                    .user(message)
                    .tools(tools)
                    .toolContext(Map.of("requestType", "chat"))
                    .call()
                    .content();
            log.info("AI final response completed in {} ms", elapsedMillis(startedAt));
            return content == null ? "" : content;
        } catch (RuntimeException exception) {
            log.warn("AI chat request failed after {} ms", elapsedMillis(startedAt));
            throw new AiRequestException("Chat model invocation failed", exception);
        }
    }

    public String privateChat(String message) {
        return privateChat(message, "");
    }

    public String privateChat(String message, String evidence) {
        return privateChat(message, evidence, List.of());
    }

    public String privateChat(String message, String evidence, List<ChatHistory.Entry> history) {
        return privateChat(message, evidence, history, SiteChatRoute.detect(message).intent());
    }

    public String privateChat(String message, String evidence, List<ChatHistory.Entry> history, Intent intent) {
        return privateChat(message, evidence, history, intent, false);
    }

    /** forecast tells the prompt that the question is about conditions, which adds the rules for using a forecast. */
    public String privateChat(String message, String evidence, List<ChatHistory.Entry> history, Intent intent, boolean forecast) {
        return privateChatContent(message, evidence, history, intent, "", ANSWER_MAX_TOKENS, false, forecast);
    }

    public String siteAdvice(String message, String evidence, List<ChatHistory.Entry> history, Intent intent,
                             AdviceAnswer policy) {
        return privateChatContent(message, evidence, policy.history(history), intent, prompts.siteAdvicePrompt(policy),
                ANSWER_MAX_TOKENS, false, policy.forecast());
    }

    public CitedGeneration citedSiteAdvice(String message, String evidence, List<ChatHistory.Entry> history, Intent intent,
                                            AdviceAnswer policy) {
        return CitedAnswerParser.parse(privateChatContent(message, evidence, policy.history(history), intent,
                prompts.siteAdvicePrompt(policy) + "\n" + prompts.runningBookCitationsPrompt() + "\n" + CitedAnswerParser.format(),
                CITED_MAX_TOKENS, true, policy.forecast()));
    }

    public CitedGeneration privateChatWithBookCitations(String message, String evidence, List<ChatHistory.Entry> history) {
        return privateChatWithBookCitations(message, evidence, history, SiteChatRoute.detect(message).intent());
    }

    public CitedGeneration privateChatWithBookCitations(String message, String evidence, List<ChatHistory.Entry> history,
                                                        Intent intent) {
        return privateChatWithBookCitations(message, evidence, history, intent, false);
    }

    public CitedGeneration privateChatWithBookCitations(String message, String evidence, List<ChatHistory.Entry> history,
                                                        Intent intent, boolean forecast) {
        return CitedAnswerParser.parse(privateChatContent(message, evidence, history, intent,
                "\n" + prompts.runningBookCitationsPrompt() + "\n" + CitedAnswerParser.format(), CITED_MAX_TOKENS, true, forecast));
    }

    /**
     * Blocks until the completion ends, handing each whole paragraph to the listener while the model is still writing.
     * A connection that drops counts like a completion cut at the output limit: whole paragraphs are kept.
     */
    public CitedGeneration privateChatWithBookCitations(String message, String evidence, List<ChatHistory.Entry> history,
                                                        Intent intent, Consumer<CitedBookAnswer.Paragraph> listener) {
        return privateChatWithBookCitations(message, evidence, history, intent, false, listener);
    }

    public CitedGeneration privateChatWithBookCitations(String message, String evidence, List<ChatHistory.Entry> history,
                                                        Intent intent, boolean forecast, Consumer<CitedBookAnswer.Paragraph> listener) {
        long startedAt = System.nanoTime();
        var request = privateChatPrompt(message, evidence, history, intent,
                "\n" + prompts.runningBookCitationsPrompt() + "\n" + CitedAnswerParser.format(), CITED_MAX_TOKENS, forecast);
        // Chunks cross from the provider thread to this one through a queue, so the parser reads them as one character stream.
        var chunks = new LinkedBlockingQueue<Chunk>();
        var finishReason = new AtomicReference<String>();
        var usage = new AtomicReference<Usage>();
        var finished = new CountDownLatch(1);
        var subscription = new AtomicReference<Disposable>();
        try {
            subscription.set(request.stream().chatResponse().subscribe(response -> {
                // The finish reason and the usage travel in the provider's last frames, often in separate ones.
                if (response.getResult() != null && response.getResult().getMetadata() != null
                        && response.getResult().getMetadata().getFinishReason() != null) {
                    finishReason.compareAndSet(null, response.getResult().getMetadata().getFinishReason());
                }
                if (reported(response)) usage.set(response.getMetadata().getUsage());
                String text = text(response);
                if (!text.isEmpty()) chunks.add(new Chunk(text, null));
            }, failure -> {
                finished.countDown();
                chunks.add(new Chunk(null, failure));
            }, () -> {
                finished.countDown();
                chunks.add(Chunk.END);
            }));
            var reader = new ChunkReader(chunks);
            CitedGeneration generation = CitedAnswerParser.parse(reader, listener);
            // A failure after a whole paragraph reads like a cut. Before any, nothing was answered: report the failure.
            if (generation == CitedGeneration.EMPTY && reader.failure != null) throw reader.failure;
            // The last paragraph can arrive before the stream ends. Waiting briefly keeps the answer's cost observable.
            finished.await(FRAMES_WAIT.toMillis(), TimeUnit.MILLISECONDS);
            logAnswer(true, finishReason.get(), usage.get(), startedAt);
            return generation;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AiRequestException("Private chat model invocation failed", interrupted);
        } catch (CancellationException | AiRequestException failure) {
            throw failure;
        } catch (RuntimeException exception) {
            throw new AiRequestException("Private chat model invocation failed", exception);
        } finally {
            // After the wait, anything the provider still sends is no longer needed.
            if (subscription.get() != null) subscription.get().dispose();
        }
    }

    private static String text(ChatResponse response) {
        return response == null || response.getResult() == null || response.getResult().getOutput() == null
                || response.getResult().getOutput().getText() == null ? "" : response.getResult().getOutput().getText();
    }

    private static final Duration FRAMES_WAIT = Duration.ofSeconds(2);

    private record Chunk(String text, Throwable failure) {
        private static final Chunk END = new Chunk(null, null);
    }

    /** Serves provider chunks to a character parser: one thread receives while another reads. */
    private static final class ChunkReader extends Reader {
        private final BlockingQueue<Chunk> chunks;
        private String current = "";
        private int position;
        private AiRequestException failure;

        private ChunkReader(BlockingQueue<Chunk> chunks) { this.chunks = chunks; }

        @Override
        public int read(char[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            while (position == current.length()) {
                Chunk next;
                try {
                    next = chunks.take();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting for the model");
                }
                if (next == Chunk.END) return -1;
                if (next.failure() != null) throw failure = new AiRequestException("Private chat model invocation failed", next.failure());
                current = next.text();
                position = 0;
            }
            int size = Math.min(length, current.length() - position);
            current.getChars(position, position + size, buffer, offset);
            position += size;
            return size;
        }

        @Override
        public int read() throws IOException {
            char[] single = new char[1];
            int read = read(single, 0, 1);
            return read < 0 ? -1 : single[0];
        }

        @Override
        public void close() {
            chunks.add(Chunk.END);
        }
    }

    private String privateChatContent(String message, String evidence, List<ChatHistory.Entry> history, Intent intent,
                                      String responseFormat, int maxTokens, boolean cited, boolean forecast) {
        long startedAt = System.nanoTime();
        try {
            // content() 会丢掉 finishReason，而它是判断回答是否被输出上限截断的唯一信号。
            ChatResponse response = privateChatPrompt(message, evidence, history, intent, responseFormat, maxTokens, forecast)
                    .call().chatResponse();
            logAnswer(cited, response == null || response.getResult() == null || response.getResult().getMetadata() == null
                    ? null : response.getResult().getMetadata().getFinishReason(),
                    response == null || response.getMetadata() == null ? null : response.getMetadata().getUsage(), startedAt);
            if (response == null || response.getResult() == null || response.getResult().getOutput() == null) return "";
            if (intent == Intent.PERFORMANCE_ASSESSMENT) {
                var result = response.getResult();
                var reason = result.getMetadata() == null ? null : result.getMetadata().getFinishReason();
                if (result.getOutput().hasToolCalls() || reason != null && !reason.isBlank()
                        && !"stop".equalsIgnoreCase(reason)) return "";
            }
            return response.getResult().getOutput().getText();
        } catch (RuntimeException exception) {
            throw new AiRequestException("Private chat model invocation failed", exception);
        }
    }

    /**
     * Whether a frame carried the provider's usage. Frames without one still carry a usage object holding zeros that
     * nobody measured, and a real generation always reads at least one prompt token.
     */
    private static boolean reported(ChatResponse response) {
        return response.getMetadata() != null && response.getMetadata().getUsage() != null
                && response.getMetadata().getUsage().getPromptTokens() > 0;
    }

    /** 只记录生成元数据：Prompt、回答正文和供应商错误细节都不进入日志。 */
    private static void logAnswer(boolean cited, String reason, Usage usage, long startedAt) {
        // A zero nobody measured is logged as unknown, never as a cost of zero.
        boolean measured = usage != null && usage.getPromptTokens() > 0;
        log.info("Site chat answer cited={} finishReason={} promptTokens={} completionTokens={} latencyMs={}", cited,
                reason != null && reason.matches("[A-Za-z_]{1,32}") ? reason : reason == null ? "none" : "other",
                measured ? String.valueOf(usage.getPromptTokens()) : "unknown",
                measured ? String.valueOf(usage.getCompletionTokens()) : "unknown", elapsedMillis(startedAt));
    }

    public Flux<String> privateChatStream(String message, String evidence, List<ChatHistory.Entry> history, Intent intent) {
        return privateChatStream(message, evidence, history, intent, false);
    }

    public Flux<String> privateChatStream(String message, String evidence, List<ChatHistory.Entry> history, Intent intent,
                                          boolean forecast) {
        return Flux.defer(() -> privateChatPrompt(message, evidence, history, intent, "", ANSWER_MAX_TOKENS, forecast)
                        .stream().content())
                .filter(text -> !text.isEmpty())
                .onErrorMap(exception -> new AiRequestException("Private chat model invocation failed", exception));
    }

    private ChatClient.ChatClientRequestSpec privateChatPrompt(String message, String evidence, List<ChatHistory.Entry> history,
                                                               Intent intent, String responseFormat, int maxTokens, boolean forecast) {
        Intent resolved = intent == null ? SiteChatRoute.detect(message).intent() : intent;
        var request = chatClient.prompt()
                .system(prompts.siteChatSystemPrompt(resolved, forecast)
                        + "\nInitial intent: " + SiteChatRoute.promptKey(resolved) + responseFormat);
        // 历史帮助解释追问，本轮证据单独追加。旧回答中的数字不能替代当前工具结果。
        var messages = new ArrayList<>(ChatHistory.messages(history));
        if (!evidence.isBlank()) {
            messages.add(new UserMessage("Reference evidence for this request:\n" + evidence));
        }
        if (!messages.isEmpty()) request.messages(messages);
        var options = OpenAiChatOptions.builder().maxTokens(maxTokens);
        if (answerDisableThinking) options.extraBody(Map.of("thinking", Map.of("type", "disabled")));
        return request.user(message).options(options);
    }

    public AgentResponse agent(String requestedConversationId, String message) {
        String conversationId = requestedConversationId == null ? UUID.randomUUID().toString() : requestedConversationId;
        AgentExecutionTrace trace = new AgentExecutionTrace(UUID.randomUUID().toString(), conversationId);
        return observations.agent(trace.executionId(), trace::toolCallCount, () -> executeAgent(conversationId, message, trace));
    }

    private AgentResponse executeAgent(String conversationId, String message, AgentExecutionTrace trace) {
        long startedAt = System.nanoTime();
        try {
            int memoryMessagesBefore = chatMemory.get(conversationId).size();
            log.info("conversationId={} agentExecutionId={} phase=STARTED memoryMessagesBefore={}",
                    conversationId, trace.executionId(), memoryMessagesBefore);
            // 开发接口把工具选择交给模型。站点助手由 Java 先取证，不能把这些回调注册到共享客户端。
            ToolCallback[] agentTools = Stream.concat(Arrays.stream(tools.getToolCallbacks()), Arrays.stream(marathonTools))
                    .toArray(ToolCallback[]::new);
            // Agent 需要完整响应的 finishReason，以识别框架转换后的 Tool 超限结果；content() 会丢掉该元数据。
            ChatResponse response = chatClient.prompt()
                    .system(prompts.agentSystemPrompt() + "\nAvailable tools for this session: "
                            + Arrays.stream(agentTools).map(t -> t.getToolDefinition().name()).toList()
                            + ". If the required tool is absent, clearly state that the data is unavailable.")
                    .user(message)
                    .advisors(memoryAdvisor)
                    .advisors(advisors -> advisors.param(ChatMemory.CONVERSATION_ID, conversationId))
                    .tools((ToolCallbackProvider) () -> agentTools)
                    // 同一请求的 Tool 调用共享 trace，计数与 executionId 不依赖线程局部或全局状态。
                    .toolContext(Map.of(AgentExecutionTrace.CONTEXT_KEY, trace))
                    .call()
                    .chatResponse();
            if (response != null && response.getResult() != null
                    && ToolCallLimitExceededException.FINISH_REASON.equals(
                            response.getResult().getMetadata().getFinishReason())) {
                throw new AgentLimitException();
            }
            String content = response == null || response.getResult() == null
                    ? "" : response.getResult().getOutput().getText();
            int memoryMessagesAfter = chatMemory.get(conversationId).size();
            log.info("conversationId={} agentExecutionId={} phase=COMPLETED toolCalls={} memoryMessagesAfter={} latencyMs={}",
                    conversationId, trace.executionId(), trace.toolCallCount(), memoryMessagesAfter,
                    elapsedMillis(startedAt));
            if (response != null && response.getMetadata() != null
                    && response.getMetadata().getUsage() != null
                    && !(response.getMetadata().getUsage() instanceof EmptyUsage)) {
                var usage = response.getMetadata().getUsage();
                log.info("conversationId={} agentExecutionId={} promptTokens={} completionTokens={} totalTokens={}",
                        conversationId, trace.executionId(), usage.getPromptTokens(), usage.getCompletionTokens(),
                        usage.getTotalTokens());
            }
            return new AgentResponse(conversationId, trace.executionId(), trace.toolCallCount(),
                    content == null ? "" : content);
        } catch (AgentLimitException exception) {
            log.warn("conversationId={} agentExecutionId={} phase=LIMIT_EXCEEDED toolCalls={} latencyMs={}",
                    conversationId, trace.executionId(), trace.toolCallCount(), elapsedMillis(startedAt));
            throw exception;
        } catch (RuntimeException exception) {
            log.warn("conversationId={} agentExecutionId={} phase=FAILED toolCalls={} latencyMs={}",
                    conversationId, trace.executionId(), trace.toolCallCount(), elapsedMillis(startedAt));
            throw new AiRequestException("Agent model invocation failed", exception);
        }
    }

    public Flux<String> stream(String message) {
        // defer 保证真正订阅时才开始模型请求，也让客户端断开时的 cancel 沿 Flux 链路传播。
        return Flux.defer(() -> {
            long startedAt = System.nanoTime();
            log.info("AI streaming request started");
            try {
                return chatClient.prompt()
                        .system(prompts.chatSystemPrompt())
                        .user(message)
                        // Streaming 与普通 Chat 暴露同一个 Tool，结果仍由 Spring AI 交回模型生成最终文本。
                        .tools(tools)
                        .toolContext(Map.of("requestType", "chat-stream"))
                        .stream()
                        .content()
                        .doOnComplete(() -> log.info("AI streaming final response completed in {} ms",
                                elapsedMillis(startedAt)))
                        .doOnError(exception -> log.warn("AI streaming request failed after {} ms",
                                elapsedMillis(startedAt)))
                        .onErrorMap(exception -> exception instanceof AiRequestException
                                ? exception
                                : new AiRequestException("Streaming model invocation failed", exception))
                        .doFinally(signal -> log.info("AI streaming request finished with signal {} after {} ms",
                                signal, elapsedMillis(startedAt)));
            } catch (RuntimeException exception) {
                return Flux.error(new AiRequestException("Streaming model invocation failed", exception));
            }
        });
    }

    public RunningIntent parseRunningIntent(String question) {
        long startedAt = System.nanoTime();
        log.info("Structured output request started");
        try {
            // entity() 解决“返回什么 Java 结构”；这里不提供 Tool，避免把意图识别与外部数据查询混在一起。
            RunningIntent parsed = chatClient.prompt()
                    .system(prompts.runningIntentSystemPrompt())
                    .user(question)
                    .call()
                    .entity(RunningIntent.class);
            RunningIntent intent = normalizeIntent(parsed, question);
            log.info("Structured output request completed in {} ms with intent {}",
                    elapsedMillis(startedAt), intent.intent());
            return intent;
        } catch (StructuredOutputException exception) {
            log.warn("Structured output validation failed after {} ms: {}",
                    elapsedMillis(startedAt), exception.getMessage());
            throw exception;
        } catch (RuntimeException exception) {
            log.warn("Structured output parsing failed after {} ms", elapsedMillis(startedAt));
            throw new StructuredOutputException("Failed to convert model response to RunningIntent", exception);
        }
    }

    static RunningIntent normalizeIntent(RunningIntent parsed, String originalQuestion) {
        // 模型输出是不可信输入：校验日期，并用真实请求覆盖模型可能改写的原问题。
        if (parsed == null) {
            throw new StructuredOutputException("Model returned an empty structured response");
        }
        if (parsed.startDate() != null && parsed.endDate() != null
                && parsed.startDate().isAfter(parsed.endDate())) {
            throw new StructuredOutputException("startDate must not be after endDate");
        }
        return parsed.withOriginalQuestion(originalQuestion);
    }

    private static long elapsedMillis(long startedAt) {
        return Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
    }
}
