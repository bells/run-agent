package cn.watsonzhu.runagent.service;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.conversation.ChatHistory;

/** Untrusted text references. Only the host can decide which of them apply to this turn. */
public record AdviceCandidate(Relation relation, Person person, TextRef personRef, TextRef event, TextRef city,
                              TextRef day, TextRef time, List<Topic> topics, Nutrition nutrition, TextRef nutritionRef,
                              TextRef duration, TextRef carbPerServing, TextRef trainedCarbRate, TextRef drinkCarbs) {
    public enum Relation { NEW, CONTINUE, CORRECT, SWITCH, UNCERTAIN }
    public enum Person { SELF, OTHER, UNKNOWN }
    public enum Topic { RACE_PREP, FUELING, SUPPLEMENT, WEATHER, PACING, GEAR, RECOVERY }
    public enum Nutrition { FUELING, SUPPLEMENT, AMBIGUOUS, NONE }
    public record TextRef(int turn, String text) {}

    public AdviceCandidate {
        if (relation == null) relation = Relation.UNCERTAIN;
        if (person == null) person = Person.UNKNOWN;
        if (nutrition == null) nutrition = Nutrition.NONE;
        topics = topics == null ? List.of() : List.copyOf(topics).stream().distinct().limit(3).toList();
    }

    private static final Pattern SENSITIVE = Pattern.compile(
            "已在站主会话中显示跑步统计|密码|密钥|令牌|验证码|凭据|授权码|口令|私钥"
            + "|authorization|bearer|password|passwd|api[ _-]?key|access[ _-]?key|token|secret|cookie|sk-[a-z0-9_-]{6,}"
            + "|(?:gh[pousr]_|github_pat_)[a-z0-9_]{6,}"
            + "|https?://|www\\.|(?:\\d{1,3}\\.){3}\\d{1,3}|(?:[a-f0-9]{0,4}:){3,}[a-f0-9:]+"
            + "|经度|纬度|经纬|坐标|轨迹|定位|GPS|\\b(?:lat|lng|lon|latitude|longitude)\\b"
            + "|\\d{1,3}\\.\\d{4,}+(?!\\s*(?:公里|千米|km(?![a-z])))|\\d{1,3}\\s*°\\s*\\d|\\d{1,3}\\.\\d+\\s*[, ]\\s*-?\\d{1,3}\\."
            + "|住址|地址|门牌|小区|单元|[路街巷弄道村]\\s*[0-9一二三四五六七八九十]+|\\d{1,6}\\s*(?:号?楼|[栋幢室])"
            + "|\\d{1,6}\\s+[^,\\n]{1,50}\\s+(?:street|avenue|road|lane|st|ave|rd)\\b",
            Pattern.CASE_INSENSITIVE);

    // Never join fragments around a secret or renumber the older question after withholding a turn.
    static List<String> safeQuestions(String message, List<ChatHistory.Entry> history) {
        var questions = new ArrayList<String>(3);
        questions.add(safeQuestion(message));
        history.reversed().stream().filter(entry -> "user".equals(entry.role())).limit(2)
                .map(ChatHistory.Entry::content).map(AdviceCandidate::safeQuestion).forEach(questions::add);
        return List.copyOf(questions);
    }

    private static String safeQuestion(String text) {
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
        return SENSITIVE.matcher(normalized).find() ? "" : text;
    }
}
