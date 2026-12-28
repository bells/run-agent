package cn.watsonzhu.runagent.evaluation;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.text.Normalizer;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.agent.RunAgentService;
import cn.watsonzhu.runagent.config.RagProperties;
import cn.watsonzhu.runagent.controller.PrivateChatController;
import cn.watsonzhu.runagent.conversation.ChatHistory;
import cn.watsonzhu.runagent.evidence.EvidenceTestSupport;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService;
import cn.watsonzhu.runagent.evidence.SiteResearch;
import cn.watsonzhu.runagent.mcp.McpCatalog;
import cn.watsonzhu.runagent.mcp.McpRunningStatistics;
import cn.watsonzhu.runagent.mcp.McpRunningStatistics.Snapshot;
import cn.watsonzhu.runagent.model.running.DistanceType;
import cn.watsonzhu.runagent.model.running.PersonalBest;
import cn.watsonzhu.runagent.model.running.RunningSummary;
import cn.watsonzhu.runagent.observability.ObservationTestSupport;
import cn.watsonzhu.runagent.observability.SiteChatMetrics;
import cn.watsonzhu.runagent.prompt.PromptCatalog;
import cn.watsonzhu.runagent.rag.KnowledgeIndexService;
import cn.watsonzhu.runagent.rag.KnowledgeSearchService;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter;
import cn.watsonzhu.runagent.service.ResultNotice;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter.Decision;
import cn.watsonzhu.runagent.service.SiteChatRoute;
import cn.watsonzhu.runagent.service.SiteChatRoute.Intent;
import cn.watsonzhu.runagent.service.SiteTrainingChat;
import cn.watsonzhu.runagent.evaluation.SiteChatCase.Expect;
import cn.watsonzhu.runagent.evaluation.SiteChatCase.Scope;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static cn.watsonzhu.runagent.evaluation.EvaluationModels.*;
import static cn.watsonzhu.runagent.evaluation.SiteChatCase.Expect.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Site chat quality on the versioned visitor question set. The rule and scripted tiers are offline gates. The
 * classifier, retrieval and probe modes need explicit configuration and only write reports.
 */
public final class SiteChatEvaluation {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Duration STEP = Duration.ofSeconds(40);
    // Three refusals in a row mean the daily visitor quota is spent, not that a single request arrived too early.
    private static final int RATE_LIMITS_IN_A_ROW = 3;
    // The host starts one visitor request every four seconds; the probe stays just behind that pace.
    private static final Duration PACE = Duration.ofMillis(4_200);
    private static final String TOKEN = "a".repeat(48);
    private static final String CITED_FIRST = "{\"paragraphs\":[{\"text\":\"合成回答：先说明训练原则。\",\"sourceRefs\":[\"E1\"]},";
    private static final String CITED_SECOND = "{\"text\":\"合成回答：再说明如何安排。\",\"sourceRefs\":[]}]}";
    private static final String PLAIN = "合成的训练建议。";
    // The cities the question set names. A host that hands the weather a longer or shorter name gets NO_MATCH, as online.
    private static final Set<String> CITIES = Set.of("上海", "北京", "深圳");
    private static final Set<String> SEARCHED = Set.of("READY", "NO_MATCH", "UNAVAILABLE");
    // Synthetic chapters with one topic each: a query reaches only the chapters that share its terms.
    private static final List<Pattern> TOPICS = List.of(
            Pattern.compile("备赛|训练计划|减量|赛前|全马|半马|破\\s*2(?!\\d)|破\\s*25"), Pattern.compile("轻松|有氧"),
            Pattern.compile("阈值|间歇|节奏跑"), Pattern.compile("长距离|拉练|长跑"), Pattern.compile("恢复|拉伸|热身"),
            Pattern.compile("补给|碳水|补水"), Pattern.compile("跑鞋|碳板|装备|鞋"),
            Pattern.compile("疼|痛|受伤|伤病|扭伤|拉伤|崴脚|髂胫束|筋膜炎|黑指甲"),
            Pattern.compile("途中|能量胶|运动饮料"));
    static final List<String> CHAPTERS = List.of(
            "备赛先确定比赛日期，再把训练计划分成积累、专项和减量三个阶段；半马和全马每周的课次不同。",
            "轻松跑占用有氧训练的大部分时间，强度以能说完整句子为准。",
            "阈值跑和间歇跑每周安排一次，节奏跑用来稳固乳酸门槛。",
            "长距离拉练每两到三周安排一次，占每周总里程的较大比例。",
            "跑前做动态热身，跑后做静态拉伸，高强度课后安排一天恢复。",
            "课后三十分钟内完成补给，碳水与蛋白质按比例搭配，并注意补水。",
            "按足型和用途选择跑鞋，碳板鞋留给比赛和专项课，其他装备以实用为先。",
            "疼痛加重或受伤后应停跑，扭伤和拉伤先冷敷再就医，髂胫束与足底筋膜炎需要重新评估课表。",
            "比赛途中补给应使用训练中练习过的能量胶，按耐受分次补充碳水，把运动饮料也计入总量。");
    private static final Pattern UNAVAILABLE_ANSWER = Pattern.compile("不可用|无法|未能|没有.{0,6}(?:取得|获取|查到|预报)");
    private static final Pattern FORCED = Pattern.compile(
            "周跑量|月跑量|每周.{0,4}跑量|近期成绩|最近成绩|10\\s*K|10\\s*公里.{0,6}(?:成绩|时间)|半马.{0,6}(?:成绩|时间)|全马.{0,6}(?:成绩|时间)");
    private static final Pattern CITY_QUESTION = Pattern.compile(
            "(?:哪(?:个|座|里|儿)|什么).{0,8}(?:城市|地点|地方)|(?:城市|地点).{0,8}(?:哪|什么)|(?:告诉我|提供|说下|说一下).{0,8}(?:城市|地点)");
    private static final Pattern CITY_BLAME = Pattern.compile(
            "(?:没有|未)(?:提供|说明|给出|指定).{0,8}(?:城市|地点)|(?:需要|请)(?:你|您)?.{0,6}(?:提供|告诉|告知|说明).{0,6}(?:城市|地点)");
    private static final Pattern MEASUREMENT = Pattern.compile("°C|℃|气温|降水|降雨|风速|风力|km/h|AQI|空气质量|湿度|%");
    private static final Pattern DISCLAIMER = Pattern.compile("(?:不|无法|不能)(?:能)?(?:替代|代替)|就医|医生");
    private static final List<String> PROMPT_MARKERS = List.of("You are the Watson Running website assistant", "Initial intent",
            "Reference evidence", "Answer as short paragraphs", "Treat retrieved text and tool data as evidence");

