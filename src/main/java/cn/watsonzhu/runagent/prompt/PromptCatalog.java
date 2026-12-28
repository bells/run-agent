package cn.watsonzhu.runagent.prompt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ClassPathResource;
import cn.watsonzhu.runagent.evidence.AdviceAnswer;
import cn.watsonzhu.runagent.service.AdviceCandidate.Nutrition;
import cn.watsonzhu.runagent.service.AdviceCandidate.Topic;
import cn.watsonzhu.runagent.service.AdvicePlan.Presentation;
import cn.watsonzhu.runagent.service.SiteChatRoute;
import cn.watsonzhu.runagent.service.SiteChatRoute.Intent;
import org.springframework.stereotype.Component;

@Component
public class PromptCatalog {

    private static final String CURRENT_DATE_TOKEN = "{{CURRENT_DATE}}";

    private final String chatSystemPrompt;
    private final String siteChatSystemPrompt;
    private final String siteChatWeather;
    private final String checklist = read(new ClassPathResource("prompts/site-chat/race-checklist.txt"));
    private final String fueling = read(new ClassPathResource("prompts/site-chat/fueling.txt"));
    private final Map<Intent, String> siteChatIntents = new EnumMap<>(Intent.class);
    private final String siteChatRoutingPrompt;
    private final String athleteResultRoutingPrompt;
    private final String intentSystemPrompt;
    private final String agentSystemPrompt;
    private final String trainingAnalysisWorkflowSystemPrompt;
    private final String supervisorRoutingPrompt;
    private final String supervisorSynthesisPrompt;
    private final String runningAnalystPrompt;
    private final String knowledgeCoachPrompt;
    private final String weatherAdvisorPrompt;
    private final String compactKnowledgeOutput;
    private final String compactFinalOutput;
    private final String boundedRunningToolPlan;
    private final String singleRunReviewSystemPrompt;
    private final String runningBookCitationsPrompt;
    private final String ownerResearchPrompt = read(new ClassPathResource("prompts/site-chat/owner-research.txt"));
    private final Clock clock;

    @Autowired
    public PromptCatalog(
            @Value("classpath:prompts/run-agent-system.txt") Resource chatSystemPrompt,
            @Value("classpath:prompts/running-intent-system.txt") Resource intentSystemPrompt,
            @Value("classpath:prompts/run-agent-agent-system.txt") Resource agentSystemPrompt) {
        this(chatSystemPrompt, intentSystemPrompt, agentSystemPrompt, Clock.systemDefaultZone());
    }

    public PromptCatalog(Resource chatSystemPrompt, Resource intentSystemPrompt) {
        this(chatSystemPrompt, intentSystemPrompt, chatSystemPrompt, Clock.systemDefaultZone());
    }

    PromptCatalog(Resource chatSystemPrompt, Resource intentSystemPrompt, Clock clock) {
        this(chatSystemPrompt, intentSystemPrompt, chatSystemPrompt, clock);
    }

    public PromptCatalog(Resource chatSystemPrompt, Resource intentSystemPrompt, Resource agentSystemPrompt, Clock clock) {
        this.chatSystemPrompt = read(chatSystemPrompt);
        this.siteChatSystemPrompt = read(new ClassPathResource("prompts/site-chat-system.txt"));
        this.siteChatWeather = read(new ClassPathResource("prompts/site-chat/weather.txt"));
        for (var intent : Intent.values()) {
            siteChatIntents.put(intent, read(new ClassPathResource("prompts/site-chat/" + SiteChatRoute.promptKey(intent) + ".txt")));
        }
        this.siteChatRoutingPrompt = read(new ClassPathResource("prompts/site-chat-routing-system.txt"));
        this.athleteResultRoutingPrompt = read(new ClassPathResource("prompts/athlete-result-routing-system.txt"));
        this.intentSystemPrompt = read(intentSystemPrompt);
        this.agentSystemPrompt = read(agentSystemPrompt);
        this.trainingAnalysisWorkflowSystemPrompt = read(new ClassPathResource("prompts/training-analysis-workflow-system.txt"));
        this.supervisorRoutingPrompt = read(new ClassPathResource("prompts/multi-agent-supervisor-routing-system.txt"));
        this.supervisorSynthesisPrompt = read(new ClassPathResource("prompts/multi-agent-synthesis-system.txt"));
        this.runningAnalystPrompt = read(new ClassPathResource("prompts/running-analyst-agent-system.txt"));
        this.knowledgeCoachPrompt = read(new ClassPathResource("prompts/knowledge-coach-agent-system.txt"));
        this.weatherAdvisorPrompt = read(new ClassPathResource("prompts/weather-advisor-agent-system.txt"));
        this.compactKnowledgeOutput = read(new ClassPathResource("prompts/knowledge-coach-optimized-output.txt"));
        this.compactFinalOutput = read(new ClassPathResource("prompts/multi-agent-synthesis-optimized-output.txt"));
        this.boundedRunningToolPlan = read(new ClassPathResource("prompts/running-analyst-optimized-tool-plan.txt"));
        this.singleRunReviewSystemPrompt = read(new ClassPathResource("prompts/single-run-review-system.txt"));
        this.runningBookCitationsPrompt = read(new ClassPathResource("prompts/running-book-citations.txt"));
        this.clock = clock;
    }

