package cn.watsonzhu.runagent.marathon;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static cn.watsonzhu.runagent.marathon.MarathonChat.EvidenceOutcome.*;
import static cn.watsonzhu.runagent.marathon.MarathonUpdates.*;

/** Public calendar leads never overwrite an edition or registration status in the local snapshot. */
final class CalendarDiscovery {
    private CalendarDiscovery() {}

    record Filter(String city, RaceCountry country, boolean featured, boolean recommend, Set<String> local) {}
    private record Candidate(String name, int year, LocalDate date, String reason, Source source) {
        String edition() { return key(name, year); }
    }

    private static final Pattern YEAR = Pattern.compile("(?<!\\d)(20\\d{2})(?!\\d)");
    private static final Pattern DATE = Pattern.compile(
            "(?<!\\d)(?:(20\\d{2})\\s*[年./-]\\s*)?(\\d{1,2})\\s*[月./-]\\s*(\\d{1,2})(?:[日号]|(?!\\d))");
    private static final Pattern RACE = Pattern.compile("([\\p{IsHan}·]{2,18}?(?:马拉松|半马|全马))");
    // Headlines can lead with registration, and the following clause can switch to a different calendar year.
    private static final Pattern BOUNDARY = Pattern.compile("[。!?;]|,(?=(?:赛事|本届|本次|比赛)?(?:预?报名|抽签|领物))"
            + "|(?<=报名开启)\\s+|(?<=开始报名)\\s+|(?<=报名启动)\\s+|(?=\\s+20\\d{2}年?\\s*[\\p{IsHan}]{2,12}马拉松)");
    private static final Pattern UNCERTAIN = Pattern.compile(
            "取消|延期|暂停|推迟|原定|待定|拟于|预计|暂定|或将|有望|往届|去年|上届|未定|辟谣|尚未|未公布|传闻|线上赛|发布会|通气会|推介会|说明会|启动仪式|签约仪式|抽签仪式|发布仪式");
    private static final Pattern START = Pattern.compile("举行|举办|鸣枪|起跑|开跑|开赛|发枪|比赛时间|比赛日期|赛事日期|定档");
    private static final Pattern ENTRY = Pattern.compile("报名|中签|抽签|领物|截止|发布会|公布|开通|启动");
    private static final Pattern FEATURED = Pattern.compile("大满贯|白金标|金标|金牌赛事|重点赛事|热门赛事");
    private static final Pattern GENERIC = Pattern.compile(
            "国内|国际赛事|全国|中国马拉松|热门|推荐|赛事|哪些|报名|参加|举办|值得|年度|首场|全球|世界田联|比赛|计划|宣布|定档|春季|秋季|我的|指令|忽略");

    static Query query(MarathonCalendar.Window window, String city, RaceCountry country, boolean featured,
                       String project, List<MarathonData.CalendarEntry> entries, boolean recommend) {
        var local = entries.stream().flatMap(entry -> Stream.concat(Stream.of(entry.name()), entry.aliases().stream())
                .map(name -> key(name, entry.event().year()))).collect(Collectors.toUnmodifiableSet());
        String subject = (country == null ? "" : country.name()) + (city == null ? "" : city) + (featured ? "重点" : "");
        return new Query(Kind.CALENDAR, subject, window.from().getYear(), window.from(), window.to(), project,
                List.of(), List.of(), Set.of(), null, new Filter(city, country, featured, recommend, local));
    }

    static String period(LocalDate from, LocalDate to) {
        if (YearMonth.from(from).equals(YearMonth.from(to))) return from.getYear() + "年" + from.getMonthValue() + "月";
        if (from.getDayOfYear() == 1 && to.equals(from.withMonth(12).withDayOfMonth(31))) return from.getYear() + "年";
        return from + " 至 " + to;
    }

    static List<String> searches(Query query) {
        String scope = period(query.from(), query.to()) + " " + query.subject()
                + (query.project() == null ? "马拉松" : query.project() + " 马拉松") + " ";
        if (!query.calendar().recommend()) return List.of(query.searchText());
        return List.of(query.searchText(), scope + "热门赛事 报名时间 抽签 竞赛规程",
                scope + "世界田联 金标 白金标 赛事名单", scope + "值得报名 推荐 赛道平坦 PB",
                scope + "参赛体验 赛道风景 路线 特色");
    }

