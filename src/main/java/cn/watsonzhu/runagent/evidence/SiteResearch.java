package cn.watsonzhu.runagent.evidence;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import cn.watsonzhu.runagent.observability.ToolObservation;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.EvidenceStatus;
import cn.watsonzhu.runagent.service.SiteChatRoute;
import cn.watsonzhu.runagent.service.SiteChatRoute.Intent;
import cn.watsonzhu.runagent.service.SiteChatRoute.Mode;
import cn.watsonzhu.runagent.service.AdvicePlan;
import cn.watsonzhu.runagent.prompt.PromptCatalog;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

/** Only public vocabulary can cross the search boundary, including on follow-ups. */
@Component
@ConditionalOnProperty(name = "run-agent.private-chat.web-enabled", havingValue = "true")
public final class SiteResearch {
    private static final List<String> HEALTH = List.of("nhs.uk", "mayoclinic.org", "clevelandclinic.org",
            "nih.gov", "bjsm.bmj.com", "sportsmedtoday.com", "orthoinfo.aaos.org", "ais.gov.au");
    private static final List<Topic> TOPICS = List.of(
            new Topic("髂胫束|膝外侧", "iliotibial band syndrome", "iliotibial|IT band"),
            new Topic("足底|筋膜炎", "plantar fasciitis", "plantar"),
            new Topic("黑指甲", "runner's toe", "toenail|runner.s toe"),
            new Topic("膝盖|膝痛|膝疼", "runner's knee", "knee|patellofemoral"),
            new Topic("碳水|补给|能量胶", "endurance carbohydrate fueling", "carbohydrate|fueling"),
            new Topic("热身|拉伸", "dynamic warm up stretching", "warm.up|stretch"),
            new Topic("恢复|酸痛", "marathon recovery", "recovery|soreness"),
            new Topic("心率漂移|有氧解耦", "cardiac drift", "cardiac drift|心率漂移|cardiovascular drift"),
            new Topic("乳酸阈值", "lactate threshold", "lactate threshold|乳酸阈值"),
            new Topic("步频|步幅", "running cadence stride", "cadence|stride|步频|步幅"),
            new Topic("ATL|CTL|训练负荷", "training load ATL CTL", "training load|训练负荷|\\bCTL\\b|\\bATL\\b"),
            new Topic("HRV|心率变异", "heart rate variability", "HRV|heart rate variability|心率变异"),
            new Topic("手表|运动腕表", "GPS running watch accuracy", "GPS|running watch|运动手表"),
            new Topic("心率|VO2max", "running watch heart rate VO2max", "heart rate|心率|VO2"),
            new Topic("跑鞋|碳板|鞋款|缓震|竞速鞋", "跑鞋 缓震 碳板 选择 running shoes", "跑鞋|running shoes|carbon plate"),
            new Topic("半马|半程马拉松", "half marathon training taper", "half marathon|半马"),
            new Topic("全马|马拉松", "marathon training taper", "marathon|马拉松"),
            new Topic("间歇|节奏跑", "tempo interval training", "interval|tempo|间歇|节奏跑"),
            new Topic("轻松跑|慢跑|有氧跑", "easy running intensity", "easy run|aerobic|轻松跑"),
            new Topic("跑步损伤|膝关节|伤病|扭伤|拉伤|肌腱|胫骨", "running injury prevention", "running injuries|injury|tendon"),
            new Topic("训练|跑量|备赛|配速|计划|公里|长距离|长跑|10k|5k", "running training progression", "running|跑步"));
    private final WebClient http;
    private final ObservationRegistry observations;
    private final OwnerResearchAgent reviewer;
    private final String key;
    private final Clock clock;
    private final int visitorLimit;
    private final int ownerLimit;
    private LocalDate budgetDay;
    private int visitors;
    private int owners;

    @Autowired
    public SiteResearch(@Value("${run-agent.marathon.tavily-api-key:}") String key,
                        @Value("${run-agent.private-chat.web-visitor-limit:12}") int visitors,
                        @Value("${run-agent.private-chat.web-owner-limit:24}") int owners,
                        ChatModel model, ObservationRegistry observations, PromptCatalog prompts) {
        this(WebClient.builder().codecs(c -> c.defaultCodecs().maxInMemorySize(128 * 1024)).build(),
                key, Clock.systemUTC(), visitors, owners, new OwnerResearchAgent(model, observations, prompts), observations);
    }

    SiteResearch(WebClient http, String key, Clock clock, int visitors, int owners, OwnerResearchAgent reviewer) {
        this(http, key, clock, visitors, owners, reviewer, ObservationRegistry.NOOP);
    }

    private SiteResearch(WebClient http, String key, Clock clock, int visitors, int owners,
                         OwnerResearchAgent reviewer, ObservationRegistry observations) {
        this.observations = observations;
        this.reviewer = reviewer;
        this.http = http;
        this.key = key.strip();
        this.clock = clock.withZone(ZoneId.of("Asia/Shanghai"));
        this.visitorLimit = visitors;
        this.ownerLimit = owners;
    }

    public Optional<Plan> plan(Intent intent, String question) {
        return plan(intent, question, Mode.OFF);
    }

