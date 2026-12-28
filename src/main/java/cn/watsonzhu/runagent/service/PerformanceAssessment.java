package cn.watsonzhu.runagent.service;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.conversation.ChatHistory.Entry;
import cn.watsonzhu.runagent.model.running.DistanceType;
import cn.watsonzhu.runagent.service.PerformanceCandidate.Comparison;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter.Decision;
import cn.watsonzhu.runagent.service.SiteChatRoute.Intent;

import static cn.watsonzhu.runagent.service.FinishResult.*;

/** Pure assessment policy. It never grants access to private history or accepts a model-supplied number. */
public final class PerformanceAssessment {
    private PerformanceAssessment() {}

    public record Plan(String answer, boolean clarify, boolean training, String standings, String explanation) {}

    private static final Pattern ASSESS = Pattern.compile(
            "水平|普通人|大众|评价|怎么样|咋样|如何|表现|算不算|算慢|算快|厉害|跑得|拿得出手|快吗|慢吗|排第|百分位|超过多少|配速多少|差多少");
    private static final Pattern FINISH = Pattern.compile("完赛|跑完|跑了|用时|计时|净成绩|枪声成绩|耗时|成绩|手表记录");
    private static final Pattern RECORDS = Pattern.compile("最好成绩|个人最佳|历史记录|历史最好|(?i:\\bPB\\b)|站主|博主");
    private static final Pattern STANDINGS = Pattern.compile(
            "(?:^|[,。!?;\\s]|查|看|问|还有|以及|顺便|这场|这届)((?:男子组?|女子组?|男女)?(?:前[三3]名?|冠军|领奖台|总榜))"
                    + "(?:是谁|有哪些|都有谁|的成绩|呢|多少|成绩|[?？]|$)");
    private static final Pattern PODIUM_FOLLOW_UP = Pattern.compile(
            "(?:那|请问)?这[届场](?:比赛)?(?:女子|男子|男女)?(?:组)?(?:前三名?|冠军|总榜)(?:是谁|呢)?[?？。]?");
    private static final Pattern SWITCH = Pattern.compile("换个|另一场|换成|朋友|同事|队友|跑友跑|他跑|她跑|我自己|假如|如果");
    private static final Pattern MILESTONE = Pattern.compile("(?:半马|半程马拉松).{0,10}(?:刚|首次|成功|已)?破[二2](?!\\d)");
    private static final Pattern GOAL_ONLY = Pattern.compile("想|目标|争取|计划|预计|能否|如何破|怎么破|假如|如果|准备|怎么练|训练|怎么安排");
    private static final Pattern FOLLOW = Pattern.compile("那|更正|改成|其实|说错|刚才|距离|差多少|同场|参赛的人|经常跑|年龄组|换算|怎么练");
    private static final Pattern GUN_REQUEST = Pattern.compile("(?:按|看|用|算|以)枪声");
    private static final Pattern PRIVATE_RANK = Pattern.compile("我.{0,6}(?:名次|第几|排名)|个人查分|查我的成绩");
    private static final Pattern RANK = Pattern.compile("同场|本场|参赛的人|参赛者|完赛者|排第|名次|排名|百分位|超过多少|前多少|年龄组");
    private static final Pattern UNSAFE_PROSE = Pattern.compile(
            "[\\p{N}%％#@<>\\[\\]]|[零一二三四五六七八九十百千万两]+(?:分|秒|名|成|小时|公里|千米|倍|次|天|周|月|年)"
                    + "|百分|前列|前半|后半|领先|超过|击败|排名|名次|大多数|精英|保证|一定能|个人最佳|(?i:pb|https?://|www\\.)");
    private static final String TRAINING = "下一步可以先稳定轻松跑和长距离跑，恢复充分后再逐步加入节奏跑，避免同时增加跑量和强度。";

    static boolean hasResult(String text) {
        if (text.startsWith("完赛通知")) return true;
        var result = parse(text);
        return result.hasTime() && (result.meters() > 0 || FINISH.matcher(text).find());
    }

    public static boolean asksStandings(String message) {
        return PODIUM_FOLLOW_UP.matcher(message.strip()).matches();
    }

