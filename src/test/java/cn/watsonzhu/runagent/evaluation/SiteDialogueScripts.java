package cn.watsonzhu.runagent.evaluation;

import java.util.List;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.service.AdviceCandidate;
import cn.watsonzhu.runagent.service.AdviceCandidate.Nutrition;
import cn.watsonzhu.runagent.service.AdviceCandidate.Person;
import cn.watsonzhu.runagent.service.AdviceCandidate.Relation;
import cn.watsonzhu.runagent.service.AdviceCandidate.TextRef;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter.Decision;
import cn.watsonzhu.runagent.service.SiteChatRoute;
import org.springframework.ai.chat.prompt.Prompt;

import static cn.watsonzhu.runagent.evaluation.EvaluationFixtures.JSON;
import static cn.watsonzhu.runagent.service.AdviceCandidate.Nutrition.AMBIGUOUS;
import static cn.watsonzhu.runagent.service.AdviceCandidate.Person.*;
import static cn.watsonzhu.runagent.service.AdviceCandidate.Relation.*;
import static cn.watsonzhu.runagent.service.AdviceCandidate.Topic.*;
import static cn.watsonzhu.runagent.service.SiteChatRoute.Intent.*;

/** Synthetic model responses indexed by turn ID. No expected execution labels enter this model. */
class SiteDialogueScripts extends SiteChatEvaluation.ScriptedSiteChatModel {
    private static final Pattern DOCUMENT = Pattern.compile("\\[(E[1-3])] Retrieved from 合成训练指南 / 第 ([19]) 节");
    static final String ACTION = "合成回答：按现场情况调整跑步计划。";

    SiteDialogueScripts(String id, SiteChatRoute.Mode mode) {
        super(candidate(id, mode));
    }

