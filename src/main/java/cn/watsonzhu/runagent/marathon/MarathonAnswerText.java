package cn.watsonzhu.runagent.marathon;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.stream.Collectors;

import cn.watsonzhu.runagent.evidence.RunningEvidenceService.Weather;

import static cn.watsonzhu.runagent.marathon.MarathonData.*;
import static cn.watsonzhu.runagent.marathon.MarathonService.AthleteResult;
import static cn.watsonzhu.runagent.marathon.MarathonService.PodiumResult;

final class MarathonAnswerText {
    private MarathonAnswerText() {}

    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    // The calendar is synced once a day. Three days without a new snapshot is no longer a fresh calendar.
    private static final long STALE_AFTER_DAYS = 3;

    static String calendarList(MarathonCalendar.Window window, CalendarResult calendar, String distance,
                               RaceCountry country, Instant now, boolean recommend, MarathonUpdates.Answer supplement) {
        var entries = calendar.events();
        String heading = "**" + CalendarDiscovery.period(window.from(), window.to()) + (country == null ? "" : " · " + country.name())
                + (recommend ? " · 报名选赛" : " · 赛事日历") + "**";
        String local = calendar(calendar, entries, distance, now,
                supplement == null ? "本地赛历暂无该时段的匹配记录。" : "");
        var sections = new ArrayList<String>();
        sections.add(heading);
        boolean leads = supplement != null && supplement.outcome() == MarathonChat.EvidenceOutcome.SOURCED;
        if (leads && recommend) sections.add(supplement.content());
        if (!entries.isEmpty() && recommend) {
            long closed = entries.stream().filter(entry -> entry.daysUntilRegistrationDeadline() != null
                    && entry.daysUntilRegistrationDeadline() < 0).count();
            sections.add("**本地赛历**" + (closed == 0 ? "" : " · " + closed + " 场已截止报名，仅供参考"));
        }
        if (!local.isBlank()) sections.add(local);
        if (supplement != null && !(leads && recommend)) sections.add(supplement.content());
        if (recommend && (!entries.isEmpty() || leads)) {
            sections.add("报名之前，请先核对组委会的报名窗口、抽签和资格要求。已公布赛期的比赛也可能已经截止报名。");
        }
        return String.join("\n\n", sections);
    }

    static String calendar(CalendarResult calendar, List<CalendarEntry> events, String project, Instant now) {
        return calendar(calendar, events, project, now, "在现有赛历和未来三个月的查询范围内没有匹配的赛事。");
    }

    private static String calendar(CalendarResult calendar, List<CalendarEntry> events, String project, Instant now,
                           String emptyMessage) {
        // A rejected or unavailable request says nothing about the calendar, so it gets no coverage or age notes.
        if (calendar.status() == Status.INVALID) return "赛事查询条件有误。请使用有效的月份、地点及全马或半马项目。";
        if (calendar.status() == Status.UNAVAILABLE) return "赛事日历暂不可用。";
        StringBuilder answer = new StringBuilder();
        if (calendar.status() == Status.AMBIGUOUS) {
            answer.append("请指定一个赛事。候选赛事有：")
                    .append(events.stream().map(CalendarEntry::name).distinct().collect(Collectors.joining("、")))
                    .append("。");
        } else {
            if (events.isEmpty()) answer.append(emptyMessage);
            if (events.size() > 1) answer.append("共 ").append(events.size()).append(" 场赛事，按比赛日期排列。\n");
            for (var entry : events) appendEvent(answer, entry, project);
        }
        var notes = new ArrayList<String>();
        if (calendar.status() == Status.PARTIAL) {
            notes.add(calendar.coverageThrough() == null ? "赛历只覆盖部分查询时段，后续可能还有赛事。"
                    : "赛历目前覆盖至 " + calendar.coverageThrough() + "，之后时段的赛事可能尚未收录。");
        } else if (calendar.coverageThrough() != null) {
            notes.add("赛历覆盖至 " + calendar.coverageThrough() + "。");
        }
        if (calendar.updatedAt() != null) {
            LocalDate published = LocalDate.ofInstant(calendar.updatedAt(), BEIJING);
            long age = ChronoUnit.DAYS.between(published, LocalDate.ofInstant(now, BEIJING));
            notes.add("数据更新于 " + published + "。");
            if (stale(calendar, now)) {
                notes.add("赛历已 " + age + " 天未更新，比赛日期和报名信息请以赛事官网为准。");
            }
        }
        // In Markdown a paragraph that follows a list without a blank line belongs to the last item.
        if (!notes.isEmpty()) answer.append("\n\n").append(String.join("", notes));
        return answer.toString().strip();
    }