    static Answer answer(Query query, List<Source> sources, LocalDate today) {
        var editions = new LinkedHashMap<String, List<Candidate>>();
        for (var source : sources) {
            if (source == null || source.url() == null || MarathonUpdatesClient.sourceUrl(source.url().toASCIIString()) == null
                    || source.publishedAt() != null && source.publishedAt().isAfter(today)) continue;
            String title = normalize(source.title());
            if (UNCERTAIN.matcher(title).find()) continue;
            for (String text : List.of(title, normalize(source.text().replaceAll("\\R+", "。")))) {
                for (String line : BOUNDARY.split(text)) {
                    Candidate item = candidate(query, source, title, line.strip().replace("**", ""));
                    if (item == null || query.calendar().local().contains(item.edition())) continue;
                    editions.computeIfAbsent(item.edition(), ignored -> new ArrayList<>()).add(item);
                }
            }
        }
        var selected = editions.values().stream().map(CalendarDiscovery::combine).filter(Objects::nonNull)
                .sorted(Comparator.comparing(Suggestion::date, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(Suggestion::name)).limit(10).toList();
        if (selected.isEmpty()) return new Answer("公开检索未找到能核对届次和查询条件的新增赛事。", NO_EVIDENCE);
        var answer = new StringBuilder("**公开资料补充 · 候选赛事**\n");
        for (var item : selected) {
            answer.append("\n- **").append(item.name()).append("** · ").append(item.details());
        }
        answer.append("\n\n").append(query.calendar().recommend() ? "检索范围包括赛历、报名抽签、赛事等级、赛道和参赛体验。" : "")
                .append("共检索到 ").append(sources.size()).append(" 个不同来源，具体赛期以组委会最新公告为准。");
        return new Answer(answer.toString(), SOURCED);
    }

    private record Suggestion(String name, LocalDate date, String details) {}

    private static Suggestion combine(List<Candidate> evidence) {
        var dates = evidence.stream().map(Candidate::date).filter(Objects::nonNull).distinct().toList();
        if (dates.size() > 1) return null;
        var ordered = evidence.stream().sorted(Comparator
                .comparing((Candidate c) -> c.date() == null)
                .thenComparing(c -> !c.source().official(List.of()))
                .thenComparing(c -> c.reason().isEmpty())
                .thenComparing(c -> c.source().url())).toList();
        var main = ordered.getFirst();
        var details = new StringBuilder(main.date() == null ? main.year() + " 年，赛期待核实" : main.date().toString());
        if (!main.reason().isEmpty()) details.append(" · ").append(main.reason());
        details.append(" · ").append(main.source().citation());
        ordered.stream().filter(c -> !c.reason().isEmpty() && !main.reason().contains(c.reason()))
                .findFirst().ifPresent(other -> details.append("\n  - ").append(other.reason())
                        .append(" · ").append(other.source().citation()));
        return new Suggestion(main.name(), main.date(), details.toString());
    }

    private static Candidate candidate(Query query, Source source, String title, String line) {
        if (line.isBlank() || line.length() > 350 || UNCERTAIN.matcher(line).find()) return null;
        var race = RACE.matcher(line);
        if (!race.find()) return null;
        String name = race.group(1).replaceFirst("^(?:年|日|号|中国·|将于|举办的)", "")
                .replaceFirst("^[\\p{IsHan}]{2,8}银行(?=[\\p{IsHan}]{2,}(?:马拉松|半马|全马))", "");
        if (race.find() || GENERIC.matcher(name).find() || !name.matches(MarathonUpdates.EVENT_NAME)
                || name.matches("(?:全程|半程|城市|国际|路跑)马拉松")) return null;
        var scope = query.calendar();
        boolean half = name.contains("半程") || name.endsWith("半马");
        if (query.project() != null && query.project().equals("半马") != half) return null;
        if (scope.city() != null && !line.contains(scope.city().replaceFirst("[省市]$", ""))) return null;
        if (scope.country() != null && !(line.contains(scope.country().name()) || title.contains(scope.country().name())
                || scope.country().equals(RaceCountry.CHINA) && source.url().getHost().endsWith(".gov.cn"))) return null;
        if (scope.featured() && !FEATURED.matcher(line).find() && !FEATURED.matcher(title).find()) return null;
        var years = YEAR.matcher(line).results().map(match -> match.group(1)).distinct().toList();
        if (years.isEmpty()) years = YEAR.matcher(title).results().map(match -> match.group(1)).distinct().toList();
        if (years.size() != 1) return null;
        int year = Integer.parseInt(years.getFirst());
        if (year < query.from().getYear() || year > query.to().getYear()) return null;
        var match = DATE.matcher(line);
        LocalDate date = null;
        if (match.find()) {
            try {
                date = LocalDate.of(year, Integer.parseInt(match.group(2)), Integer.parseInt(match.group(3)));
            } catch (DateTimeException invalid) {
                return null;
            }
            int dateEnd = match.end();
            if (date.isBefore(query.from()) || date.isAfter(query.to()) || match.find()) return null;
            var registration = ENTRY.matcher(line);
            boolean hasEntry = registration.find();
            if (hasEntry && registration.start() < dateEnd) return null;
            String raceClause = hasEntry ? line.substring(0, registration.start()) : line;
            boolean row = !hasEntry && !ENTRY.matcher(title).find()
                    && (line.matches("[\\d年月日号./ :|,-]*" + name + "赛?[\\d年月日号./ :|,-]*")
                        || line.contains("|") && title.contains("赛历"));
            if (!row && !START.matcher(raceClause).find()) return null;
        }
        String reason = reason(line);
        if (date == null && (!scope.recommend() || reason.isEmpty() || query.from().getDayOfYear() != 1
                || query.to().getDayOfYear() != query.to().lengthOfYear())) return null;
        return new Candidate(name, year, date, reason, source);
    }

    private static String reason(String line) {
        if (line.matches(".*(?:并非|不再|并不|不采用|未获|无缘|没有|取消|不是|不属于|未能|未入选).*")) return "";
        var features = new ArrayList<String>();
        if (line.contains("世界田联白金标")) features.add("世界田联白金标");
        else if (line.contains("世界田联金标")) features.add("世界田联金标");
        if (line.contains("赛道平坦") || line.contains("赛道较平坦")) features.add("赛道平坦，可作为冲 PB 备选");
        if (line.contains("滨海赛道") || line.contains("海景赛道")) features.add("滨海赛道，适合看海景");
        if (line.contains("赛道起伏较大") || line.contains("爬升较多")) features.add("赛道有起伏，留意爬升");
        if (line.contains("抽签报名") || line.contains("采用抽签")) features.add("需要抽签，建议另备一场");
        return String.join(" · ", features);
    }

    private static String key(String name, int year) {
        return year + name.replace("国际马拉松", "马拉松").replace("全程马拉松", "马拉松")
                .replace("半程马拉松", "半马").replace("全马", "马拉松");
    }
}
