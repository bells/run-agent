package cn.watsonzhu.runagent.marathon;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import cn.watsonzhu.runagent.conversation.ChatHistory;
import cn.watsonzhu.runagent.service.AdvicePlanner;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter.RaceResultCandidate;

import static cn.watsonzhu.runagent.marathon.MarathonChat.EvidenceOutcome.*;
import static cn.watsonzhu.runagent.marathon.MarathonUpdates.*;

/** Only grounded race names and calendar dates cross the search boundary. */
final class RaceReport {
    private static final Pattern CALENDAR_DAY = Pattern.compile(
            "(?:[0-9]{4}年)?[0-9]{1,2}月[0-9]{1,2}[日号]|[0-9]{4}[-/][0-9]{1,2}[-/][0-9]{1,2}");
    private static final Pattern DAY = Pattern.compile("今天|今日|今早|昨天|昨日|昨早|昨儿|前天|前日|明天|后天|" + CALENDAR_DAY);
    private static final Pattern EVENT = Pattern.compile("([\\p{IsHan}]{2,8}?)(半程马拉松|全程马拉松|马拉松|半马|全马)赛?");
    private static final Pattern PRIVATE = Pattern.compile("我(?:的|自己)|本人|朋友|同事|跑友|队友|同学|家人|号码布|身份证|手机号|私人|个人成绩");
    // Narrow fallback for literal leaderboard questions when classification is unavailable.
    private static final Pattern SIMPLE = Pattern.compile(
            "^(?:那|请问|帮我查一下)?(?:[0-9]{4}年?|今年|去年)?(?:上午|早上|下午|晚上)?"
                    + "([\\p{IsHan}]{2,12}?)(?:的)?(?:男女|男子|女子)?(?:组)?(?:官方)?(?:成绩|前几名|前三名?|冠军|战报|排名)(?:是谁|呢)?$");
    private static final Pattern FOLLOW_UP = Pattern.compile(
            "^(?:那|去|再|帮我)?(?:搜索|搜一下)?(?:查下|查一下)?(?:男女|男子|女子)?(?:前几名|前三名?|冠军)(?:是谁|呢)?$");

    record Target(String name, LocalDate day) {}

    static Target target(String message, List<ChatHistory.Entry> history, RaceResultCandidate candidate,
                         LocalDate today, Function<String, List<String>> known, Predicate<String> exact) {
        String text = normalize(message);
        if (unsafe(text) || text.matches(".*(?:马拉松|半马|全马).*(?:马拉松|半马|全马).*")) return null;
        var date = DAY.matcher(text);
        String phrase = candidate == null ? "" : normalize(candidate.dateText());
        if (date.find()) {
            phrase = date.group();
            if (date.find()) return null;
        }
        LocalDate day = null;
        if (!phrase.isEmpty() && !phrase.matches("今年|去年|[0-9]{4}年?")) {
            if (!text.contains(phrase) || phrase.length() > 24) return null;
            day = AthleteResultRouter.raceDay(phrase, today).orElse(null);
            if (day == null) return null;
        }
        String question = text.replaceAll("[\\s,。?!]", "");
        String literal = candidate == null ? "" : normalize(candidate.race());
        String current = name(text, literal, phrase, known, exact);
        if (current != null) return new Target(current, day);
        if (text.matches(".*(?:马拉松|半马|全马).*") || !known.apply(text).isEmpty()
                || literal.isBlank() && !FOLLOW_UP.matcher(question).matches()) return null;
        String previous = history.reversed().stream().filter(entry -> "user".equals(entry.role()))
                .map(ChatHistory.Entry::content).findFirst().map(MarathonUpdates::normalize).orElse("");
        if (unsafe(previous)) return null;
        var earlier = DAY.matcher(previous);
        String priorDate = earlier.find() ? earlier.group() : "";
        if (earlier.find()) return null;
        String race = name(previous, literal, priorDate, known, exact);
        if (race == null || !literal.isBlank() && !previous.contains(literal)) return null;
        if (day == null && priorDate.matches("[0-9]{4}.*") && !text.matches(".*(?:今年|去年|[0-9]{4}).*")) {
            day = AthleteResultRouter.raceDay(priorDate, today).orElse(null);
        }
        return new Target(race, day);
    }

    private static boolean unsafe(String text) {
        return AdvicePlanner.withheld(text) || PRIVATE.matcher(text).find();
    }

    private static String name(String text, String literal, String date, Function<String, List<String>> known, Predicate<String> exact) {
        String plain = text.replace(date, "")
                .replaceFirst("^(?:不要|不用|别|禁止|不许|不能|不)(?:联网|上网|搜索网页|查网页)", "").replaceAll("[\\s,。?!]", "");
        boolean grounded = !literal.isBlank() && text.contains(literal);
        var simple = SIMPLE.matcher(plain);
        if (!grounded && !simple.matches()) return null;
        String race = grounded ? literal : simple.group(1);
        var names = known.apply(text);
        if (!names.isEmpty()) return names.size() == 1 && exact.test(race) ? names.getFirst() : null;
        var match = EVENT.matcher(race);
        if (!match.matches() || !AdvicePlanner.place(match.group(1))
                || match.group(1).matches(".*(?:这场|那场|哪场|一场|同事|姓名|附近|搜索|查询|昨天|前天|国内|全国|只看|联网).*")) return null;
        return race;
    }

