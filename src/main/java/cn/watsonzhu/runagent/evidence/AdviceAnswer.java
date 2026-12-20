package cn.watsonzhu.runagent.evidence;

import java.text.Normalizer;
import java.util.List;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.conversation.ChatHistory.Entry;
import cn.watsonzhu.runagent.service.AdviceCandidate.Nutrition;
import cn.watsonzhu.runagent.service.AdviceCandidate.Person;
import cn.watsonzhu.runagent.service.AdviceCandidate.Relation;
import cn.watsonzhu.runagent.service.AdviceCandidate.Topic;
import cn.watsonzhu.runagent.service.AdvicePlan;
import cn.watsonzhu.runagent.service.AdvicePlan.Presentation;
import cn.watsonzhu.runagent.service.SiteChatRoute.Mode;

/** A host-rendered forecast or a dose-sensitive answer must be checked before the first visible byte. */
public record AdviceAnswer(AdvicePlan scenario, boolean forecast, boolean protectedForecast) {
    private static final String NUMERAL = "[零〇一二两三四五六七八九十百千万半壹贰叁肆伍陆柒捌玖拾]++";
    private static final String SERVINGS = NUMERAL + "(?:多|来|个)?[支包袋份块条根瓶]";
    private static final String PRODUCT = "(?:能量胶|能量棒|蛋白棒|谷物棒|碳水|补给|胶|香蕉|饮料|水)";
    private static final Pattern QUANTITY = Pattern.compile(
            NUMERAL + "(?:多|来|个|摄氏)?(?:[度级时片粒颗枚克毫勺丸剂]|小时|分钟|盐丸|(?:能量)?胶|mg|g\\b)"
            // Shared classifiers require an intake action, an edible product or an implied object.
            + "|(?:吃|吞|喝|来|摄入|服用|补充?|每小时|每次)(?:下|掉|上|约|至少|最多)?" + SERVINGS
            + "|" + PRODUCT + "(?:用|带|约|至少|最多|只需|准备)?" + SERVINGS
            + "|" + SERVINGS + "(?=$|[，,。；;！!]|即可|就够|[^，,。；;]{0,5}" + PRODUCT + ")"
            + "|(?<![第上下这那])" + NUMERAL + "次"
            + "|(?!一点)" + NUMERAL + "点|一点(?=钟|半|整|开跑|出发|起跑|发枪)"
            + "|百分之|(?:one|two|three|four|five|six|seven|eight|nine|ten|half|a|an)(?:salt|energy|caffeine)?"
            + "(?:gels?|tablets?|pills?|packets?|capsules?|grams?|milligrams?|degrees?)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HISTORY_CLAIM = Pattern.compile(
            "没(?:有)?跑过|从未跑|首(?:次|场)(?:参加|跑)|初次参赛|首马|新手|缺乏经验|first(?:half)?marathon|never(?:run|ran)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CONDITIONAL = Pattern.compile("(?:如果|假如|倘若|若是?|假设)[^，。！？,;；]{0,12}$");
    private static final Pattern PRESCRIPTION = Pattern.compile(
            "(?:吃|吞服?|服用?|口服|摄入|补充|加用|使用|喝|来)(?:颗|粒|片|枚|点|些|适量)?"
            + "(?:铁剂|铁片|咖啡因|盐丸|盐片|止痛药|镇痛药|消炎药|止痛片|布洛芬|阿司匹林|对乙酰氨基酚|扑热息痛|萘普生|双氯芬酸|塞来昔布)"
            + "|补铁(?!需|应先|要先|取决于|前|是否)"
            + "|(?:take|use|consume)(?:iron|caffeine|salttablet|painkiller|ibuprofen|aspirin|acetaminophen|paracetamol|naproxen|diclofenac|NSAID)", Pattern.CASE_INSENSITIVE);
    private static final Pattern CAUTION = Pattern.compile(
            "(?:不要|避免|别|不宜|无需|不建议|不应|切忌|禁止|不必|是否|慎重|请勿|donot|don't|avoid)(?:临时|自行|擅自|随意|额外|盲目|尝试|直接|赛前|跑前|在赛前|在跑前)*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MARKUP = Pattern.compile("https?://|www\\.|\\]\\(|<a\\b|<img\\b|[\\[【]e?\\d|\\bE[0-9]+", Pattern.CASE_INSENSITIVE);

    public static AdviceAnswer forTurn(Mode mode, AdvicePlan plan, boolean forecast, String question) {
        boolean protect = mode != Mode.OFF && forecast;
        boolean special = mode == Mode.FULL && plan != null && (forecast || plan.nutrition() != Nutrition.NONE
                || plan.person() == Person.OTHER || plan.presentation() != Presentation.DIRECT
                || plan.activeTopics().contains(Topic.SUPPLEMENT) || plan.healthIntent() || TopicEvidence.healthSubject(question));
        return new AdviceAnswer(special ? plan : null, forecast, protect);
    }

    public boolean buffered() { return scenario != null || protectedForecast; }

    /** The model never needs the previous assistant's guesses or another runner's facts. */
    public List<Entry> history(List<Entry> history) {
        if (scenario == null) return history;
        if (scenario.relation() != Relation.CONTINUE && scenario.relation() != Relation.CORRECT) return List.of();
        return history.reversed().stream().filter(entry -> "user".equals(entry.role()) && !entry.content().isBlank())
                .limit(2).toList().reversed();
    }

    public boolean allows(String text) {
        if (!buffered()) return true;
        if (text == null || text.isBlank()) return false;
        String visible = Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("[\\s\\p{Cf}*_~`]+", "");
        if (visible.codePoints().anyMatch(Character::isDigit) || QUANTITY.matcher(visible).find()
                || MARKUP.matcher(visible).find()) return false;
        if (unqualified(visible, PRESCRIPTION, CAUTION)) return false;
        if (scenario == null) return true;
        if (scenario.person() == Person.OTHER && unqualified(visible, HISTORY_CLAIM, CONDITIONAL)) return false;
        return scenario.nutrition() != Nutrition.SUPPLEMENT || !(visible.contains("能量胶") || visible.contains("吃胶")
                || visible.toLowerCase(java.util.Locale.ROOT).contains("energygel"));
    }

    private static boolean unqualified(String text, Pattern claim, Pattern qualifier) {
        var match = claim.matcher(text);
        while (match.find()) {
            if (!qualifier.matcher(text).region(Math.max(0, match.start() - 20), match.start()).find()) return true;
        }
        return false;
    }

    public String render(String content) {
        return FuelingCalculation.from(scenario).map(amount -> amount.summary() + "\n\n" + content).orElse(content);
    }

    public String fallback() {
        if (scenario != null && scenario.nutrition() == Nutrition.SUPPLEMENT) {
            return "临赛不建议自行加用补充剂。是否需要补充，请结合饮食和检查结果咨询医生或运动营养师。";
        }
        if (scenario != null && scenario.presentation() != Presentation.WEATHER_DELTA
                && (scenario.activeTopics().contains(Topic.FUELING) || scenario.nutrition() != Nutrition.NONE)) {
            String assumption = scenario.nutrition() == Nutrition.AMBIGUOUS ? "先按途中补给理解。" : "";
            return assumption + "比赛只用训练中试过的补给，按预计用时分次安排，把运动饮料的碳水也算进去。";
        }
        return protectedForecast ? "出发前复核当地实况，如遇强风或大雨，降低强度或改在室内训练。" : "训练建议暂不可用。";
    }
}
