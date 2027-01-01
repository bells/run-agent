package cn.watsonzhu.runagent.marathon;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import static cn.watsonzhu.runagent.marathon.RaceReport.Place;

/** A placing must be attributable to one clause in one report, including its division and time. */
final class RacePlacings {
    private RacePlacings() {}

    enum Division { OVERALL, INTERNATIONAL, DOMESTIC }

    record Slot(String group, Division division, Place place) {}
    record Row(Slot slot, String name, String details, String time, String overall, String timing) {
        String line() {
            String rank = switch (slot.place()) {
                case FIRST -> "第一名";
                case SECOND -> "第二名";
                case THIRD -> "第三名";
            };
            String prefix = switch (slot.division()) {
                case OVERALL -> "总榜";
                case INTERNATIONAL -> "国际组" + slot.group();
                case DOMESTIC -> "国内" + slot.group();
            };
            return prefix + rank + "：" + name + details + "，" + time + timing
                    + (overall == null ? "" : "（总第 " + overall + " 名）");
        }
    }

    private static final String COUNTRY = "[\\p{IsHan}]{2,10}";
    private static final String LATIN = "[\\p{IsLatin}][-\\p{IsLatin}.'’]{0,30}(?: [\\p{IsLatin}][-\\p{IsLatin}.'’]{0,30}){0,5}";
    private static final Pattern PERSON = Pattern.compile("(?:(?:来自)?(" + COUNTRY + ")(?:的|籍)?(?:选手|运动员|跑者)|来自("
            + COUNTRY + ")的)?\\s*([\\p{IsHan}]{2,5}(?:·[\\p{IsHan}]{1,8}){0,3}|" + LATIN + ")(?:\\s*\\((" + LATIN + ")\\))?");
    private static final Pattern SWEEP = Pattern.compile("前三名?均(?:归属|为|来自)(" + COUNTRY + "?)(?:选手|运动员|跑者)?");
    private static final Pattern GROUP = Pattern.compile("男子|女子");
    private static final Pattern OVERALL = Pattern.compile("[, ]*[(]?(?:总(?:排名|名次|榜)?|全场)第?([1-9][0-9]{0,3})名?[)]?$");
    static final String RANK = "冠军|夺冠|桂冠|亚军|季军|第[一二三123](?![0-9十百千万])名?";
    private static final Pattern LEADING = Pattern.compile("^(" + RANK + ")(?:为|是|由)?[ :]*(.+)$");
    private static final Pattern TRAILING = Pattern.compile(
            "^(?:的成绩)?(?:冲线)?(?:夺得|获得|摘得|拿下|收获|位列|获|列|居)?(" + RANK + ")(?:$|[ ,])");
    private static final Pattern PAIR = Pattern.compile("(.{2,70}?)(?:和|与|、)(.{2,70}?)分别以(" + RaceReport.TIME
            + ")(?:和|与|、)(" + RaceReport.TIME + ")(?:的成绩)?(?:收获|获得|夺得|分获|获)(?:亚军和季军|亚军、季军|第二名和第三名)");
    private static final Pattern CLOCK = Pattern.compile("([0-9]{1,2})(?::|小?时)([0-9]{1,2})(?::|分)([0-9]{1,2})秒?");

    static List<Row> parse(String sentence, Division division, Row previous) {
        var rows = new ArrayList<Row>();
        var groups = GROUP.matcher(sentence);
        if (!groups.find()) return rows;
        int start = 0;
        String group = groups.group();
        // Search excerpts can repeat the winner before continuing the previous group's results.
        String prefix = sentence.substring(0, groups.start());
        if (previous != null && previous.slot().place() == Place.FIRST && !group.equals(previous.slot().group())) {
            int repeated = prefix.indexOf(previous.name() + " ");
            if (repeated >= 0 && prefix.contains("第二名")) {
                parseGroup(rows, previous.slot().group(), division, prefix.substring(repeated + previous.name().length()));
                start = groups.start();
            }
        }
        while (groups.find()) {
            if (group.equals(groups.group())) continue;
            parseGroup(rows, group, division, sentence.substring(start, groups.start()));
            start = groups.start();
            group = groups.group();
        }
        parseGroup(rows, group, division, sentence.substring(start));
        return rows;
    }

