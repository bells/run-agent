package cn.watsonzhu.runagent.evaluation;

import java.util.ArrayList;
import java.util.List;

import com.openai.models.completions.CompletionUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

/** Per turn. Count attempts before dispatch and update the same slot for cumulative stream usage. */
final class DialogueModelMeter implements ChatModel {
    private final ChatModel delegate;
    private final List<Long> tokens = new ArrayList<>();

    DialogueModelMeter(ChatModel delegate) { this.delegate = delegate; }

    @Override public ChatOptions getOptions() { return delegate.getOptions(); }

    @Override public ChatResponse call(Prompt prompt) {
        int call = start();
        var result = delegate.call(prompt);
        track(call, result);
        return result;
    }

    @Override public Flux<ChatResponse> stream(Prompt prompt) {
        return Flux.defer(() -> {
            int call = start();
            return delegate.stream(prompt).doOnNext(response -> track(call, response));
        });
    }

    private synchronized int start() {
        tokens.add(null);
        return tokens.size() - 1;
    }

    private synchronized void track(int call, ChatResponse response) {
        if (response == null || response.getMetadata() == null) return;
        var usage = response.getMetadata().getUsage();
        if (usage == null) return;
        Integer input = usage.getPromptTokens(), output = usage.getCompletionTokens(), total = usage.getTotalTokens();
        if (input == null || input <= 0 || output == null || output < 0 || total == null || (long) input + output != total) return;
        if (output == 0) {
            if (!(usage.getNativeUsage() instanceof CompletionUsage nativeUsage)) return;
            try {
                if (nativeUsage.completionTokens() != 0 || nativeUsage.promptTokens() != input || nativeUsage.totalTokens() != total) return;
            } catch (RuntimeException missing) {
                return;
            }
        }
        tokens.set(call, total.longValue());
    }

    record Usage(int calls, long unknownCalls, long knownTokens) {}

    synchronized Usage snapshot() {
        var known = tokens.stream().filter(java.util.Objects::nonNull).mapToLong(Long::longValue).summaryStatistics();
        return new Usage(tokens.size(), tokens.size() - known.getCount(), known.getSum());
    }
}
