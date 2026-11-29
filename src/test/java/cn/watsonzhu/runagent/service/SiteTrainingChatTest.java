package cn.watsonzhu.runagent.service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import cn.watsonzhu.runagent.exception.RunningDataUnavailableException;
import cn.watsonzhu.runagent.mcp.McpRunningStatistics;
import cn.watsonzhu.runagent.mcp.McpRunningStatistics.Snapshot;
import cn.watsonzhu.runagent.model.running.RunningSummary;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SiteTrainingChatTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-28T16:30:00Z"), ZoneOffset.UTC);
    private final McpRunningStatistics statistics = mock(McpRunningStatistics.class);
    private final SiteTrainingChat chat = new SiteTrainingChat(statistics, true, CLOCK);

    @Test
    void comparesTwoInclusivePeriodsUsingTheBeijingDate() {
        var latestRun = LocalDate.parse("2026-11-28");
        var recent = new RunningSummary(LocalDate.parse("2026-10-31"), LocalDate.parse("2026-11-29"), 3, 30, 10_800);
        var earlier = new RunningSummary(LocalDate.parse("2026-10-01"), LocalDate.parse("2026-10-30"), 2, 20, 7_200);
        when(statistics.publicSummary(recent.startDate(), recent.endDate())).thenReturn(new Snapshot<>(recent, latestRun));
        when(statistics.publicSummary(earlier.startDate(), earlier.endDate())).thenReturn(new Snapshot<>(earlier, latestRun));

        assertThat(chat.answer("请问最近一个月，站主跑得怎么样？", false)).hasValueSatisfying(text ->
                assertThat(text).contains("2026-10-31 至 2026-11-29", "最新活动日为 2026-11-28", "30.00 公里",
                        "3:00:00", "6:00/公里", "2026-10-01 至 2026-10-30", "+10.00 公里"));
        verify(statistics, never()).summary(any(), any());
    }

    @Test
    void aMissingPublicSnapshotDoesNotFallBackToPrivateStatistics() {
        when(statistics.publicSummary(any(), any())).thenThrow(new RunningDataUnavailableException("internal details"));

        assertThat(chat.answer("站主近7天跑了多少？", false)).hasValue("暂时无法读取站主的跑步统计，请稍后再试。");
        verify(statistics, never()).summary(any(), any());
    }

    @Test
    void rendersVerifiedAggregatesEvenWhenAnOlderSnapshotOmitsItsLatestActivityDate() {
        var recent = new RunningSummary(LocalDate.parse("2026-11-23"), LocalDate.parse("2026-11-29"), 1, 5, 1_800);
        when(statistics.publicSummary(recent.startDate(), recent.endDate())).thenReturn(new Snapshot<>(recent, null));

        assertThat(chat.answer("站主过去一周跑步状态如何？", false)).hasValueSatisfying(text ->
                assertThat(text).contains("快照最新活动日未知", "跑步 1 次，共 5.00 公里"));
        verify(statistics).publicSummary(recent.startDate(), recent.endDate());
        verifyNoMoreInteractions(statistics);
    }

    @Test
    void unrelatedPeopleAndOutOfRangePeriodsNeverReadTrainingData() {
        assertThat(chat.answer("站主说张水华近30天跑了多少？", false)).isEmpty();
        assertThat(chat.answer("站主近0天跑了多少？", false)).hasValue("请选择 1 至 366 天的统计区间。");
        assertThat(chat.answer("站主过去367天跑了多少？", false)).hasValue("请选择 1 至 366 天的统计区间。");
        assertThat(new SiteTrainingChat(statistics, false, CLOCK).answer("站主近7天跑了多少？", false))
                .hasValue("目前未开放站主跑步统计查询。");
        verifyNoInteractions(statistics);
    }
}