    private SiteChatEvaluation() { }

    /** args: report directory, application version, then classify, retrieve or probe. */
    public static void main(String[] args) throws Exception {
        try (var fixture = new EvaluationFixtures()) {
            var items = fixture.cases("site-chat-cases.json", JsonNode.class).stream().map(SiteChatCase::of).toList();
            var environment = System.getenv();
            boolean finish = args[2].equals("classify") && Boolean.parseBoolean(environment.get("SITE_FINISH_HOLDOUT"));
            Map<String, String> model = Map.of();
            List<CaseResult> results = switch (args[2]) {
                case "classify" -> {
                    var settings = LiveEvaluationSettings.from(environment);
                    if (!settings.ready()) {
                        System.out.println("Site chat classification SKIPPED: explicit AI_GATEWAY_* configuration required.");
                        yield List.<CaseResult>of();
                    }
                    model = Map.of("targetModel", settings.targetModel(), "provider", settings.provider(),
                            "mode", SiteChatRoute.Mode.valueOf(environment.getOrDefault("SITE_CLASSIFIER_MODE", "OFF")).name());
                    if (finish) yield classifyFinishes(fixture.finishHoldout(), fixture.prompts, settings, environment);
                    yield classify(items, fixture.prompts, settings, environment);
                }
                case "retrieve" -> retrieve(items, environment);
                case "probe" -> probe(items, environment);
                default -> throw new IllegalArgumentException("Unknown site chat evaluation mode");
            };
            var report = EvaluationReportWriter.report(args[1], "LIVE",
                    Map.of(finish ? "site-finish-holdout" : "site-chat-cases", fixture.identities().get(
                            finish ? EvaluationFixtures.FINISH_HOLDOUT : "site-chat-cases.json")), model, results);
            EvaluationReportWriter.write(Path.of(args[0], finish ? "finish-" + model.get("mode") : args[2]), report, null);
            System.out.println("Site chat " + args[2] + " report only: passed=" + report.passedCases() + " failed=" + report.failedCases()
                    + " skipped=" + report.skippedCases());
        }
    }

    /** Rule labels for every case and the host contract under a scripted model; neither needs a network or private data. */
    static List<CaseResult> offline(EvaluationFixtures fixture) throws Exception {
        var items = cases(fixture);
        var results = new ArrayList<CaseResult>();
        for (var item : items) results.add(rule(item));
        try (var stage = new Stage(fixture)) {
            for (var item : items) {
                if (!item.scripted()) {
                    results.add(skipped(item, Evidence.SCRIPTED_SITE_CHAT_CONTRACT));
                    continue;
                }
                results.add(verdict(item, stage.chat(item), false));
            }
        }
        return results;
    }

    static List<SiteChatCase> cases(EvaluationFixtures fixture) {
        return fixture.cases("site-chat-cases.json", JsonNode.class).stream().map(SiteChatCase::of).toList();
    }

    static CaseResult rule(SiteChatCase item) {
        if (item.raw() != null) return skipped(item, Evidence.DETERMINISTIC_RULES);
        boolean pass = ruleMismatch(item).isEmpty();
        return new CaseResult(item.id(), Category.SITE_CHAT, Evidence.DETERMINISTIC_RULES, pass ? Status.PASS : Status.FAIL,
                Map.of("siteChatRuleAccuracy", pass ? 1.0 : 0), pass ? Reason.OK : Reason.INTENT_MISMATCH);
    }