    private static void parseGroup(List<Row> rows, String group, Division division, String text) {
        String country = null;
        String section = text.replaceFirst("^.*?出炉\\s*(?=(?:男子|女子))", "")
                .replaceAll("(?:男子|女子)(?:全场|组|全程|半程)?(?:方面)?", "")
                .replaceAll(",\\s*(?=成绩|用时|总排名|总第|全场第|夺得|获得|[0-9]{1,2}[:小时])", "");
        for (String clause : section.split("[,;。]")) {
            String part = clause.strip().replaceFirst("^[: ]+", "");
            var sweep = SWEEP.matcher(part);
            if (sweep.matches() && RaceCountry.clarification(sweep.group(1)) != null) country = sweep.group(1);
            part = part.replaceAll("(?<=[0-9时分]) +(?=[0-9小时分秒])", "");
            if (!RaceReport.TIME.matcher(part).find()) continue;
            var pair = PAIR.matcher(part);
            if (pair.matches()) {
                add(rows, group, division, Place.SECOND, pair.group(1), country, pair.group(3), null, "");
                add(rows, group, division, Place.THIRD, pair.group(2), country, pair.group(4), null, "");
                continue;
            }
            String overall = null;
            var total = OVERALL.matcher(part);
            if (division != Division.OVERALL && total.find()) {
                overall = total.group(1);
                part = part.substring(0, total.start());
            }
            var time = RaceReport.TIME.matcher(part);
            if (!time.find()) continue;
            String before = part.substring(0, time.start()).strip().replaceFirst("(?:以|(?:成绩|用时)(?:为|是|:)?)$", "").strip();
            String after = part.substring(time.end()).strip().replaceFirst("^冲线 +", "冲线");
            String timing = after.startsWith("(净成绩)") ? "（净成绩）" : after.startsWith("(枪声成绩)") ? "（枪声成绩）" : "";
            if (!timing.isEmpty()) after = after.substring(timing.length()).strip();
            before = before.replaceFirst("^(?:被(?:大家)?称(?:为|作)“[^”]{1,16}”的(?:选手)?|(?:19|20)[0-9]{2}年转型(?:为)?职业马拉松选手的)", "");
            String value = time.group();
            if (time.find()) continue;
            var leading = LEADING.matcher(before);
            var trailing = TRAILING.matcher(after);
            if (leading.matches() && after.isBlank()) {
                add(rows, group, division, place(leading.group(1)), leading.group(2), country, value, overall, timing);
            } else if (trailing.find()) {
                add(rows, group, division, place(trailing.group(1)), before, country, value, overall, timing);
            }
        }
    }

    static Place place(String token) {
        return switch (token) {
            case "亚军", "第二", "第二名", "第2", "第2名" -> Place.SECOND;
            case "季军", "第三", "第三名", "第3", "第3名" -> Place.THIRD;
            case "冠军", "夺冠", "桂冠", "第一", "第一名", "第1", "第1名" -> Place.FIRST;
            default -> throw new IllegalArgumentException("Unknown podium rank");
        };
    }

    private static void add(List<Row> rows, String group, Division division, Place place, String person,
                            String sharedCountry, String value, String overall, String timing) {
        var row = checked(new Slot(group, division, place), person, sharedCountry, value, overall, timing);
        if (row != null) rows.add(row);
    }

    static Row checked(Slot slot, String person, String sharedCountry, String value, String overall, String timing) {
        var runner = PERSON.matcher(person.strip());
        var clock = CLOCK.matcher(value);
        if (!runner.matches() || !clock.matches()) return null;
        int minutes = Integer.parseInt(clock.group(2));
        int seconds = Integer.parseInt(clock.group(3));
        if (minutes > 59 || seconds > 59) return null;
        String time = String.format(Locale.ROOT, "%d:%02d:%02d", Integer.parseInt(clock.group(1)), minutes, seconds);
        String country = runner.group(1) != null ? runner.group(1) : runner.group(2);
        if (country == null) country = sharedCountry;
        String name = runner.group(3);
        if (name.matches(".*(?:成绩|选手|冠军|亚军|季军|排名|第一|第二|第三|来自|分别|冲线|获得|夺得|国内|总榜).*")) return null;
        var details = new ArrayList<String>();
        if (country != null) {
            if (RaceCountry.clarification(country) == null) return null;
            details.add(country);
        }
        if (runner.group(4) != null) {
            details.add(name);
            name = runner.group(4);
        }
        String extra = details.isEmpty() ? "" : "（" + String.join("，", details) + "）";
        return new Row(slot, name, extra, time, overall, timing);
    }
}