    public static boolean relevant(String message, List<Entry> history) {
        if (ResultNotice.matches(message) || PRIVATE_RANK.matcher(message).find()) return true;
        if (RECORDS.matcher(message).find()) return false;
        var facts = parse(message);
        if ((facts.hasTime() || facts.conflict()) && (facts.meters() > 0 || FINISH.matcher(message).find()
                || ASSESS.matcher(message).find()) || MILESTONE.matcher(message).find()) return true;
        if (SiteTrainingChat.pureStatistics(message, true)) return false;
        if (ASSESS.matcher(message).find() && message.contains("成绩")) return true;
        return history.reversed().stream().filter(e -> e.role().equals("user")).limit(2)
                .anyMatch(e -> hasResult(e.content()));
    }

    public static Optional<Plan> resolve(String message, List<Entry> history, Decision decision) {
        String text = normalize(message);
        boolean notice = text.startsWith("完赛通知");
        boolean semantic = decision != null && decision.intent() == Intent.PERFORMANCE_ASSESSMENT;
        var candidate = semantic ? decision.performance() : null;
        // 先验证候选引用，再从原文计算成绩。用户自述只能支持本次评价，不能证明官方名次。
        var questions = AdviceCandidate.safeQuestions(message, history);
        if (candidate != null && !candidate.grounded(questions)) candidate = null;
        var facts = parse(text);
        boolean asks = ASSESS.matcher(text).find();
        boolean finish = FINISH.matcher(text).find();
        if (!notice && RECORDS.matcher(text).find()) return Optional.empty();
        if (!notice && !semantic && decision != null && !asks && switch (decision.intent()) {
            case GEAR_AND_METRICS, INJURY_AND_SCIENCE, OUT_OF_SCOPE -> true;
            default -> false;
        }) return Optional.empty();
        if (text.contains("个人查分") || PRIVATE_RANK.matcher(text).find() && !facts.hasTime() && history.isEmpty()) {
            return Optional.of(new Plan("个人名次请通过组委会的官方查分入口核对。无需在这里提供参赛号或身份证号。", false, false, "", ""));
        }
        if (text.contains("计时或项目有歧义")) return clarify("请确认要评价的项目和对应的完赛时间。");
        boolean linked = candidate == null ? (decision == null || semantic)
                && (asks || FOLLOW.matcher(text).find() || facts.target() > 0)
                : candidate.continues();
        if (linked && !SWITCH.matcher(text).find() && !notice && !facts.conflict()) {
            for (int i = 1; i < questions.size() && (!facts.hasTime() || facts.meters() == 0); i++) {
                String older = questions.get(i);
                if (older.isBlank() || older.endsWith("…") || older.endsWith("...")) break;
                var prior = parse(older);
                if (facts.meters() > 0 && prior.meters() > 0 && facts.meters() != prior.meters()) break;
                if (!hasResult(older) && !(prior.hasTime() && FOLLOW.matcher(older).find())) {
                    if (i == 1 && (FOLLOW.matcher(older).find() || ASSESS.matcher(older).find())
                            && !SWITCH.matcher(older).find() && prior.meters() == 0) continue;
                    break;
                }
                facts = facts.withHistory(prior);
                if (SWITCH.matcher(older).find()) break;
            }
        }
        if (facts.conflict() && (notice || asks || semantic || finish && facts.meters() > 0)) {
            return clarify("计时或项目不明确，请确认要评价的距离和对应的完赛用时。");
        }
        if (!facts.hasTime()) {
            if (MILESTONE.matcher(text).find() && !GOAL_ONLY.matcher(text).find()) {
                return Optional.of(new Plan("恭喜半马破二！从大众健身的角度看，这体现了不错的持续跑步能力。"
                        + "没有具体用时，暂时不能精确计算平均配速。", false, false, "", ""));
            }
            if (notice || semantic && !GOAL_ONLY.matcher(text).find()
                    || text.contains("这个成绩") && asks) return clarify("这次实际跑了多远、用了多久？");
            return Optional.empty();
        }
        if (!notice && !semantic) {
            var route = SiteChatRoute.detect(text);
            if (route.forecast() || route.intent() == Intent.INJURY_AND_SCIENCE) return Optional.empty();
            if (!finish && !asks && !linked && facts.meters() == 0) return Optional.empty();
            if (!asks && decision != null && decision.intent() == Intent.PERSONAL_TRAINING_DECISION
                    && !SiteChatRoute.asksTrainingAdvice(text)) return Optional.empty();
        }
        if (facts.meters() <= 0) {
            if (!notice && !semantic && !asks) return Optional.empty();
            return clarify("这次跑的是多远的项目？");
        }
        boolean gun = facts.gun() > 0 && (facts.net() == 0 || GUN_REQUEST.matcher(text).find());
        int seconds = gun ? facts.gun() : facts.net() > 0 ? facts.net() : facts.elapsed();
        if (seconds <= 0 || seconds * 1000.0 / facts.meters() < 60) return clarify("请确认完赛时间和距离的单位。");
        var group = comparison(text, candidate);
        String label = gun ? "枪声成绩" : facts.net() > 0 ? "净成绩" : "用时";
        String answer = render(facts, seconds, label, group);
        boolean training = SiteChatRoute.asksTrainingAdvice(text) || candidate != null && candidate.trainingRequest() != null
                && candidate.trainingRequest().text().matches(".*(?:练|提升|改善|进步|训练|备赛|提速|提高).*");
        String request = notice ? text.substring(text.indexOf('\n') + 1).replaceFirst("^提问:", "") : text;
        var podium = STANDINGS.matcher(request);
        String standings = podium.find() && !text.matches("(?s).*(?:不查|不要|别查|不用).{0,12}(?:前三|冠军|总榜|领奖台).*")
                ? podium.group(1) : "";
        String explanation = training ? "如何在恢复后逐步改善跑步表现？" :
                group == Comparison.RECREATIONAL_RUNNERS ? "从经常跑步的业余跑者角度，解释这次表现的意义。" : "";
        return Optional.of(new Plan(answer, false, training, standings, explanation));
    }