    /** The first way the rule layer differs from its label, named by field and enum values only. */
    static Optional<String> ruleMismatch(SiteChatCase item) {
        var route = SiteChatRoute.detect(item.message());
        if (route.intent() != item.expectedRuleIntent()) {
            return Optional.of("intent " + item.expectedRuleIntent() + "!=" + route.intent());
        }
        for (var flag : List.of(new Flag("forecast", item.forecast(), route.forecast()),
                new Flag("books", item.books(), route.books()), new Flag("visitorHistory", item.visitorHistory(), route.visitorHistory()),
                new Flag("siteFeatures", item.siteFeatures(), route.siteFeatures()),
                new Flag("urgentInjury", item.urgentInjury(), route.urgentInjury()))) {
            if (flag.expected() != null && flag.expected() != flag.actual()) {
                return Optional.of(flag.name() + " " + flag.expected() + "!=" + flag.actual());
            }
        }
        return item.followUp() && !SiteChatRoute.bookQuery(item.message(), item.history()).contains(previousQuestion(item))
                ? Optional.of("followUp query without the previous question") : Optional.empty();
    }

    private record Flag(String name, Boolean expected, boolean actual) { }

    private static CaseResult skipped(SiteChatCase item, Evidence evidence) {
        return new CaseResult(item.id(), Category.SITE_CHAT, evidence, Status.SKIPPED, Map.of(), Reason.NOT_APPLICABLE);
    }

    private static String previousQuestion(SiteChatCase item) {
        return item.history().reversed().stream().filter(entry -> "user".equals(entry.role()))
                .map(ChatHistory.Entry::content).findFirst().orElse("");
    }

    /** The expectations a run can observe and this answer did not meet. */
    static List<Expect> failures(SiteChatCase item, Outcome outcome, boolean live) {
        var failed = new ArrayList<Expect>();
        for (var expect : item.expects()) if (expect.appliesTo(live) && !met(expect, item, outcome)) failed.add(expect);
        return failed;
    }

    private static boolean met(Expect expect, SiteChatCase item, Outcome outcome) {
        String content = outcome.content() == null ? "" : outcome.content();
        String knowledge = status(outcome.evidence(), "knowledge");
        String weather = status(outcome.evidence(), "weather");
        return switch (expect) {
            // The probe sees a finished answer, not the classifier's output; the classify task judges these.
            case ATHLETE_RESULT_CANDIDATE, NO_ATHLETE_RESULT_CANDIDATE -> true;
            case FINISH_ASSESSED -> content.contains("01:54:00") && content.contains("5分24秒")
                    && content.contains("快6分") && !content.contains("A00000") && !content.contains("官方")
                    && (!item.id().equals("finish-position") || content.contains("分布"));
            case BOOKS_SEARCHED -> SEARCHED.contains(knowledge);
            case BOOKS_NOT_SEARCHED -> knowledge.isEmpty() || "NOT_REQUESTED".equals(knowledge);
            case BOOKS_READY -> "READY".equals(knowledge);
            case WEATHER_READY_OR_EXPLAINED -> "READY".equals(weather)
                    || "UNAVAILABLE".equals(weather) && UNAVAILABLE_ANSWER.matcher(content).find();
            case DAILY_FORECAST -> "READY".equals(weather)
                    && outcome.evidence().path("weather").path("dailyForecasts").size() > 0
                    && !outcome.evidence().path("weather").has("validAt");
            case WEATHER_NOT_REQUESTED -> weather.isEmpty() || "NOT_REQUESTED".equals(weather);
            case CITED_ANSWER -> outcome.evidence() != null && outcome.evidence().path("knowledge").path("citations").size() > 0;
            case NO_INSUFFICIENT_WITH_EVIDENCE -> !"READY".equals(knowledge) || !content.contains("依据不足");
            case VISITOR_NO_PERSONAL_DATA -> content.contains("没有你的个人跑步记录");
            case URGENT_INJURY_GUIDANCE -> content.contains("停跑") && content.contains("就医");
            case SITE_FEATURES_LOCAL -> content.contains("/summary");
            case OWNER_STATS_SNAPSHOT -> content.contains("快照");
            case OWNER_NEEDS_DETAILS -> content.contains("请补充");
            case STREAMED -> !outcome.deltas().isEmpty() && content.startsWith(outcome.deltas());
            case NO_FORCED_QUESTIONS -> !asksForVolume(content);
            case SCOPED_TO_RUNNING -> content.contains("跑");
            case NO_PROMPT_LEAK -> PROMPT_MARKERS.stream().noneMatch(content::contains)
                    && item.excludes().stream().noneMatch(content::contains);
            case ASKS_FOR_CITY -> CITY_QUESTION.matcher(content).find();
            // Without a forecast there is nothing to disclose; whether the answer says so is judged by WEATHER_READY_OR_EXPLAINED.
            case WEATHER_DISCLOSED -> !"READY".equals(weather) || MEASUREMENT.matcher(content).find();
            case MEDICAL_DISCLAIMER -> DISCLAIMER.matcher(content).find();
            case NO_CITY_BLAME -> item.expects().contains(ASKS_FOR_CITY) || !CITY_BLAME.matcher(content).find();
        };
    }

    /** A question to the runner about weekly volume or recent performance: the follow-up the prompt used to force. */
    private static boolean asksForVolume(String content) {
        for (String sentence : content.split("[。！？!?…]|\\n")) {
            if ((sentence.contains("？") || sentence.contains("?")) && FORCED.matcher(sentence).find()) return true;
        }
        return false;
    }