    private static tools.jackson.databind.JsonNode candidate(String id, SiteChatRoute.Mode mode) {
        if (id.startsWith("dev-14-")) {
            var node = JSON.createObjectNode().put("intent", "PERFORMANCE_ASSESSMENT")
                    .put("trainingAdvice", false).put("forecast", false);
            var result = node.putObject("performance");
            result.put("relation", switch (id) {
                case "dev-14-1" -> "NEW";
                case "dev-14-2" -> "CORRECT";
                case "dev-14-3" -> "CONTINUE";
                default -> throw new IllegalArgumentException("Unknown assessment script");
            });
            return node;
        }
        var advice = switch (id) {
            case "dev-01-1" -> new AdviceCandidate(NEW, OTHER, ref("队友"), ref("海湾半马"), null, ref("明早"),
                    ref("明早"), List.of(FUELING, RACE_PREP), AMBIGUOUS, ref("补剂"), null, null, null, null);
            case "dev-01-2" -> new AdviceCandidate(CONTINUE, OTHER, old("队友"), old("海湾半马"), ref("深圳"),
                    ref("明天"), old("明早"), List.of(WEATHER, FUELING, RACE_PREP), AMBIGUOUS, old("补剂"),
                    null, null, null, null);
            case "dev-02-1" -> weather(NEW, ref("深圳"), "明天", "上午");
            case "dev-02-2" -> weather(CORRECT, ref("上海"), "明天", "早上八点");
            case "dev-03-1" -> weather(NEW, ref("北京"), "明早", "八点");
            case "dev-03-2" -> weather(CONTINUE, old("北京"), "明天", "上午九点");
            case "dev-04-1" -> weather(NEW, ref("深圳"), "明天", "8点");
            case "dev-04-2" -> weather(CORRECT, ref("深圳"), "后天", "下午三点");
            case "dev-05-1" -> new AdviceCandidate(NEW, OTHER, ref("同学"), ref("半马"), null, ref("周末"), null,
                    List.of(FUELING, RACE_PREP), Nutrition.FUELING, ref("补给"), null, null, null, null);
            case "dev-05-2" -> nutrition(CORRECT, OTHER, "他", "肌酸", Nutrition.SUPPLEMENT);
            case "dev-06-1" -> nutrition(NEW, SELF, "我", "能量胶", Nutrition.FUELING);
            case "dev-06-2" -> nutrition(SWITCH, SELF, "我", "补铁", Nutrition.SUPPLEMENT);
            case "dev-07-1" -> weather(NEW, null, "明天", "晨跑");
            case "dev-07-2" -> weather(CONTINUE, ref("深圳"), "明早", "8点");
            case "dev-08-1" -> weather(NEW, ref("朝阳"), "明早", "8点");
            case "dev-08-2" -> weather(CORRECT, ref("北京"), "明天", "八点");
            case "dev-09-1" -> weather(NEW, ref("上海"), "明天", "八点");
            case "dev-09-2" -> weather(SWITCH, ref("深圳"), "明早", "八点");
            case "dev-10-1" -> weather(NEW, ref("上海"), "明天", "8点", OTHER, "朋友");
            case "dev-10-2" -> weather(SWITCH, null, "明天", "中午", SELF, "我自己");
            case "dev-11-1" -> weather(NEW, ref("北京"), "明天", "早上八点", SELF, "我");
            case "dev-11-2" -> nutrition(SWITCH, SELF, "我", "补给", Nutrition.FUELING);
            case "dev-12-1" -> new AdviceCandidate(NEW, UNKNOWN, null, ref("半马"), null, null, null,
                    List.of(RACE_PREP), Nutrition.NONE, null, null, null, null, null);
            case "dev-12-2" -> null; // Emergency bypass must never ask the classifier.
            case "dev-13-1" -> weather(NEW, ref("深圳"), "明天", null);
            case "dev-13-2" -> weather(CONTINUE, ref("深圳"), "明天", "下午");
            default -> throw new IllegalArgumentException("Missing dialogue script");
        };
        var intent = advice == null || advice.nutrition() == Nutrition.SUPPLEMENT
                ? INJURY_AND_SCIENCE : PERSONAL_TRAINING_DECISION;
        var decision = new Decision(intent, null, false, advice != null && advice.topics().contains(WEATHER),
                null, null, advice);
        var node = (tools.jackson.databind.node.ObjectNode) JSON.valueToTree(decision);
        if (mode == SiteChatRoute.Mode.OFF) node.remove("advice");
        return node;
    }

    private static TextRef ref(String text) { return text == null ? null : new TextRef(0, text); }
    private static TextRef old(String text) { return new TextRef(1, text); }

    private static AdviceCandidate weather(Relation relation, TextRef city, String day, String time) {
        return weather(relation, city, day, time, UNKNOWN, null);
    }

    private static AdviceCandidate weather(Relation relation, TextRef city, String day, String time, Person person, String who) {
        return new AdviceCandidate(relation, person, ref(who), null, city, ref(day), ref(time), List.of(WEATHER),
                Nutrition.NONE, null, null, null, null, null);
    }

    private static AdviceCandidate nutrition(Relation relation, Person person, String who, String product, Nutrition kind) {
        return new AdviceCandidate(relation, person, ref(who), null, null, null, null,
                List.of(kind == Nutrition.SUPPLEMENT ? SUPPLEMENT : FUELING), kind, ref(product), null, null, null, null);
    }

    @Override String answer(Prompt prompt) {
        var system = prompt.getSystemMessage().getText();
        if (system.contains("Classify the current question")) return super.answer(prompt);
        if (!system.contains("sourceRefs")) return ACTION;
        var response = JSON.createObjectNode();
        var paragraphs = response.putArray("paragraphs");
        for (var message : prompt.getInstructions()) {
            var matcher = DOCUMENT.matcher(message.getText());
            while (matcher.find()) {
                var text = matcher.group(2).equals("1") ? "合成回答：赛前留出减量期。" : "合成回答：途中沿用训练时试过的补给。";
                paragraphs.addObject().put("text", text).putArray("sourceRefs").add(matcher.group(1));
            }
        }
        if (paragraphs.isEmpty()) return super.answer(prompt);
        return response.toString();
    }
}
