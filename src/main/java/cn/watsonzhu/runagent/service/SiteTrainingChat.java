package cn.watsonzhu.runagent.service;

import java.text.Normalizer;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.exception.InvalidRunningQueryException;
import cn.watsonzhu.runagent.exception.RunningDataUnavailableException;
import cn.watsonzhu.runagent.mcp.McpRunningStatistics;
import cn.watsonzhu.runagent.mcp.McpRunningStatistics.Snapshot;
import cn.watsonzhu.runagent.model.running.RunningSummary;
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
            "跑步(?:状态|情况|记录)?|跑量|跑了|跑过|跑多少|跑几次|配速|训练(?:状态|情况|量|记录)|跑得(?:怎么样|如何)");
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
        var period = PERIOD.matcher(text);
        if (subject.lookingAt()) period.region(subject.end(), text.length());
        if (!period.lookingAt() || (period.start() == 0 && !subject.region(period.end(), text.length()).lookingAt())
                || !STATISTICS.matcher(text).region(Math.max(subject.end(), period.end()), text.length()).find()) {
            return Optional.empty();
        }
        if (!enabled) return Optional.of("目前未开放站主跑步统计查询。");

        LocalDate end = LocalDate.now(clock.withZone(CHINA));
        RunningDateRange range;
        try {
            int days = period.group(1) != null ? Integer.parseInt(period.group(1)) : period.group(2) != null ? 30 : 7;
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
            return Optional.of(output.append("在这段时间内未查到跑步记录。").toString());
        }

        output.append(String.format(Locale.ROOT, "跑步 %d 次，共 %.2f 公里，移动时长 %s。", value.runCount(),
                value.totalDistanceKm(), movingTime(value.totalDurationSeconds())));
        Long pace = value.averagePaceSecondsPerKm();
        if (pace != null) {
            output.append("汇总平均配速 ").append(minutesAndSeconds(pace)).append("/公里。");
        }
        if (TREND.matcher(text).find()) {
            output.append(current.through() == null ? "\n\n快照日期未知，暂无法比较前一周期。"
                    : previousPeriod(range, current, ownerAuthorized));
        }
        return Optional.of(output.toString());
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