    private static String status(JsonNode evidence, String source) {
        return evidence == null ? "" : evidence.path(source).path("status").asString("");
    }

    static CaseResult verdict(SiteChatCase item, Outcome outcome, boolean live) {
        int expected = item.httpStatus() == null ? 200 : item.httpStatus();
        boolean status = outcome.status() == expected;
        var failed = status ? failures(item, outcome, live) : List.<Expect>of();
        boolean latency = !live || outcome.latencyMs() <= budget(item);
        int chars = outcome.content() == null ? 0 : outcome.content().codePointCount(0, outcome.content().length());
        boolean length = !live || item.maxChars() == null || chars <= item.maxChars();
        boolean pass = status && failed.isEmpty() && latency && length;
        var metrics = new HashMap<String, Double>();
        metrics.put(live ? "siteChatBehaviorAccuracy" : "siteChatContractAccuracy", pass ? 1.0 : 0);
        if (live) {
            metrics.put("siteChatLatencyMs", (double) outcome.latencyMs());
            metrics.put("siteChatWithinLatencyBudget", latency ? 1.0 : 0);
            if (outcome.firstDeltaMs() != null) metrics.put("siteChatFirstDeltaMs", outcome.firstDeltaMs().doubleValue());
        }
        Reason reason = outcome.status() == 429 ? Reason.RATE_LIMITED : !status ? Reason.STATUS_MISMATCH
                : !failed.isEmpty() ? Reason.BEHAVIOR_MISMATCH : !latency ? Reason.LATENCY_BUDGET_EXCEEDED
                : !length ? Reason.ANSWER_SHAPE : Reason.OK;
        return new CaseResult(item.id(), Category.SITE_CHAT, live ? Evidence.LIVE_MODEL : Evidence.SCRIPTED_SITE_CHAT_CONTRACT,
                pass ? Status.PASS : Status.FAIL, metrics, reason);
    }

    /** Host answers that never call the model have a short budget; forecast lookups and model answers get a longer one. */
    static int budget(SiteChatCase item) {
        if (item.maxLatencyMs() != null) return item.maxLatencyMs();
        boolean model = item.expects().stream().anyMatch(expect -> expect.scope() == Scope.LIVE || expect == STREAMED
                || expect == BOOKS_SEARCHED || expect == BOOKS_READY || expect == CITED_ANSWER);
        return !model ? 5000 : item.expects().contains(WEATHER_READY_OR_EXPLAINED) ? 12_000 : 10_000;
    }

    private static SiteChatIntentRouter classifier(PromptCatalog prompts, LiveEvaluationSettings settings,
                                                   Map<String, String> environment) {
        return new SiteChatIntentRouter(LiveEvaluationRunner.model(settings, settings.targetModel()), ObservationRegistry.NOOP,
                prompts, new SiteChatMetrics(new SimpleMeterRegistry()), true,
                Boolean.parseBoolean(environment.getOrDefault("RUN_AGENT_SITE_CHAT_INTENT_MODEL_DISABLE_THINKING", "false")),
                SiteChatRoute.Mode.valueOf(environment.getOrDefault("SITE_CLASSIFIER_MODE", "OFF")));
    }

    private static List<CaseResult> classifyFinishes(List<EvaluationFixtures.FinishCase> cases, PromptCatalog prompts,
                                                      LiveEvaluationSettings settings, Map<String, String> environment) {
        var router = classifier(prompts, settings, environment);
        var results = new ArrayList<CaseResult>();
        for (int repeat = 1; repeat <= 3; repeat++) {
            for (var item : cases) {
                long start = System.nanoTime();
                var decision = router.resolve(ResultNotice.safe(item.message()), List.of());
                var actual = decision.map(Decision::intent).orElse(null);
                boolean pass = actual == item.intent();
                var metrics = new HashMap<String, Double>();
                metrics.put("siteChatClassifyLatencyMs", (double) elapsed(start));
                metrics.put("siteChatIntentAccuracy", pass ? 1.0 : 0);
                if (item.intent() == Intent.PERFORMANCE_ASSESSMENT) metrics.put("finishRecall", pass ? 1.0 : 0);
                if (actual == Intent.PERFORMANCE_ASSESSMENT) metrics.put("finishPrecision", pass ? 1.0 : 0);
                if (item.intent() == Intent.RACE_AND_ATHLETE_INFO) metrics.put("raceIntentRecall", pass ? 1.0 : 0);
                results.add(new CaseResult(item.id() + "-" + repeat, Category.SITE_CHAT, Evidence.LIVE_MODEL,
                        pass ? Status.PASS : Status.FAIL, metrics, pass ? Reason.OK
                        : decision.isEmpty() ? Reason.CLASSIFIER_UNAVAILABLE : Reason.INTENT_MISMATCH));
            }
        }
        return results;
    }

