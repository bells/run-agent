package cn.watsonzhu.runagent.service;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.conversation.ChatHistory;
import cn.watsonzhu.runagent.mcp.McpRunningStatistics.Snapshot;
import cn.watsonzhu.runagent.model.running.RunningSummary;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter.Period;

enum SiteTrainingComparison {
    YEAR(Period.YEAR_TO_DATE, "今年", "去年同期", "今年|本年", "去年(?:同期)?|上年(?:同期)?"),
    MONTH(Period.RECENT, "最近 30 天", "上个自然月", "(?:最近|过去|近)(?:一|1)?个?月|(?:最近|过去|近)30天", "上(?:一?个)?月"),
    THIS_MONTH(Period.THIS_MONTH, "本月至今", "上个自然月", "本月|这个月", "上(?:一?个)?月");

    private final Period currentPeriod;
    private final String currentLabel;
    private final String previousLabel;
    private final Pattern question;
    private final Pattern followUp;

    SiteTrainingComparison(Period period, String currentLabel, String previousLabel, String current, String previous) {
        this.currentPeriod = period;
        this.currentLabel = currentLabel;
        this.previousLabel = previousLabel;
        String owner = "(?:站主|站长|博主|(?i:Watson))(?:的)?";
        String when = "(?:" + current + ")(?:的)?";
        question = Pattern.compile("^(?:请问)?(?:" + owner + when + "|" + when + owner + ")"
                + "(?:已经|一共|总共)?(?:跑了多少次|跑了几次|跑量|里程|跑步次数|跑步状态|训练情况|跑步情况|跑了多少公里)"
                + "(?:是多少|多少|如何|怎么样|呢)?[?？。]?$");
        followUp = Pattern.compile("^(?:那(?:么)?)?(?:(?:和|跟|与)(?:" + previous + ")(?:相?比|对比)"
                + "|(?:对比|比一比|比较)(?:" + previous + "))(?:一下)?(?:呢|如何|怎么样)?[?？。]?$");
    }

    static Optional<SiteTrainingComparison> match(String message, List<ChatHistory.Entry> history) {
        String last = history.reversed().stream().filter(entry -> "user".equals(entry.role()))
                .map(ChatHistory.Entry::content).findFirst().orElse("").replaceAll("\\s+", "");
        for (var comparison : values()) {
            if (comparison.followUp.matcher(message.strip()).matches() && comparison.question.matcher(last).matches()) {
                return Optional.of(comparison);
            }
        }
        return Optional.empty();
    }

    Period currentPeriod() { return currentPeriod; }

    RunningDateRange previousRange(RunningDateRange current) {
        if (this == YEAR) return new RunningDateRange(current.start().minusYears(1), current.end().minusYears(1));
        var month = current.end().withDayOfMonth(1);
        return new RunningDateRange(month.minusMonths(1), month.minusDays(1));
    }

    String render(RunningDateRange firstRange, Optional<Snapshot<RunningSummary>> first,
                  RunningDateRange secondRange, Optional<Snapshot<RunningSummary>> second, boolean owner) {
        String content = "### 站主跑步对比（" + (owner ? "站主快照" : "公开快照") + "）\n\n"
                + row(currentLabel, firstRange, first) + "\n" + row(previousLabel, secondRange, second);
        if (first.isEmpty() || second.isEmpty()) return content;
        var current = first.orElseThrow();
        var previous = second.orElseThrow();
        if (current.through() == null || !current.through().equals(previous.through())) {
            return content + "\n\n两次读取的快照日期未知或不一致，暂不计算差值。";
        }
        int count = current.value().runCount() - previous.value().runCount();
        double km = current.value().totalDistanceKm() - previous.value().totalDistanceKm();
        content += String.format(Locale.ROOT, "\n\n%s比%s%s，%s。快照最新活动日为 %s。",
                currentLabel, previousLabel, count == 0 ? "次数持平" : (count > 0 ? "多 " : "少 ") + Math.abs(count) + " 次",
                Math.abs(km) < 0.005 ? "里程持平" : String.format(Locale.ROOT, "%s %.2f 公里", km > 0 ? "多" : "少", Math.abs(km)),
                current.through());
        if (!previous.value().endDate().isBefore(current.value().startDate())) content += "两个统计区间有重叠。";
        return content;
    }

    private static String row(String label, RunningDateRange range, Optional<Snapshot<RunningSummary>> snapshot) {
        String prefix = "- " + label + "（" + range.start() + " 至 " + range.end() + "）";
        return snapshot.map(item -> String.format(Locale.ROOT, "跑步 %d 次，共 %.2f 公里。",
                        item.value().runCount(), item.value().totalDistanceKm()))
                .map(prefix::concat).orElse(prefix + "暂时无法读取统计。");
    }
}