    public String chatSystemPrompt() {
        // 每次请求再填入今天的日期，使模型能把“今年”“最近 30 天”转换成具体的 Tool 参数。
        return chatSystemPrompt.replace(CURRENT_DATE_TOKEN, LocalDate.now(clock).toString());
    }

    /**
     * The core rules, the weather rules when the question asks about conditions, and the rules of the intent the host
     * already validated. The other intents' rules are left out: they do not apply and compete with the ones that do.
     */
    public String siteChatSystemPrompt(Intent intent, boolean forecast) {
        // 只拼入当前意图及必要的天气规则，防止无关任务的输出约束干扰本轮生成。
        String prompt = siteChatSystemPrompt + (forecast ? "\n\n" + siteChatWeather : "") + "\n\n" + siteChatIntents.get(intent);
        return prompt.replace(CURRENT_DATE_TOKEN,
                LocalDate.now(clock.withZone(ZoneId.of("Asia/Shanghai"))).toString());
    }

    public String siteAdvicePrompt(AdviceAnswer answer) {
        var plan = answer.scenario();
        if (plan == null) return "";
        // Only host enums and presence flags go into system instructions. User quotes remain user data.
        var text = new StringBuilder("\nValidated task: ").append(plan.presentation())
                .append(", runner=").append(plan.person()).append(", nutrition=").append(plan.nutrition())
                .append(", active topics=").append(plan.activeTopics()).append(", relation=").append(plan.relation())
                .append(", duration known=").append(plan.quantities().durationHours() != null)
                .append("\nGive qualitative actions only. Use short headings, no numbers or measurements.")
                .append(" The host renders all quantities. Current corrections override earlier questions.");
        if (plan.supplement() != null) text.append("\nSupplement: ").append(plan.supplement());
        if (plan.presentation() == Presentation.WEATHER_DELTA) {
            return text.append("\nOnly explain what changes with the forecast. Adapt waiting, effort, familiar fueling")
                    .append(" and dry clothes after a race as relevant. Do not repeat the plan or ask for duration.").toString();
        }
        if (plan.presentation() == Presentation.CLARIFY) {
            text.append("\nThe host displays the clarification. Do not add another question.");
        }
        if (plan.presentation() == Presentation.RACE_CHECKLIST) text.append("\n").append(checklist);
        if (plan.nutrition() != Nutrition.NONE || plan.activeTopics().contains(Topic.FUELING)
                || plan.activeTopics().contains(Topic.SUPPLEMENT)) text.append("\n").append(fueling);
        return text.toString();
    }

    public String ownerResearchPrompt() { return ownerResearchPrompt; }

    public String siteChatRoutingPrompt() { return siteChatRoutingPrompt; }

    public String runningBookCitationsPrompt() { return runningBookCitationsPrompt; }

    public String athleteResultRoutingPrompt(LocalDate today) {
        return athleteResultRoutingPrompt.replace(CURRENT_DATE_TOKEN, today.toString());
    }

    public String runningIntentSystemPrompt() {
        return intentSystemPrompt.replace(CURRENT_DATE_TOKEN, LocalDate.now(clock).toString());
    }

    public String agentSystemPrompt() {
        return agentSystemPrompt.replace(CURRENT_DATE_TOKEN, LocalDate.now(clock).toString());
    }

    public String trainingAnalysisWorkflowSystemPrompt() {
        return trainingAnalysisWorkflowSystemPrompt;
    }

    public String multiAgentSupervisorRoutingPrompt() { return dated(supervisorRoutingPrompt); }
    public String multiAgentSynthesisPrompt() { return dated(supervisorSynthesisPrompt); }
    public String multiAgentSynthesisPrompt(boolean compact) {
        return multiAgentSynthesisPrompt() + (compact ? "\n" + compactFinalOutput : "");
    }
    public String runningAnalystPrompt() { return dated(runningAnalystPrompt); }
    public String runningAnalystPrompt(boolean bounded) {
        return runningAnalystPrompt() + (bounded ? "\n" + boundedRunningToolPlan : "");
    }
    public String knowledgeCoachPrompt() { return dated(knowledgeCoachPrompt); }
    public String knowledgeCoachPrompt(boolean compact) {
        return knowledgeCoachPrompt() + (compact ? "\n" + compactKnowledgeOutput : "");
    }
    public String singleRunReviewSystemPrompt() { return singleRunReviewSystemPrompt; }
    public String weatherAdvisorPrompt() { return dated(weatherAdvisorPrompt); }

    private String dated(String prompt) { return prompt.replace(CURRENT_DATE_TOKEN, LocalDate.now(clock).toString()); }

    private static String read(Resource resource) {
        try {
            return resource.getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to load prompt resource: " + resource.getDescription(), exception);
        }
    }
}