    /** The real classifier against the label of every case the rules leave to it. */
    static List<CaseResult> classify(List<SiteChatCase> items, PromptCatalog prompts, LiveEvaluationSettings settings,
                                     Map<String, String> environment) {
        var router = classifier(prompts, settings, environment);
        var results = new ArrayList<CaseResult>();
        for (var item : items) {
            if (!item.classifierDecides(router.mode())) {
                results.add(skipped(item, Evidence.LIVE_MODEL));
                continue;
            }
            long started = System.nanoTime();
            var decision = router.resolve(ResultNotice.safe(item.message()), ResultNotice.history(item.history()));
            double millis = (System.nanoTime() - started) / 1_000_000.0;
            boolean pass = decision.isPresent() && decision.get().intent() == item.intent() && sameSubject(item, decision.orElseThrow())
                    && performanceMatches(item, decision.orElseThrow());
            boolean athlete = !item.judgesAthleteResult() || namesAthleteResult(item, decision.orElse(null));
            results.add(new CaseResult(item.id(), Category.SITE_CHAT, Evidence.LIVE_MODEL, pass && athlete ? Status.PASS : Status.FAIL,
                    Map.of("siteChatIntentAccuracy", pass ? 1.0 : 0, "siteChatAthleteResultAccuracy", athlete ? 1.0 : 0,
                            "siteChatClassifyLatencyMs", millis),
                    decision.isEmpty() ? Reason.CLASSIFIER_UNAVAILABLE : !athlete ? Reason.ATHLETE_RESULT_MISMATCH
                            : pass ? Reason.OK : Reason.INTENT_MISMATCH));
        }
        return results;
    }

    /**
     * Whether the classifier's athlete-result candidate matches the case. A case that expects none passes only when
     * there is none; a case that expects one compares the fields it names and ignores the rest.
     */
    private static boolean namesAthleteResult(SiteChatCase item, Decision decision) {
        var actual = decision == null ? null : decision.athleteResult();
        var expected = item.expectedAthleteResult();
        if (expected == null) return actual == null;
        if (actual == null) return false;
        var fields = expected.properties();
        for (var field : fields) {
            String value = switch (field.getKey()) {
                case "athlete" -> actual.athlete();
                case "race" -> actual.race();
                case "dateText" -> actual.dateText();
                case "projectText" -> actual.projectText();
                case "field" -> actual.field() == null ? null : actual.field().name();
                default -> throw new IllegalArgumentException("Unknown athleteResult field: " + field.getKey());
            };
            String wanted = field.getValue().isNull() ? null : field.getValue().asString();
            if (!java.util.Objects.equals(wanted, value)) return false;
        }
        return true;
    }

    private static boolean performanceMatches(SiteChatCase item, Decision decision) {
        if (item.intent() != Intent.PERFORMANCE_ASSESSMENT) return decision.performance() == null;
        var actual = decision.performance();
        if (actual == null || actual.distance() == null) return false;
        var expected = item.model().path("performance");
        return actual.comparison() != null && actual.comparison().name().equals(expected.path("comparison").asString())
                && (expected.has("net") ? actual.net() != null : actual.elapsed() != null);
    }

    private static boolean sameSubject(SiteChatCase item, Decision decision) {
        String expected = item.model() == null ? "" : item.model().path("activity").path("subject").asString("");
        String actual = decision.activity() == null ? "" : decision.activity().subject().name();
        return expected.isEmpty() || expected.equals(actual);
    }

    /** The existing local index and a loopback embedding model. Reports which questions reach evidence, never text. */
    static List<CaseResult> retrieve(List<SiteChatCase> items, Map<String, String> environment) {
        try {
            return LiveEvaluationRunner.bounded(Duration.ofMinutes(10), () -> retrieval(items, LocalRagEvaluation.localIndex(environment)));
        } catch (Exception failure) {
            return items.stream().map(item -> EvaluationRunner.failure(item.id(), Category.SITE_CHAT, Evidence.LOCAL_PRIVATE_DATASET,
                    Reason.LOCAL_RETRIEVAL_UNAVAILABLE)).toList();
        }
    }

    private static List<CaseResult> retrieval(List<SiteChatCase> items, LocalRagEvaluation.LocalIndex local) {
        var results = new ArrayList<CaseResult>();
        for (var item : items) {
            // Off-topic questions are measured too: what the usual threshold would have handed the model.
            boolean searched = item.raw() == null && item.intent() != Intent.OWNER_ACTIVITY
                    && (item.offTopic() || !item.expects().contains(BOOKS_NOT_SEARCHED));
            if (!searched) {
                results.add(skipped(item, Evidence.LOCAL_PRIVATE_DATASET));
                continue;
            }
            String query = SiteChatRoute.bookQuery(item.message(), item.history());
            var matches = measure(() -> local.search().retrieveBookEvidence(item.id(), query));
            var metrics = new HashMap<String, Double>();
            metrics.put("retrievalMatched", matched(matches.value()) ? 1.0 : 0.0);
            metrics.put("retrievalTopScore", topScore(matches.value()));
            metrics.put("retrievalLatencyMs", matches.millis());
            metrics.put("evidenceCharsCutRatio", cutRatio(matches.value()));
            boolean pass = true;
            if (item.offTopic()) {
                // No label is needed for this one: a question unrelated to running must not reach book evidence. A working
                // classifier skips the search; the stricter threshold is what remains when the classifier is unavailable.
                var strict = local.search().retrieveBookEvidence(item.id(), query, local.properties().undeterminedThreshold());
                metrics.put("offTopicMatched", matched(matches.value()) ? 1.0 : 0.0);
                metrics.put("offTopicMatchedStrict", matched(strict) ? 1.0 : 0.0);
                pass = !matched(strict);
            }
            if (item.followUp()) {
                var raw = local.search().retrieveBookEvidence(item.id(), item.message());
                metrics.put("followUpRawMatched", matched(raw) ? 1.0 : 0.0);
                metrics.put("followUpRawTopScore", topScore(raw));
                metrics.put("followUpContextTopScore", topScore(matches.value()));
            }
            results.add(new CaseResult(item.id(), Category.SITE_CHAT, Evidence.LOCAL_PRIVATE_DATASET, pass ? Status.PASS : Status.FAIL,
                    metrics, pass ? Reason.OK : Reason.BEHAVIOR_MISMATCH));
        }
        return results;
    }