    static boolean stale(CalendarResult calendar, Instant now) {
        return calendar.updatedAt() == null || ChronoUnit.DAYS.between(LocalDate.ofInstant(calendar.updatedAt(), BEIJING),
                LocalDate.ofInstant(now, BEIJING)) >= STALE_AFTER_DAYS;
    }

    private static void appendEvent(StringBuilder answer, CalendarEntry entry, String project) {
        Event event = entry.event();
        ZoneId zone = ZoneId.of(event.timezone());
        answer.append("\n- **").append(event.year()).append(' ').append(entry.name()).append("**");
        // 千岛湖马拉松 is held in 杭州, so the city is named only when the race name does not carry it.
        if (!plain(entry.name()).contains(plain(event.city()))) answer.append("（").append(event.city()).append("）");
        answer.append("：").append(entry.daysUntilRace() == 0 ? "比赛日就是今天" : "还有 " + entry.daysUntilRace() + " 天")
                .append("，").append(event.raceDate()).append("（")
                .append(event.raceDate().getDayOfWeek().getDisplayName(TextStyle.SHORT, Locale.CHINA)).append("）")
                .append(" · ").append(event.status() == EventStatus.PLANNED ? "待官方确认" : "已确认");
        var schedule = new ArrayList<String>();
        for (var distance : event.distances()) {
            if (project != null && !distance.name().equals(project)) continue;
            var start = event.startTimes().get(distance);
            // Start times are local to the race. That needs saying only where the clock differs from Beijing.
            boolean abroad = zone.getRules().getOffset(event.raceDate().atTime(12, 0).toInstant(ZoneOffset.UTC))
                    != BEIJING.getRules().getOffset(event.raceDate().atTime(12, 0).toInstant(ZoneOffset.UTC));
            schedule.add(distanceName(distance) + (start == null ? " 开跑时间待公布"
                    : " " + start + " 开跑" + (abroad ? "（当地时间）" : "")));
        }
        schedule.add(registration(entry));
        answer.append("\n  - ").append(String.join(" · ", schedule));
        answer.append("\n  - 来源：[").append(linkText(event.source().organization())).append("](")
                .append(linkTarget(event.source().url())).append(")，")
                .append(LocalDate.ofInstant(event.source().verifiedAt(), BEIJING)).append(" 核验");
    }

    private static String registration(CalendarEntry entry) {
        var deadline = entry.event().regDeadline();
        if (deadline == null) return "报名截止时间未核验";
        long days = entry.daysUntilRegistrationDeadline();
        return days < 0 ? "报名已于 " + deadline + " 截止" : days == 0 ? "报名今天截止"
                : "报名 " + deadline + " 截止（还有 " + days + " 天）";
    }