    private static Comparison comparison(String text, PerformanceCandidate candidate) {
        if (RANK.matcher(text).find()) return text.contains("年龄组") ? Comparison.AGE_GROUP : Comparison.SAME_RACE;
        if (text.contains("普通人") || text.contains("大众")) return Comparison.GENERAL_POPULATION;
        if (text.contains("经常跑") || text.contains("跑友") || text.contains("业余跑者")) return Comparison.RECREATIONAL_RUNNERS;
        if (candidate != null && candidate.comparison() != null && candidate.comparisonRef() != null
                && candidate.comparisonRef().turn() == 0) {
            return candidate.comparison();
        }
        return Comparison.UNSPECIFIED;
    }

    private static Optional<Plan> clarify(String question) {
        return Optional.of(new Plan(question, true, false, "", ""));
    }

    private static String render(FinishResult facts, int seconds, String label, Comparison group) {
        long pace = Math.round(seconds * 1000.0 / facts.meters());
        boolean half = facts.meters() == DistanceType.HALF_MARATHON.meters();
        String assessment = switch (group) {
            case GENERAL_POPULATION -> "从大众健身的角度看，";
            case RECREATIONAL_RUNNERS -> "对业余跑者来说，";
            default -> "";
        };
        assessment += half && seconds < 7200 ? "半马跑进两小时是个不错的耐力表现！"
                : facts.meters() >= 10000 ? "完成这个距离体现了持续运动的耐力。" : "可以把这次表现作为今后同距离比较的基准。";
        String answer = assessment + "按你提供的" + label + "，" + facts.project() + "用时 " + clock(seconds)
                + "，平均配速约 " + duration(pace) + "/公里。";
        int target = facts.target() > 0 ? facts.target() : half ? 7200 : 0;
        if (target > 0) {
            String goal = facts.target() > 0 ? "目标 " + clock(target) : "两小时";
            answer += seconds == target ? "刚好达到" + goal + "。" : seconds < target
                    ? "比" + goal + "快" + duration(target - seconds) + "。" : "距离" + goal + "还差" + duration(seconds - target) + "。";
            if (facts.target() > 0) answer += "目标平均配速约 " + duration(Math.round(target * 1000.0 / facts.meters())) + "/公里。";
        }
        if (group == Comparison.SAME_RACE || group == Comparison.AGE_GROUP) {
            answer += "要判断" + (group == Comparison.AGE_GROUP ? "年龄组" : "同场") + "排名或百分位，需要同届同项目、同一计时口径的名次和人数或完整成绩分布。";
        }
        if (group == Comparison.GENERAL_POPULATION && half && seconds < 7200) {
            answer += "对平时没有系统训练的人来说，难点在于把这个速度维持到半马终点。";
        }
        if (group == Comparison.SELF) answer += "比较个人进步还需要之前同距离的用时。";
        return answer;
    }

    public static String supplement(Plan plan, String generated) {
        if (generated == null || generated.isBlank() || generated.length() > 280
                || UNSAFE_PROSE.matcher(generated).find() || !generated.strip().matches("(?s).*[。！.!]$")) {
            return plan.training() ? TRAINING : "";
        }
        return generated.strip();
    }
}