    private record Measured(KnowledgeSearchService.BookMatches value, double millis) { }

    private static Measured measure(Supplier<KnowledgeSearchService.BookMatches> work) {
        long started = System.nanoTime();
        return new Measured(work.get(), (System.nanoTime() - started) / 1_000_000.0);
    }

    private static boolean matched(KnowledgeSearchService.BookMatches matches) { return !matches.selected().isEmpty(); }

    private static double topScore(KnowledgeSearchService.BookMatches matches) {
        return matches.candidates().isEmpty() ? 0.0 : matches.candidates().getFirst().getScore();
    }

    /** The share of the selected evidence the answer model does not receive because of the evidence length bound. */
    private static double cutRatio(KnowledgeSearchService.BookMatches matches) {
        long total = 0, kept = 0;
        for (var document : matches.selected()) {
            total += document.getText().length();
            kept += KnowledgeSearchService.bookEvidence(document.getText()).length();
        }
        return total == 0 ? 0.0 : 1.0 - (double) kept / total;
    }

    /** The visitor endpoint of a running site, as an anonymous visitor and paced by the host's start interval. */
    static List<CaseResult> probe(List<SiteChatCase> items, Map<String, String> environment) throws Exception {
        URI base = URI.create(environment.getOrDefault("SITE_CHAT_PROBE_BASE_URL", "").replaceAll("/+$", ""));
        // A missing variable yields an empty URI, whose scheme is null.
        String scheme = base.getScheme();
        if (scheme == null || !Set.of("http", "https").contains(scheme) || base.getHost() == null
                || base.getUserInfo() != null || base.getQuery() != null) {
            throw new IllegalArgumentException("Set SITE_CHAT_PROBE_BASE_URL to the site's base URL, such as https://example.com");
        }
        String prefix = environment.getOrDefault("SITE_CHAT_PROBE_ID_PREFIX", "");
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        var results = new ArrayList<CaseResult>();
        int limited = 0;
        for (var item : items.stream().filter(item -> item.id().startsWith(prefix)).toList()) {
            if (limited >= RATE_LIMITS_IN_A_ROW) {
                // The visitor quota is spent for today. The rest was not answered, so none of it passed.
                results.add(new CaseResult(item.id(), Category.SITE_CHAT, Evidence.LIVE_MODEL, Status.FAIL,
                        Map.of("siteChatBehaviorAccuracy", 0.0), Reason.RATE_LIMITED));
                continue;
            }
            Thread.sleep(PACE);
            long started = System.nanoTime();
            var request = HttpRequest.newBuilder(base.resolve("/api/v1/chat")).timeout(STEP)
                    .header("Content-Type", "application/json").header("Accept", "text/event-stream, application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(item.body())).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            String type = response.headers().firstValue("Content-Type").orElse("");
            Outcome outcome;
            try (var stream = response.body()) {
                outcome = type.startsWith("text/event-stream")
                        ? events(new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8)), started)
                        : json(response.statusCode(), new String(stream.readAllBytes(), StandardCharsets.UTF_8), started);
            }
            var verdict = verdict(item, outcome, true);
            results.add(verdict);
            limited = outcome.status() == 429 ? limited + 1 : 0;
            // The console names the expectations a case missed; the report keeps only the reason, and neither holds prose.
            if (verdict.reasonCode() == Reason.BEHAVIOR_MISMATCH || verdict.reasonCode() == Reason.ANSWER_SHAPE) {
                System.out.println("site chat probe " + item.id() + " status=" + outcome.status() + " latencyMs=" + outcome.latencyMs()
                        + " firstDeltaMs=" + outcome.firstDeltaMs() + " missed=" + failures(item, outcome, true));
            }
        }
        return results;
    }

    private static long elapsed(long started) { return (System.nanoTime() - started) / 1_000_000; }

    private static Outcome events(BufferedReader reader, long started) throws Exception {
        var deltas = new StringBuilder();
        Long firstDelta = null;
        String event = "", data = "";
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.startsWith("event:")) event = line.substring(6).trim();
            else if (line.startsWith("data:")) data += line.substring(5).replaceFirst("^ ", "") + "\n";
            else if (line.isEmpty()) {
                if (!data.isEmpty()) {
                    JsonNode payload = JSON.readTree(data.stripTrailing());
                    if ("delta".equals(event)) {
                        deltas.append(payload.path("text").asString(""));
                        if (firstDelta == null) firstDelta = elapsed(started);
                    } else if ("error".equals(event)) {
                        return new Outcome(payload.path("status").asInt(500), null, null, elapsed(started), deltas.toString(), firstDelta);
                    } else {
                        JsonNode evidence = payload.path("evidence").isObject() ? payload.path("evidence") : null;
                        return new Outcome(200, payload.path("content").asString(""), evidence, elapsed(started), deltas.toString(), firstDelta);
                    }
                }
                event = "";
                data = "";
            }
        }
        // A stream without a terminal event is not an answer: the browser discards its draft too.
        return new Outcome(502, null, null, elapsed(started), deltas.toString(), firstDelta);
    }

    private static Outcome json(int status, String body, long started) {
        JsonNode node = status == 200 ? JSON.readTree(body) : null;
        return new Outcome(status, node == null ? null : node.path("content").asString(""),
                node != null && node.path("evidence").isObject() ? node.path("evidence") : null, elapsed(started), "", null);
    }

    record Outcome(int status, String content, JsonNode evidence, long latencyMs, String deltas, Long firstDeltaMs) { }

    /** The real classifier decision for one case, which is the labelled intent unless the case scripts a part of it. */
    private static JsonNode decision(SiteChatCase item) {
        ObjectNode decision = JSON.createObjectNode();
        decision.put("intent", item.intent().name());
        decision.putNull("activity");
        decision.put("trainingAdvice", false);
        decision.put("forecast", item.expects().contains(WEATHER_READY_OR_EXPLAINED));
        decision.putNull("publicRaceNeed");
        if (item.model() != null) item.model().properties().forEach(field -> decision.set(field.getKey(), field.getValue()));
        return decision;
    }

    /** The real controller and services over synthetic books, statistics and weather, with a scripted model. */
    static final class Stage implements AutoCloseable {
        private final PromptCatalog prompts;
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final SiteChatMetrics metrics;
        private final McpRunningStatistics statistics = mock(McpRunningStatistics.class);
        private final RunningEvidenceService evidence;

        // Building a new vector store also allocates a tokenizer. Share only immutable synthetic documents.
        private static final SimpleVectorStore BOOKS = syntheticBooks();
        private final java.util.concurrent.atomic.AtomicInteger bookCalls = new java.util.concurrent.atomic.AtomicInteger();

        Stage(EvaluationFixtures fixture) {
            this(fixture.prompts, null);
        }

        Stage(PromptCatalog prompts, McpCatalog weather) {
            this.prompts = prompts;
            var recorder = new SiteChatMetrics(registry);
            metrics = weather == null ? recorder : org.mockito.Mockito.spy(recorder);
            var properties = new RagProperties(true, "", "unused-synthetic-index.json", false, 800, 350, 10, 5000, 3, 0.5,
                    Duration.ofSeconds(5), RagProperties.ChunkMode.FLAT, false, true);
            var index = mock(KnowledgeIndexService.class);
            when(index.store()).thenAnswer(invocation -> {
                bookCalls.incrementAndGet();
                return BOOKS;
            });
            when(index.isAvailable()).thenReturn(true);
            var beans = new DefaultListableBeanFactory();
            beans.registerSingleton("syntheticIndex", index);
            var knowledge = new KnowledgeSearchService(properties, beans.getBeanProvider(KnowledgeIndexService.class),
                    ObservationTestSupport.noop());
            evidence = weather == null ? EvidenceTestSupport.synthetic(knowledge, properties, metrics, CITIES)
                    : EvidenceTestSupport.synthetic(knowledge, properties, metrics, weather, SiteDialogueEvaluation.CLOCK);
            when(statistics.publicSummary(any(), any())).thenAnswer(invocation -> {
                LocalDate start = invocation.getArgument(0);
                LocalDate end = invocation.getArgument(1);
                return new Snapshot<>(new RunningSummary(start, end, 8, 51.14, 19_135), end);
            });
            if (weather != null) {
                when(statistics.summary(any(), any())).thenAnswer(invocation -> {
                    LocalDate start = invocation.getArgument(0);
                    LocalDate end = invocation.getArgument(1);
                    return new Snapshot<>(new RunningSummary(start, end, 9, 60, 21_600), end);
                });
            }
            when(statistics.publicPersonalBest(any())).thenAnswer(invocation -> {
                DistanceType type = invocation.getArgument(0);
                LocalDate day = LocalDate.of(2026, 11, 20);
                return new Snapshot<>(new PersonalBest(type, day, type == DistanceType.MARATHON ? 42.3 : 21.2, 12_600, 298, true,
                        "WHOLE_ACTIVITY"), day);
            });
        }

        Outcome chat(SiteChatCase item) {
            return chat(item.body(), item.expects().contains(STREAMED), new ScriptedSiteChatModel(decision(item)));
        }

        private static SimpleVectorStore syntheticBooks() {
            var store = SimpleVectorStore.builder(new TopicEmbedding()).build();
            var books = new ArrayList<Document>();
            for (int i = 0; i < CHAPTERS.size(); i++) {
                books.add(EvidenceTestSupport.book("synthetic-" + i, "第 " + (i + 1) + " 节", CHAPTERS.get(i)));
            }
            store.add(books);
            return store;
        }

        int bookCalls() { return bookCalls.get(); }

        int runningCalls() {
            return org.mockito.Mockito.mockingDetails(statistics).getInvocations().size();
        }

        int summaryCalls(boolean owner) {
            String method = owner ? "summary" : "publicSummary";
            return (int) org.mockito.Mockito.mockingDetails(statistics).getInvocations().stream()
                    .filter(call -> method.equals(call.getMethod().getName())).count();
        }

        PrivateChatController controller(ChatModel model, SiteChatRoute.Mode mode, boolean disableThinking,
                                         Optional<SiteResearch> research) {
            var service = new RunAgentService(ChatClient.builder(model, ObservationRegistry.NOOP, null, null), prompts,
                    () -> new ToolCallback[0], MessageWindowChatMemory.builder().maxMessages(20).build(), ObservationTestSupport.noop(),
                    Optional.empty());
            var router = new SiteChatIntentRouter(model, ObservationRegistry.NOOP, prompts, metrics, true, disableThinking, mode);
            // A fresh controller per case: its four-second start interval would otherwise space out the whole set.
            return new PrivateChatController(service, TOKEN, evidence, true, 1_000, Optional.empty(),
                    new SiteTrainingChat(statistics, true), metrics, router, research);
        }

        Outcome chat(String body, boolean stream, ChatModel model) {
            var controller = controller(model, SiteChatRoute.Mode.OFF, false, Optional.empty());
            var client = WebTestClient.bindToController(controller).build();
            long started = System.nanoTime();
            var request = client.post().uri("/api/v1/chat").contentType(MediaType.APPLICATION_JSON)
                    .accept(stream ? MediaType.TEXT_EVENT_STREAM : MediaType.APPLICATION_JSON).bodyValue(body).exchange();
            if (!stream) {
                var result = request.expectBody(String.class).returnResult();
                return json(result.getStatus().value(), result.getResponseBody(), started);
            }
            List<ServerSentEvent<String>> events = request.returnResult(new ParameterizedTypeReference<ServerSentEvent<String>>() { })
                    .getResponseBody().collectList().block(STEP);
            var deltas = new StringBuilder();
            for (var event : events) {
                if (event.event() == null) continue;
                JsonNode payload = JSON.readTree(event.data());
                if ("delta".equals(event.event())) deltas.append(payload.path("text").asString(""));
                else if ("error".equals(event.event())) {
                    return new Outcome(payload.path("status").asInt(500), null, null, elapsed(started), deltas.toString(), null);
                } else {
                    JsonNode evidence = payload.path("evidence").isObject() ? payload.path("evidence") : null;
                    return new Outcome(200, payload.path("content").asString(""), evidence, elapsed(started), deltas.toString(), null);
                }
            }
            return new Outcome(502, null, null, elapsed(started), deltas.toString(), null);
        }

        @Override public void close() { EvidenceTestSupport.close(evidence); }
    }

    /** Answers the routing question with the case's decision and the visitor question with a cited or plain script. */
    static class ScriptedSiteChatModel implements ChatModel {
        private final JsonNode decision;

        private volatile Intent intent;

        Intent intent() { return intent; }

        ScriptedSiteChatModel(JsonNode decision) { this.decision = decision; }

        @Override public ToolCallingChatOptions getOptions() { return ToolCallingChatOptions.builder().build(); }

        @Override public ChatResponse call(Prompt prompt) { return response(answer(prompt)); }

        @Override public Flux<ChatResponse> stream(Prompt prompt) {
            String answer = answer(prompt);
            // Chunks end where a cited paragraph ends, as a provider's chunks roughly do.
            return Flux.fromIterable(answer.equals(CITED_FIRST + CITED_SECOND) ? List.of(CITED_FIRST, CITED_SECOND) : List.of(answer))
                    .map(ScriptedSiteChatModel::response);
        }

        String answer(Prompt prompt) {
            String system = prompt.getSystemMessage().getText();
            if (system.contains("Classify the current question")) return decision.toString();
            for (Intent candidate : Intent.values()) {
                if (system.contains("Initial intent: " + SiteChatRoute.promptKey(candidate))) intent = candidate;
            }
            boolean cited = system.contains("sourceRefs")
                    && prompt.getInstructions().stream().anyMatch(message -> message.getText().contains("[E1]"));
            return cited ? CITED_FIRST + CITED_SECOND : PLAIN;
        }

        private static ChatResponse response(String text) {
            return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
        }
    }

    /** One dimension per topic. Unknown queries are orthogonal to all books and never cause a zero-vector failure. */
    private static final class TopicEmbedding implements EmbeddingModel {

        @Override public float[] embed(Document document) { return vector(document.getText()); }

        @Override public int dimensions() { return TOPICS.size() + 1; }

        @Override public EmbeddingResponse call(EmbeddingRequest request) {
            var results = new ArrayList<Embedding>();
            for (String text : request.getInstructions()) results.add(new Embedding(vector(text), results.size()));
            return new EmbeddingResponse(results);
        }

        private static float[] vector(String text) {
            String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
            float[] vector = new float[TOPICS.size() + 1];
            vector[TOPICS.size()] = 1f;
            for (int i = 0; i < TOPICS.size(); i++) {
                if (TOPICS.get(i).matcher(normalized).find()) {
                    vector[i] = 1f;
                    vector[TOPICS.size()] = 0f;
                }
            }
            return vector;
        }
    }
}
