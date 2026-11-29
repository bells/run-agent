package cn.watsonzhu.runagent.service;

import java.text.Normalizer;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.exception.InvalidRunningQueryException;
import cn.watsonzhu.runagent.exception.RunningDataUnavailableException;
import cn.watsonzhu.runagent.mcp.McpRunningStatistics;
import cn.watsonzhu.runagent.mcp.McpRunningStatistics.Snapshot;
import cn.watsonzhu.runagent.model.running.RunningSummary;
import cn.watsonzhu.runagent.model.running.RunningActivitySummary;
import cn.watsonzhu.runagent.model.running.DistanceType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class SiteTrainingChat {
    private static final ZoneId CHINA = ZoneId.of("Asia/Shanghai");
    private static final Pattern QUESTION_PREFIX = Pattern.compile("^(?:请问|想知道|想了解|帮我查(?:一下)?)\\s*");
    private static final Pattern SUBJECT = Pattern.compile("\\s*(?:[，,]\\s*)?(?:站主|博主|(?i:Watson))(?:的)?\\s*");
    private static final Pattern PERIOD = Pattern.compile(
            "(?:最近|过去|近|这)\\s*(?:([0-9]+)\\s*天|((?:一|1)?个?月)|(?:一|1)?个?(?:星期|周))");
    private static final Pattern STATISTICS = Pattern.compile(
            "跑步(?:状态|情况|记录)?|跑量|跑了|跑过|跑多少|跑几次|配速|训练(?:状态|情况|量|记录)|跑得(?:怎么样|如何)"
                    + "|长距离|最长|明细|路线|城市|去哪(?:里|儿).{0,4}跑");
    private static final Pattern BEST = Pattern.compile(
            "(?i)(全马|全程马拉松|半马|半程马拉松|10\\s*(?:k|公里)|5\\s*(?:k|公里))[^，。？！?!]{0,8}(?:\\bPB\\b|个人最佳|最好成绩)");
    private static final Pattern DETAIL = Pattern.compile("跑步记录|训练记录|最近.{0,6}(?:单次|几次)|长距离|最长|配速区间|明细|路线|城市|去哪(?:里|儿).{0,4}跑");
    private static final Pattern UNSCOPED_DETAIL = Pattern.compile(
            "(?:最近|近期|这段时间)?\\s*(?:的)?\\s*(?:" + DETAIL.pattern() + ")");
    private static final Pattern PLACE = Pattern.compile("路线|城市|去哪(?:里|儿).{0,4}跑");
    private static final Pattern TREND = Pattern.compile("状态|如何|怎么样|趋势|变化|对比|相比|情况");

    private final McpRunningStatistics statistics;
    private final boolean enabled;
    private final Clock clock;

    @Autowired
    public SiteTrainingChat(McpRunningStatistics statistics,
            @Value("${run-agent.private-training.enabled:false}") boolean enabled) {
        this(statistics, enabled, Clock.systemUTC());
    }

    SiteTrainingChat(McpRunningStatistics statistics, boolean enabled, Clock clock) {
        this.statistics = statistics;
        this.enabled = enabled;
        this.clock = clock;
    }

    public Optional<String> answer(String message, boolean ownerAuthorized) {
        String text = QUESTION_PREFIX.matcher(Normalizer.normalize(message, Normalizer.Form.NFKC).strip()).replaceFirst("");
        var subject = SUBJECT.matcher(text);
        boolean startsWithOwner = subject.lookingAt();
        if (startsWithOwner) {
            var best = BEST.matcher(text).region(subject.end(), text.length());
            if (best.lookingAt()) return Optional.of(personalBest(best.group(1), ownerAuthorized));
        }
        var period = PERIOD.matcher(text);
        if (startsWithOwner) period.region(subject.end(), text.length());
        boolean explicitPeriod = period.lookingAt();
        int ownerEnd;
        if (startsWithOwner) {
            ownerEnd = subject.end();
        } else if (explicitPeriod && subject.region(period.end(), text.length()).lookingAt()) {
            ownerEnd = subject.end();
        } else {
            return Optional.empty();
        }
        int afterDateAndOwner = explicitPeriod ? Math.max(ownerEnd, period.end()) : ownerEnd;
        if (!STATISTICS.matcher(text).region(afterDateAndOwner, text.length()).find()) return Optional.empty();
        if (!explicitPeriod && !UNSCOPED_DETAIL.matcher(text).region(ownerEnd, text.length()).lookingAt()) return Optional.empty();
        if (!enabled) return Optional.of("目前未开放站主跑步统计查询。");

        LocalDate end = LocalDate.now(clock.withZone(CHINA));
        RunningDateRange range;
        try {
            int days = !explicitPeriod ? 30 : period.group(1) != null ? Integer.parseInt(period.group(1))
                    : period.group(2) != null ? 30 : 7;
            range = new RunningDateRange(end.minusDays(days - 1L), end);
        } catch (NumberFormatException | InvalidRunningQueryException exception) {
            return Optional.of("请选择 1 至 366 天的统计区间。");
        }

        Snapshot<RunningSummary> current;
        try {
            current = summary(range.start(), range.end(), ownerAuthorized);
        } catch (RunningDataUnavailableException exception) {
            return Optional.of("暂时无法读取站主的跑步统计，请稍后再试。");
        }
        String scope = ownerAuthorized ? "站主快照" : "公开快照";
        var output = new StringBuilder("### 站主跑步统计\n\n")
                .append(range.start()).append(" 至 ").append(range.end()).append("（含首尾，").append(scope).append("）\n\n");
        if (current.through() == null) {
            output.append("快照最新活动日未知。\n\n");
        } else {
            output.append("快照最新活动日为 ").append(current.through()).append("。\n\n");
        }
        RunningSummary value = current.value();
        if (value.runCount() == 0) {
            output.append("在这段时间内未查到跑步记录。");
        } else {
                output.append(String.format(Locale.ROOT, "跑步 %d 次，共 %.2f 公里，移动时长 %s。", value.runCount(),
                    value.totalDistanceKm(), movingTime(value.totalDurationSeconds())));
            Long pace = value.averagePaceSecondsPerKm();
            if (pace != null) {
                output.append("汇总平均配速 ").append(minutesAndSeconds(pace)).append("/公里。");
            }
        }
        if (TREND.matcher(text).find()) {
            output.append(current.through() == null ? "\n\n快照日期未知，暂无法比较前一周期。"
                    : previousPeriod(range, current, ownerAuthorized));
        }
        if (DETAIL.matcher(text).find() && value.runCount() > 0) {
            if (ownerAuthorized) output.append(recentHighlights(range));
            else output.append("\n\n公开汇总目前不提供逐次记录、最长跑或单次配速区间。");
        }
        if (PLACE.matcher(text).find()) {
            output.append("\n\n当前快照未包含路线和城市。可在 [跑步之旅](https://run.watsonzhu.cn/journey) 查看已公开的地区统计。");
        }
        return Optional.of(output.toString());
    }

    private String recentHighlights(RunningDateRange range) {
        try {
            var runs = statistics.privateRecentRuns(range.start(), range.end(), 20);
            var longest = runs.stream().max(Comparator.comparingDouble(RunningActivitySummary::distanceKm));
            if (longest.isEmpty()) return "";
            var run = longest.orElseThrow();
            var result = new StringBuilder(String.format(Locale.ROOT,
                    "\n\n最近 %d 次记录中，最长一跑为 %.2f 公里，日期 %s。", runs.size(), run.distanceKm(), run.date()));
            var paces = runs.stream().map(RunningActivitySummary::averagePaceSecondsPerKm)
                    .filter(Objects::nonNull).filter(pace -> pace > 0).mapToInt(Integer::intValue).summaryStatistics();
            if (paces.getCount() > 0) {
                result.append("单次平均配速区间为 ").append(minutesAndSeconds(paces.getMin()))
                        .append(" 至 ").append(minutesAndSeconds(paces.getMax())).append("/公里。");
            }
            return result.toString();
        } catch (RunningDataUnavailableException exception) {
            return "\n\n最近活动明细暂不可用。";
        }
    }

    private String personalBest(String project, boolean ownerAuthorized) {
        if (!enabled) return "目前未开放站主跑步统计查询。";
        String name = project.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        var type = switch (name) {
            case "全马", "全程马拉松" -> DistanceType.MARATHON;
            case "半马", "半程马拉松" -> DistanceType.HALF_MARATHON;
            case "10k", "10公里" -> DistanceType.TEN_K;
            default -> DistanceType.FIVE_K;
        };
        try {
            var result = ownerAuthorized ? statistics.personalBest(type) : statistics.publicPersonalBest(type);
            var best = result.value();
            String scope = ownerAuthorized ? "站主快照" : "公开快照";
            if (best == null) return scope + "未查到站主 " + project + " 的匹配记录。";
            return String.format(Locale.ROOT, "站主 %s 近似个人最佳（%s）为 %s，活动日期 %s，记录距离 %.2f 公里。"
                    + "该成绩按整次活动计算，供参考。", project, scope, movingTime(best.durationSeconds()),
                    best.date(), best.activityDistanceKm());
        } catch (RunningDataUnavailableException exception) {
            return "暂时无法读取站主个人最佳，请稍后再试。";
        }
    }

    private String previousPeriod(RunningDateRange range, Snapshot<RunningSummary> current, boolean ownerAuthorized) {
        long days = range.end().toEpochDay() - range.start().toEpochDay() + 1;
        LocalDate end = range.start().minusDays(1);
        LocalDate start = range.start().minusDays(days);
        try {
            var previous = summary(start, end, ownerAuthorized);
            if (!Objects.equals(previous.through(), current.through()) || previous.value().runCount() == 0) {
                return "\n\n前一周期缺少可比记录。";
            }
            double deltaKm = current.value().totalDistanceKm() - previous.value().totalDistanceKm();
            return String.format(Locale.ROOT, "\n\n前一周期（%s 至 %s）记录了 %d 次、%.2f 公里。两期记录跑量之差为 %+.2f 公里。",
                    start, end, previous.value().runCount(), previous.value().totalDistanceKm(), deltaKm);
        } catch (RunningDataUnavailableException exception) {
            return "\n\n前一周期统计暂不可用。";
        }
    }

    private Snapshot<RunningSummary> summary(LocalDate start, LocalDate end, boolean ownerAuthorized) {
        return ownerAuthorized ? statistics.summary(start, end) : statistics.publicSummary(start, end);
    }

    private static String movingTime(long seconds) {
        return seconds < 3600 ? minutesAndSeconds(seconds)
                : seconds / 3600 + ":" + String.format(Locale.ROOT, "%02d:%02d", seconds / 60 % 60, seconds % 60);
    }

    private static String minutesAndSeconds(long seconds) {
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }
}