    private static String plain(String text) {
        return java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private static String linkText(String text) {
        return text.replace("[", "\\[").replace("]", "\\]");
    }

    private static String linkTarget(String url) {
        return url.replace("(", "%28").replace(")", "%29").replace(" ", "%20");
    }

    static String podium(PodiumResult result) {
        return podium(result, null, null);
    }

    static String podium(PodiumResult result, RaceCountry country, String category) {
        var answer = new StringBuilder();
        if (result.selectedYear() != null) answer.append(result.selectedYear()).append(" 届 ");
        if (result.eventName() != null) answer.append(result.eventName()).append(" ");
        if (country != null) {
            if (result.podium() != null) answer.append(distanceName(result.podium().distance())).append(" · ");
            answer.append(country.name()).append("籍");
            if (category != null) answer.append("Women".equals(category) ? "女子" : "男子");
            answer.append("选手成绩");
            if (result.podium() == null) answer.append("，");
        }
        if (result.podium() != null) {
            appendPodium(answer, result, country);
        } else {
            // A result missing after the race day reads differently from one for a race not held yet, and a race
            // still ahead is best answered with its date, because the question may assume it already happened.
            String day = result.raceDate() == null ? "" : "比赛日（" + monthDay(result.raceDate()) + "）";
            String passed = day.isEmpty() ? "" : result.raceDayToday() ? "今天是" + day + "，" : day + "已过，";
            answer.append(switch (result.status()) {
                case AMBIGUOUS -> "请确认要查的赛事。候选赛事有：" + String.join("、", result.candidates()) + "。";
                case INVALID -> "成绩查询条件有误。请核对赛事、届次及项目。";
                case NOT_STARTED -> day.isEmpty() ? "尚未开赛，暂未产生正式成绩。" : day + "尚未开赛，暂未产生正式成绩。";
                case NOT_CACHED -> passed + "本地成绩未收录此届次或组别的已核验官方榜单。";
                case PENDING -> passed + "已核验官方成绩暂未收录。";
                case UNAVAILABLE -> passed + "暂未取得足够的官方成绩证据。";
                default -> "暂无匹配的赛事届次或官方榜单。";
            });
        }
        if (result.unverifiedLaterYear() != null) {
            answer.append("\n").append(result.unverifiedLaterYear()).append(" 届已有赛程，完赛状态仍待核验。");
        }
        return answer.toString().strip();
    }

    private static String monthDay(LocalDate date) {
        return date.getMonthValue() + " 月 " + date.getDayOfMonth() + " 日";
    }

    private static void appendPodium(StringBuilder answer, PodiumResult result, RaceCountry country) {
        Podium podium = result.podium();
        if (country == null) answer.append(distanceName(podium.distance())).append("官方领奖台");
        answer.append("（").append(podium.raceDate()).append("）");
        boolean filtered = false;
        for (var group : podium.groups()) {
            boolean overall = country != null && group.subCategory() == SubCategory.OVERALL;
            filtered |= overall;
            answer.append("\n\n");
            if (overall) answer.append(group.category() == Category.WOMEN ? "女子组" : "男子组");
            else answer.append(groupName(group.category(), group.subCategory()));
            if (country == null) cite(answer, group.source());
            else answer.append(" · [").append(linkText(group.source().organization())).append("](")
                    .append(linkTarget(group.source().url())).append(")");
            for (var rank : group.results()) {
                answer.append(overall ? "\n- 总榜第 " : "\n- 第 ").append(rank.rank()).append(" 名 ").append(rank.athleteName())
                        .append(" ").append(rank.finishTime());
                if (country == null && rank.nationality() != null) answer.append(" · ").append(rank.nationality());
                if (Boolean.TRUE.equals(rank.isCourseRecord())) answer.append(" · 赛道纪录");
            }
            for (var row : group.otherFinishers()) {
                answer.append("\n- 总榜第 ").append(row.rank()).append(" 名 ").append(row.athleteName())
                        .append(" ").append(row.finishTime());
            }
            for (var withdrawal : group.withdrawals()) {
                answer.append("\n- 官方已撤回 ").append(withdrawal.athleteName()).append(" 的该分榜成绩");
                cite(answer, withdrawal.source());
            }
        }
        if (podium.highlights() != null && podium.groups().stream().allMatch(group -> group.withdrawals().isEmpty())) {
            answer.append("\n").append(podium.highlights());
        }
        if (filtered) answer.append("\n\n按国籍从总榜筛选，每组最多列出 3 人。未核验独立分榜的名次。");
        if (podium.groups().stream().allMatch(group -> group.results().isEmpty() && group.otherFinishers().isEmpty())) {
            answer.append("\n当前无有效领奖台成绩。");
        }
        if (!filtered && result.status() == Status.PARTIAL) answer.append("\n\n官方已核验结果只覆盖部分前三名。");
        if (country == null && podium.groups().stream().noneMatch(group -> group.subCategory() == SubCategory.DOMESTIC)) {
            answer.append("\n\n当前无可核验的中国籍分榜。");
        }
    }

    static String athlete(List<AthleteResult> results) {
        return athlete(results, "最近两年");
    }

    static String athlete(List<AthleteResult> results, String period) {
        if (results.isEmpty()) {
            return "现有数据未找到该姓名的已核验领奖台成绩。请核对选手姓名或提供官方榜单姓名。"
                    + "\n覆盖范围为本地已核验的最近两年全马、半马榜单。";
        }
        var nationalities = results.stream().map(row -> row.result().nationality()).filter(Objects::nonNull)
                .collect(Collectors.toCollection(() -> new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER)));
        if (nationalities.size() > 1) {
            return "这个姓名在官方榜单中对应多个国籍记录。请在姓名后用括号补充国籍。候选："
                    + String.join("、", nationalities) + "。";
        }
        var answer = new StringBuilder("已核验的领奖台成绩（").append(period).append("）");
        for (var row : results) {
            answer.append("\n- ").append(row.year()).append(" 届 ").append(row.eventName()).append(" · ")
                    .append(distanceName(row.distance())).append(" · ").append(groupName(row.category(), row.subCategory()))
                    .append(" · ").append(row.result().athleteName()).append(" · 第 ").append(row.result().rank())
                    .append(" 名 · ").append(row.result().finishTime());
            cite(answer, row.source());
        }
        return answer.append("\n覆盖范围为").append(period).append("本地已核验的全马、半马榜单。").toString();
    }

