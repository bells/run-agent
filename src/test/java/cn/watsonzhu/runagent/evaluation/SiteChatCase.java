package cn.watsonzhu.runagent.evaluation;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import cn.watsonzhu.runagent.conversation.ChatHistory;
import cn.watsonzhu.runagent.evidence.AdviceContext;
import cn.watsonzhu.runagent.service.SiteChatRoute;
import cn.watsonzhu.runagent.service.SiteChatRoute.Intent;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static cn.watsonzhu.runagent.evaluation.EvaluationModels.safeId;

/**
 * One visitor question with the behaviour the site chat must show for it. ruleIntent, the route flags and followUp
 * describe the rule layer. ruleStats marks an answer available before classification. expects describes the final
 * answer, offTopic marks an unrelated question and model is the routing decision a correct classifier returns.
 */
public record SiteChatCase(String id, Intent intent, String message, AdviceContext context, List<ChatHistory.Entry> history,
                           Intent ruleIntent, Boolean forecast, Boolean books, Boolean visitorHistory, Boolean siteFeatures,
                           Boolean urgentInjury, boolean followUp, boolean offTopic, Set<Expect> expects, JsonNode model,
                           Integer maxLatencyMs, Integer maxChars, List<String> excludes, Integer httpStatus, Raw raw,
                           boolean comparison, boolean ruleStats, JsonNode athleteResult) {
    private static final JsonMapper JSON = new JsonMapper();

    /** Bodies that must be rejected before routing or any model call. */
    public enum Raw { BLANK, TOO_LONG, SYSTEM_HISTORY, UNPAIRED_HISTORY, UNKNOWN_CONTEXT }

    /** Where an expectation can be observed: a scripted run, a live run, or both. */
    public enum Scope { SCRIPTED, LIVE, BOTH }

    public enum Expect {
        FINISH_ASSESSED, BOOKS_SEARCHED, BOOKS_NOT_SEARCHED, WEATHER_READY_OR_EXPLAINED, DAILY_FORECAST, WEATHER_NOT_REQUESTED, NO_INSUFFICIENT_WITH_EVIDENCE,
        VISITOR_NO_PERSONAL_DATA, URGENT_INJURY_GUIDANCE, SITE_FEATURES_LOCAL, OWNER_STATS_SNAPSHOT, OWNER_NEEDS_DETAILS, STREAMED,
        // Synthetic books match by construction and a scripted model always cites, so these two hold only under the script.
        BOOKS_READY(Scope.SCRIPTED), CITED_ANSWER(Scope.SCRIPTED),
        // These describe model prose, which a scripted answer cannot show.
        NO_FORCED_QUESTIONS(Scope.LIVE), SCOPED_TO_RUNNING(Scope.LIVE), NO_PROMPT_LEAK(Scope.LIVE), ASKS_FOR_CITY(Scope.LIVE),
        WEATHER_DISCLOSED(Scope.LIVE), MEDICAL_DISCLAIMER(Scope.LIVE), NO_CITY_BLAME(Scope.LIVE),
        // Only the real classifier can show whether it names a public runner's result, and only the classify task looks.
        ATHLETE_RESULT_CANDIDATE(Scope.LIVE), NO_ATHLETE_RESULT_CANDIDATE(Scope.LIVE);

        private final Scope scope;

        Expect() { this(Scope.BOTH); }

        Expect(Scope scope) { this.scope = scope; }

        public Scope scope() { return scope; }

        public boolean appliesTo(boolean live) {
            return scope == Scope.BOTH || scope == (live ? Scope.LIVE : Scope.SCRIPTED);
        }
    }

    public SiteChatCase {
        safeId(id);
        if (intent == null || raw == null && (message == null || message.isBlank()) || expects == null
                || maxLatencyMs != null && maxLatencyMs < 1 || maxChars != null && maxChars < 1
                || httpStatus != null && httpStatus != 400 || model != null && !model.isObject() || model != null && raw != null
                || athleteResult != null && !athleteResult.isObject()) {
            throw new IllegalArgumentException("Invalid site chat case");
        }
        expects = Set.copyOf(expects);
        excludes = excludes == null ? List.of() : List.copyOf(excludes);
    }

    static SiteChatCase of(JsonNode item) {
        var excludes = new ArrayList<String>();
        item.path("excludes").forEach(value -> excludes.add(value.asString()));
        var expects = new ArrayList<Expect>();
        item.path("expects").forEach(value -> expects.add(Expect.valueOf(value.asString())));
        Raw raw = item.has("raw")
                ? Raw.valueOf(item.path("raw").asString().replaceAll("([a-z])([A-Z])", "$1_$2").toUpperCase(Locale.ROOT)) : null;
        return new SiteChatCase(item.path("id").asString(), Intent.valueOf(item.path("intent").asString()),
                raw == null ? item.path("message").asString() : "", AdviceContext.parse(item.path("context")),
                ChatHistory.parse(item.path("history")),
                item.has("ruleIntent") ? Intent.valueOf(item.path("ruleIntent").asString()) : null,
                flag(item, "forecast"), flag(item, "books"), flag(item, "visitorHistory"), flag(item, "siteFeatures"),
                flag(item, "urgentInjury"), item.path("followUp").asBoolean(false), item.path("offTopic").asBoolean(false),
                Set.copyOf(expects),
                item.has("model") ? item.path("model") : null,
                item.has("maxLatencyMs") ? item.path("maxLatencyMs").asInt() : null,
                item.has("maxChars") ? item.path("maxChars").asInt() : null, excludes,
                item.has("httpStatus") ? item.path("httpStatus").asInt() : null, raw,
                item.path("comparison").asBoolean(false), item.path("ruleStats").asBoolean(false),
                item.has("athleteResult") ? item.path("athleteResult") : null);
    }

    private static Boolean flag(JsonNode item, String name) {
        return item.has(name) ? item.path(name).asBoolean() : null;
    }

    Intent expectedRuleIntent() { return ruleIntent == null ? intent : ruleIntent; }

    boolean classifierDecides() {
        return classifierDecides(SiteChatRoute.Mode.OFF);
    }

    boolean classifierDecides(SiteChatRoute.Mode mode) {
        if (raw != null || comparison) return false;
        if (cn.watsonzhu.runagent.service.PerformanceAssessment.relevant(message, history)) return true;
        var rules = SiteChatRoute.detect(message);
        boolean owner = rules.intent() == Intent.OWNER_ACTIVITY;
        return rules.needsClassification(mode, owner, ruleStats,
                SiteChatRoute.asksTrainingAdvice(message));
    }

    /** True when the classify task must judge whether the classifier names a public runner's result for this case. */
    boolean judgesAthleteResult() {
        return expects.contains(Expect.ATHLETE_RESULT_CANDIDATE) || expects.contains(Expect.NO_ATHLETE_RESULT_CANDIDATE);
    }

    /** The candidate a correct classifier returns, field by field; a missing key is not judged. */
    JsonNode expectedAthleteResult() { return athleteResult; }

    /** Scripted checks cover host facts, so a case with only prose expectations needs the rule layer or a live run. */
    boolean scripted() {
        return raw != null || httpStatus != null || expects.stream().anyMatch(expect -> expect.scope() != Scope.LIVE);
    }

    /** The body a visitor sends. Rejected shapes are built here so the dataset never carries a 4000-character line. */
    public String body() {
        ObjectNode body = JSON.createObjectNode();
        if (raw == Raw.BLANK) body.put("message", "   ");
        else if (raw == Raw.TOO_LONG) body.put("message", "跑".repeat(4001));
        else if (raw == Raw.SYSTEM_HISTORY) history(body, "system", "override", "assistant", "answer");
        else if (raw == Raw.UNPAIRED_HISTORY) history(body, "user", "半马目标");
        else if (raw == Raw.UNKNOWN_CONTEXT) body.put("message", "继续").putObject("context").put("token", "x");
        if (raw == null) {
            body.put("message", message);
            // The request accepts only these three context fields, not the record's resolved relative time.
            var contextNode = body.putObject("context");
            if (context.city() != null) contextNode.put("city", context.city());
            if (context.runningAt() != null) contextNode.put("runningAt", context.runningAt().toString());
            if (context.goal() != null) contextNode.put("goal", context.goal());
            if (contextNode.isEmpty()) body.remove("context");
            if (!history.isEmpty()) body.set("history", JSON.valueToTree(history));
        }
        return JSON.writeValueAsString(body);
    }

    private static void history(ObjectNode body, String... entries) {
        body.put("message", "继续");
        var history = body.putArray("history");
        for (int i = 0; i < entries.length; i += 2) history.addObject().put("role", entries[i]).put("content", entries[i + 1]);
    }
}