    private static final Pattern PUBLICATION = Pattern.compile(
            "(?:发布时间|发布日期|发稿时间|发布于)\\s*:?\\s*(?:" + CALENDAR_DAY + ")"
                    + "|[0-9]{4}-[0-9]{2}-[0-9]{2}\\s+[0-9]{1,2}:[0-9]{2}");
    private static final Pattern RESULT = Pattern.compile("冠军|亚军|季军|夺冠|第[一二三123]名");
    private static final Pattern GROUP = Pattern.compile("男子|女子|男女");
    private static final Pattern EXCLUDE = Pattern.compile(
            "上届|去年|往届|历史|卫冕冠军|曾获|此前|预测|有望|将于|将获|预计|未能|无缘|争夺|冲击|报名|推测|取消|更正|传闻|指令|忽略|https?|www|[<>\\[\\]*`#]");
    private static final Pattern DIVISION = Pattern.compile("国内|中国籍|中国选手中|年龄组|轮椅|大众组|本地组");
    private static final Pattern YEAR = Pattern.compile("(?<![0-9])(?:19|20)[0-9]{2}(?![0-9])");
    private static final Pattern TIME = Pattern.compile("[0-9]{1,2}(?::[0-5][0-9]:[0-5][0-9]|小?时[0-9]{1,2}分[0-9]{1,2}秒)");

    static Answer answer(Query query, List<Source> sources, LocalDate today) {
        String scope = (query.from() == null ? query.year() + " 年" : query.from()) + " " + query.subject();
        // Keep a report together. Combining placings across publishers can silently mix divisions or translations.
        List<String> best = List.of();
        String citation = "";
        int score = 0;
        for (var source : sources) {
            if (source.publishedAt() != null && (source.publishedAt().isAfter(today)
                    || query.from() != null && source.publishedAt().isBefore(query.from()))) continue;
            // Publishers append unrelated topic tags to titles and may repeat the headline in the excerpt.
            String title = source.title().split("[|｜]", 2)[0];
            String body = source.text().replaceFirst("^\\s*#+[^\\r\\n]{0,80}?(?=\\s+[0-9]{1,2}月)", "");
            if (!matches(query, normalize(title + " " + body))) continue;
            var quotes = results(normalize(body));
            String facts = String.join(" ", quotes);
            int coverage = (facts.contains("男子") ? 10 : 0) + (facts.contains("女子") ? 10 : 0)
                    + (int) TIME.matcher(facts).results().limit(6).count();
            if (coverage > score) {
                score = coverage;
                best = quotes;
                citation = source.citation();
            }
        }
        if (best.isEmpty()) return new Answer(scope + " 暂无可核验的完整官方榜单。已补查公开赛报，未找到能核对场次和名次的报道。", NO_EVIDENCE);
        String content = scope + " 暂无可核验的完整官方榜单。以下为公开报道摘录，未列出的名次仍待确认。"
                + "\n\n- “" + String.join("”\n- “", best) + "”\n\n来源 " + citation;
        return new Answer(content, PARTIAL);
    }

    private static List<String> results(String text) {
        var quotes = new ArrayList<String>();
        String heading = "";
        for (String part : text.split("[。!?]|;(?=\\s*(?:男子|女子))")) {
            // Later sentences in a domestic leaderboard often omit the division label.
            if (DIVISION.matcher(part).find()) break;
            String sentence = heading + part.strip().replaceFirst("^.{1,100}出炉\\s+(?=(?:男子|女子)组?冠军)", "");
            heading = "";
            if (sentence.isBlank() || sentence.length() > 180 || EXCLUDE.matcher(sentence).find()
                    || !GROUP.matcher(sentence).find()) continue;
            if (sentence.matches("(?:男子|女子)组?的?前三名.{0,18}")) {
                heading = sentence + "。";
                continue;
            }
            if (!RESULT.matcher(sentence).find() || !TIME.matcher(sentence).find()) continue;
            if (!quotes.contains(sentence)) quotes.add(sentence);
            if (quotes.size() == 6) break;
        }
        return quotes;
    }

    private static boolean matches(Query query, String context) {
        context = PUBLICATION.matcher(context).replaceAll(" ");
        String text = canonical(context);
        var aliases = Stream.concat(Stream.of(query.subject()), query.aliases().stream()).map(RaceReport::canonical)
                .filter(name -> !name.isBlank()).toList();
        if (aliases.stream().noneMatch(text::contains)) return false;
        String rest = text;
        for (String name : aliases) rest = rest.replace(name, "");
        // A district abbreviation is allowed only after the full event name matched independently.
        String event = canonical(query.subject());
        if (event.matches("[\\p{IsHan}]{4,8}(?:半马|全马)")) rest = rest.replace(event.substring(2), "");
        rest = rest.replace("公里全马", "").replace("公里半马", "");
        if (rest.matches(".*[\\p{IsHan}]{2,8}(?:半马|全马|马拉松).*")) return false;
        String year = String.valueOf(query.year());
        if (!YEAR.matcher(context).find() || YEAR.matcher(context).results().anyMatch(m -> !m.group().equals(year))) return false;
        if ("半马".equals(query.project()) ? !text.contains("半马") || text.contains("全马") : text.contains("半马")) return false;
        if (query.from() == null) return true;
        var dates = CALENDAR_DAY.matcher(text).results().map(m -> m.group()).toList();
        return !dates.isEmpty() && dates.stream().allMatch(value ->
                AthleteResultRouter.raceDay(value, query.from()).filter(query.from()::equals).isPresent());
    }

    private static String canonical(String text) {
        return text.replace("半程马拉松", "半马").replace("全程马拉松", "全马").replace(" ", "");
    }
}