    static String weather(Weather forecast) {
        if (forecast == null) return "暂未取得所问时段的天气预报。";
        return switch (forecast.status()) {
            case READY -> {
                if (!forecast.dailyForecasts().isEmpty()) {
                    var days = new StringBuilder(forecast.city()).append("逐日预报（").append(forecast.timezone()).append("）");
                    for (var day : forecast.dailyForecasts()) {
                        days.append("\n- ").append(day.date());
                        if (!day.hasMeasurements()) days.append(" · 暂无预报数据");
                        appendWeather(days, "最低气温", day.minTemperatureC(), " °C");
                        appendWeather(days, "最高气温", day.maxTemperatureC(), " °C");
                        appendWeather(days, "最高降水概率", day.maxPrecipitationProbability(), "%");
                        appendWeather(days, "最大风速", day.maxWindKph(), " km/h");
                    }
                    yield days.toString();
                }
                var answer = new StringBuilder(forecast.city()).append(" ").append(forecast.validAt())
                        .append("（").append(forecast.timezone()).append("）天气预报");
                appendWeather(answer, "气温", forecast.temperatureC(), " °C");
                appendWeather(answer, "体感", forecast.apparentTemperatureC(), " °C");
                appendWeather(answer, "降水概率", forecast.precipitationProbability(), "%");
                appendWeather(answer, "风速", forecast.windKph(), " km/h");
                appendWeather(answer, "欧洲 AQI", forecast.europeanAqi(), "");
                yield answer.toString();
            }
            case NO_MATCH -> "天气服务未提供所问地点或时段的有效预报。";
            default -> "暂未取得所问时段的天气预报。";
        };
    }

    private static void appendWeather(StringBuilder answer, String label, Number value, String unit) {
        if (value != null) answer.append(" · ").append(label).append(" ").append(value).append(unit);
    }

    private static void cite(StringBuilder answer, Source source) {
        answer.append(" · 来源 ").append(source.organization()).append("（核验于 ").append(source.verifiedAt())
                .append("） ").append(source.url());
    }

    private static String distanceName(Distance distance) {
        return distance == Distance.HALF_MARATHON ? "半马" : "全马";
    }

    private static String groupName(Category category, SubCategory subCategory) {
        return (category == Category.WOMEN ? "女子" : "男子") + (subCategory == SubCategory.OVERALL ? "总榜" : "中国籍分榜");
    }
}
