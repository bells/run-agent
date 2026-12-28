package cn.watsonzhu.runagent.evidence;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import cn.watsonzhu.runagent.evidence.RunningEvidenceService.EvidenceStatus;
import cn.watsonzhu.runagent.evidence.SiteResearch.Page;
import cn.watsonzhu.runagent.evidence.SiteResearch.Report;
import cn.watsonzhu.runagent.prompt.PromptCatalog;
import cn.watsonzhu.runagent.service.AdvicePlan.Supplement;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientAttributes;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Receives only a public topic and excerpts. The coach receives only the verified selection. */
final class OwnerResearchAgent {
    private final ChatClient client;
    private final String prompt;

    OwnerResearchAgent(ChatModel model, ObservationRegistry observations, PromptCatalog prompts) {
        client = ChatClient.builder(model, observations, null, null).build();
        prompt = prompts.ownerResearchPrompt();
    }

    Report review(String topic, List<Page> pages, Supplement supplement) {
        // 审核模型只看到公开主题和编号摘录。来源链接由主机保管，按通过逐字核对的编号恢复。
        String input = topic + "\n" + IntStream.range(0, pages.size())
                .mapToObj(i -> i + " | " + pages.get(i).text()).collect(Collectors.joining("\n\n"));
        var result = Mono.fromCallable(() -> client.prompt().messages(new SystemMessage(prompt), new UserMessage(input))
                        .advisors(a -> a.param(ChatClientAttributes.TOOL_CALLING_ADVISOR_AUTO_REGISTER.getKey(), false))
                        .options(OpenAiChatOptions.builder().maxTokens(1000))
                        .call().responseEntity(Selection.class))
                .subscribeOn(Schedulers.boundedElastic()).block(Duration.ofSeconds(5));
        if (result == null || result.response() == null || result.response().getResult() == null
                || result.response().getResult().getOutput().hasToolCalls() || result.entity() == null
                || result.entity().passages() == null || result.entity().passages().size() > 3) return Report.unavailable();
        var accepted = new LinkedHashMap<Integer, Page>();
        for (var item : result.entity().passages()) {
            if (item == null || item.source() == null || item.source() < 0 || item.source() >= pages.size()
                    || item.quote() == null || item.quote().length() < 25 || item.quote().length() > 400) continue;
            // A page can discuss several products. Filter the exact quote before keeping one passage per page.
            if (supplement != null && !supplement.mentions().matcher(item.quote()).find()) continue;
            var page = pages.get(item.source());
            if (page.text().contains(item.quote())) accepted.putIfAbsent(item.source(), new Page(page.url(), item.quote()));
        }
        return new Report(accepted.isEmpty() ? EvidenceStatus.NO_MATCH : EvidenceStatus.READY, List.copyOf(accepted.values()));
    }

    record Selection(List<Passage> passages) {}
    record Passage(Integer source, String quote) {}
}