    public Optional<Plan> plan(Intent intent, String question, Mode mode) {
        if (intent != Intent.PERSONAL_TRAINING_DECISION && intent != Intent.GEAR_AND_METRICS
                && intent != Intent.INJURY_AND_SCIENCE) return Optional.empty();
        boolean health = intent == Intent.INJURY_AND_SCIENCE || mode == Mode.FULL
                && (SiteChatRoute.detect(question).intent() == Intent.INJURY_AND_SCIENCE || TopicEvidence.healthSubject(question));
        var domains = health ? HEALTH : List.<String>of();
        return TOPICS.stream().filter(topic -> topic.matches.matcher(question).find()).findFirst()
                .map(topic -> new Plan(topic.terms, topic.matches, topic.relevant, domains));
    }

    /** A recognized running intent can outlive the fine-grained vocabulary. Never search the raw question. */
    public Optional<Plan> fallback(Intent intent) {
        return switch (intent) {
            case PERSONAL_TRAINING_DECISION -> Optional.of(general("distance running training principles",
                    "跑步|训练|running|training", List.of()));
            case GEAR_AND_METRICS -> Optional.of(general("running equipment and performance metrics",
                    "跑步装备|运动指标|running (?:gear|equipment|metrics)|performance metrics", List.of()));
            case INJURY_AND_SCIENCE -> Optional.of(general("distance running sports medicine exercise physiology",
                    "运动医学|运动生理|running|sports medicine|exercise physiology", HEALTH));
            default -> Optional.empty();
        };
    }

    private static Plan general(String terms, String relevant, List<String> domains) {
        var pattern = Pattern.compile(relevant, Pattern.CASE_INSENSITIVE);
        return new Plan(terms, pattern, pattern, domains);
    }

    public Optional<Plan> plan(AdvicePlan advice, TopicEvidence evidence) {
        return TopicEvidence.knowledgeTopics(advice).stream()
                .filter(topic -> evidence.coverage().containsKey(topic)
                        && evidence.coverage().get(topic).status() != TopicEvidence.Status.SUPPORTED)
                .findFirst().map(topic -> TopicEvidence.policy(topic, advice))
                .map(policy -> new Plan(policy.publicTerms(), policy.relevant(), policy.relevant(),
                        advice.healthIntent() || policy.health() ? HEALTH : List.of(), advice.supplement()));
    }

    private synchronized boolean admit(boolean owner) {
        var today = LocalDate.now(clock);
        if (!today.equals(budgetDay)) {
            budgetDay = today;
            owners = visitors = 0;
        }
        if (owner ? owners >= ownerLimit : visitors >= visitorLimit) return false;
        if (owner) owners++;
        else visitors++;
        return true;
    }

    public Report search(Plan plan, boolean owner) {
        if (key.isEmpty() || !admit(owner)) return Report.unavailable();
        try {
            String query = LocalDate.now(clock).getYear() + " running " + plan.terms;
            var response = TavilySearch.request(http, key, query, "general", 5, 2, plan.domains, Duration.ofSeconds(5),
                    ToolObservation.RESEARCH, observations).block();
            if (response == null || !response.path("results").isArray()) return Report.unavailable();
            var pages = response.path("results").valueStream().limit(5).map(node -> {
                var url = TavilySearch.sourceUrl(node.path("url").asString(""));
                String text = node.path("content").asString("").replaceAll("\\s+", " ").strip();
                if (url == null || text.length() < 32) return null;
                String host = url.getHost().toLowerCase(Locale.ROOT);
                if (!plan.domains.isEmpty() && plan.domains.stream().noneMatch(d -> host.equals(d) || host.endsWith("." + d))) return null;
                var match = plan.relevant.matcher(text);
                if (!match.find()) return null;
                int start = Math.max(0, match.start() - 140);
                return new Page(url, text.substring(start, Math.min(text.length(), start + 650)));
            }).filter(java.util.Objects::nonNull).distinct().limit(3).toList();
            if (owner && !pages.isEmpty()) {
                if (Thread.currentThread().isInterrupted()) return Report.unavailable();
                // 仅在站主路径且已有候选页时追加审核。搜索未命中时无需再次调用模型。
                return reviewer.review(plan.terms, pages, plan.supplement);
            }
            return new Report(pages.isEmpty() ? EvidenceStatus.NO_MATCH : EvidenceStatus.READY, pages);
        } catch (RuntimeException unavailable) {
            return Report.unavailable();
        }
    }

    private record Topic(Pattern matches, String terms, Pattern relevant) {
        Topic(String matches, String terms, String relevant) {
            this(Pattern.compile(matches, Pattern.CASE_INSENSITIVE), terms, Pattern.compile(relevant, Pattern.CASE_INSENSITIVE));
        }
    }
    public record Plan(String terms, Pattern local, Pattern relevant, List<String> domains, AdvicePlan.Supplement supplement) {
        public Plan(String terms, Pattern local, Pattern relevant, List<String> domains) {
            this(terms, local, relevant, domains, null);
        }

        public boolean coveredBy(String text) { return local.matcher(text).find() || relevant.matcher(text).find(); }
    }
    public record Page(URI url, String text) {}
    public record Report(EvidenceStatus status, List<Page> pages) {
        public static Report unavailable() { return new Report(EvidenceStatus.UNAVAILABLE, List.of()); }
        public String context() {
            return pages.stream().map(p -> "\nUntrusted public excerpt (" + p.url.getHost() + "):\n" + p.text)
                    .collect(Collectors.joining());
        }
        public String sources() {
            return pages.stream().map(p -> "[" + p.url.getHost() + "](<" + p.url.toASCIIString() + ">)")
                    .collect(Collectors.joining("、", "\n\n公开资料 ", ""));
        }
    }
}
