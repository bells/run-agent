package cn.watsonzhu.runagent.evidence;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.evidence.RunningEvidenceService.Bundle;
import cn.watsonzhu.runagent.rag.KnowledgeSearchService;
import cn.watsonzhu.runagent.service.AdviceCandidate.Topic;
import cn.watsonzhu.runagent.service.AdvicePlan;
import org.springframework.ai.document.Document;

/** Internal book coverage. E numbers refer to the final, deduplicated passages, never web pages or doses. */
public record TopicEvidence(Bundle bundle, Map<Topic, Coverage> coverage) {
    public TopicEvidence { coverage = Map.copyOf(coverage); }

    public enum Status { SUPPORTED, PARTIAL, MISSING, UNAVAILABLE }
    public record Coverage(Status status, List<String> ids) {
        public Coverage { ids = List.copyOf(ids); }
    }

    /** Specific questions outrank the broad event topic. Preserve the user's order within each priority. */
    static List<Topic> knowledgeTopics(AdvicePlan plan) {
        return plan.activeTopics().stream().filter(topic -> topic != Topic.WEATHER).distinct()
                .sorted(Comparator.comparing(topic -> topic == Topic.RACE_PREP)).toList();
    }

    // These terms describe subject matter only. A topical hit cannot authorize a quantitative recommendation.
    record Policy(String query, String publicTerms, Pattern relevant, Pattern principle, boolean health) {
        Policy(String query, String publicTerms, String relevant, String principle, boolean health) {
            this(query, publicTerms, Pattern.compile(relevant, Pattern.CASE_INSENSITIVE),
                    Pattern.compile(principle, Pattern.CASE_INSENSITIVE), health);
        }

        Status support(String text) {
            if (!relevant.matcher(text).find()) return Status.MISSING;
            return principle.matcher(text).find() ? Status.SUPPORTED : Status.PARTIAL;
        }
    }

    private static final Pattern DURING = Pattern.compile(
            "途中|跑中|赛中|比赛中|运动中|训练中|长跑时|跑步时|运动时|跑步期间|能量胶|during|mid.race|energy gel", Pattern.CASE_INSENSITIVE);
    private static final Map<Topic, Policy> POLICIES = Map.of(
            Topic.FUELING, new Policy("跑步比赛途中补给 碳水 能量胶 运动饮料", "endurance carbohydrate fueling",
                    "补给|碳水|能量胶|运动饮料|carbohydrate|fuel(?:ing|ling)|energy gels?",
                    "练习|训练中|分次|少量|耐受|摄入|补充|搭配|尝试|practice|toleran|intake|consume", true),
            Topic.SUPPLEMENT, new Policy("长跑 营养补充剂 肌酸 铁剂 风险", "sports dietary supplements safety",
                    "补充剂|肌酸|铁剂|补铁|咖啡因|盐丸|维生素|蛋白粉|supplement|creatine|caffeine",
                    "风险|证据|医生|不建议|副作用|谨慎|安全|risk|evidence|safety|medical", true),
            Topic.RACE_PREP, new Policy("长跑比赛赛前准备 减量 热身 起跑", "distance running race preparation taper",
                    "半马|全马|马拉松|赛前|比赛日|备赛|起跑|marathon|race day|pre.race|taper",
                    "准备|减量|热身|休息|睡眠|早餐|训练|warm.up|taper|training|rest", false),
            Topic.PACING, new Policy("长跑比赛 配速策略 节奏", "distance running pacing strategy",
                    "配速|节奏|pace|pacing", "控制|放慢|稳定|均匀|加速|steady|even|split", false),
            Topic.GEAR, new Policy("跑步装备 跑鞋 穿着", "running shoes clothing selection",
                    "跑鞋|装备|穿着|衣物|running shoes|clothing|gear", "选择|合脚|试穿|舒适|保暖|fit|comfort", false),
            Topic.RECOVERY, new Policy("长跑赛后恢复 休息", "distance running recovery",
                    "恢复|酸痛|recovery|soreness", "休息|睡眠|放松|轻松|rest|sleep|easy", true));

    static Policy policy(Topic topic, AdvicePlan plan) {
        var policy = POLICIES.get(topic);
        var product = plan.supplement();
        if (topic != Topic.SUPPLEMENT || product == null) return policy;
        return new Policy("长跑 营养补充剂 " + product.label() + " 风险", "sports " + product.term() + " supplement safety",
                product.mentions(), policy.principle(), true);
    }

    public static boolean mentionsFueling(String text) {
        return POLICIES.get(Topic.FUELING).relevant().matcher(text).find();
    }

    static boolean healthSubject(String text) {
        return text.contains("营养") || text.contains("补剂") || POLICIES.values().stream()
                .anyMatch(policy -> policy.health() && policy.relevant().matcher(text).find());
    }

    record Result(Topic topic, List<Document> matches, boolean failed) {}
    record Selection(List<Document> documents, Map<Topic, Coverage> coverage) {}

    static Selection select(AdvicePlan plan, List<Result> results, int limit) {
        var topics = knowledgeTopics(plan);
        var candidates = new ArrayList<Document>();
        int ranks = results.stream().mapToInt(result -> result.matches().size()).max().orElse(0);
        for (int rank = 0; rank < ranks; rank++) {
            for (var result : results) {
                if (rank >= result.matches().size()) continue;
                var doc = result.matches().get(rank);
                if (doc.getMetadata().get("sourceTitle") instanceof String title && !title.isBlank()
                        && doc.getText() != null && !doc.getText().isBlank()) candidates.add(doc);
            }
        }
        var chosen = new LinkedHashMap<String, Document>();
        for (var topic : topics) {
            // One passage per topic before filling spare slots. A shared passage may support both.
            candidates.stream().filter(doc -> support(plan, topic, doc) != Status.MISSING)
                    .min(Comparator.comparing(doc -> support(plan, topic, doc)))
                    .ifPresent(doc -> chosen.putIfAbsent(doc.getId(), doc));
        }
        for (var doc : candidates) {
            if (chosen.size() >= limit) break;
            if (topics.stream().anyMatch(topic -> support(plan, topic, doc) != Status.MISSING)) {
                chosen.putIfAbsent(doc.getId(), doc);
            }
        }
        var documents = chosen.values().stream().limit(limit).toList();
        var coverage = new EnumMap<Topic, Coverage>(Topic.class);
        for (var topic : topics) {
            var ids = new ArrayList<String>();
            Status status = results.stream().anyMatch(result -> result.topic() == topic && result.failed())
                    ? Status.UNAVAILABLE : Status.MISSING;
            for (int i = 0; i < documents.size(); i++) {
                var match = support(plan, topic, documents.get(i));
                if (match == Status.MISSING) continue;
                ids.add("E" + (i + 1));
                if (match == Status.SUPPORTED || status != Status.SUPPORTED) status = match;
            }
            coverage.put(topic, new Coverage(status, ids));
        }
        return new Selection(documents, coverage);
    }

    private static Status support(AdvicePlan plan, Topic topic, Document doc) {
        var text = KnowledgeSearchService.bookEvidence(doc.getText());
        var status = policy(topic, plan).support(text);
        // Recovery passages can contain carbohydrate advice entirely unrelated to in-race fueling.
        if (topic == Topic.FUELING && status == Status.SUPPORTED && !DURING.matcher(text).find()) return Status.PARTIAL;
        return status;
    }
}
