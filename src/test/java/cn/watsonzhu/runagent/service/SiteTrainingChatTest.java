package cn.watsonzhu.runagent.service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import cn.watsonzhu.runagent.agent.RunAgentService;
import cn.watsonzhu.runagent.controller.PrivateChatController;
import cn.watsonzhu.runagent.exception.RunningDataUnavailableException;
import cn.watsonzhu.runagent.mcp.McpRunningStatistics;
import cn.watsonzhu.runagent.mcp.McpRunningStatistics.Snapshot;
import cn.watsonzhu.runagent.model.running.RunningSummary;
import cn.watsonzhu.runagent.model.running.PublicActivityProfile;
import cn.watsonzhu.runagent.model.running.RunningActivitySummary;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.web.reactive.server.WebTestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SiteTrainingChatTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-28T16:30:00Z"), ZoneOffset.UTC);
    private final McpRunningStatistics statistics = mock(McpRunningStatistics.class);
    private final SiteTrainingChat chat = new SiteTrainingChat(statistics, true, CLOCK);

    @Test
    void lowRecentVolumeShowsPublicHighlightsAndComparisonWithoutGuessingTheReason() {
        LocalDate end = LocalDate.parse("2026-11-29");
        var last = end.minusDays(10);
        var recent = new RunningSummary(end.minusDays(29), end, 2, 21, 7560);
        var prior = new RunningSummary(end.minusDays(59), end.minusDays(30), 8, 70, 25200);
        var city = new PublicActivityProfile.Location("CITY", "云河市", "青溪省", 2, 21);
        var profile = new PublicActivityProfile(10.5, 15, 330, 390, 2, List.of(city));
        when(statistics.publicSummary(recent.startDate(), end)).thenReturn(new Snapshot<>(recent, last, profile));
        when(statistics.publicSummary(prior.startDate(), prior.endDate())).thenReturn(new Snapshot<>(prior, last));
        assertThat(chat.answer("站主最近一个月跑量多少？", false)).hasValueSatisfying(text ->
                assertThat(text).contains("云河市", "最长一跑 15.00", "5:30 至 6:30", "前一周期", "跑量减少")
                        .doesNotContain("休整期", "受伤"));
        assertThat(chat.answer("最近去哪里跑步了？", true)).hasValueSatisfying(text ->
                assertThat(text).contains("公开快照", "云河市"));
        verify(statistics, never()).summary(any(), any());
    }

    @Test
    void onlyTheOwnerCanUseFirstPersonForPrivateRecords() {
        LocalDate end = LocalDate.parse("2026-11-29");
        var recent = new RunningSummary(end.minusDays(29), end, 12, 90, 32400);
        when(statistics.summary(recent.startDate(), end)).thenReturn(new Snapshot<>(recent, end));
        assertThat(chat.answer("我最近一个月跑量多少？", false)).isEmpty();
        assertThat(chat.answer("我最近一个月跑量多少？", true)).hasValueSatisfying(text ->
                assertThat(text).contains("站主快照", "90.00 公里"));
        verify(statistics).summary(recent.startDate(), end);
    }

    @Test
    void comparesTwoInclusivePeriodsUsingTheBeijingDate() {
        var latestRun = LocalDate.parse("2026-11-28");
        var recent = new RunningSummary(LocalDate.parse("2026-10-31"), LocalDate.parse("2026-11-29"), 3, 30, 10_800);
        var earlier = new RunningSummary(LocalDate.parse("2026-10-01"), LocalDate.parse("2026-10-30"), 2, 20, 7_200);
        var profile = new PublicActivityProfile(8, 15, 330, 390, 0, List.of());
        when(statistics.publicSummary(recent.startDate(), recent.endDate()))
                .thenReturn(new Snapshot<>(recent, latestRun, profile));
        when(statistics.publicSummary(earlier.startDate(), earlier.endDate())).thenReturn(new Snapshot<>(earlier, latestRun));

        assertThat(chat.answer("请问最近一个月，站主跑得怎么样？", false)).hasValueSatisfying(text ->
                assertThat(text).contains("2026-10-31 至 2026-11-29", "最新活动日为 2026-11-28", "30.00 公里",
                        "3:00:00", "6:00/公里", "2026-10-01 至 2026-10-30", "+10.00 公里", "跑量增加 50.0%", "主要来自跑步次数",
                        "每次约 10.00 公里", "中位数 8.00 公里", "最长一跑 15.00 公里", "5:30 至 6:30/公里"));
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
    void recentRunHighlightsUsePrivateDetailsOnlyForTheAuthorizedOwner() {
        var end = LocalDate.parse("2026-11-29");
        var start = end.minusDays(29);
        var summary = new RunningSummary(start, end, 2, 25, 9_000);
        when(statistics.publicSummary(start, end)).thenReturn(new Snapshot<>(summary, end));
        when(statistics.summary(start, end)).thenReturn(new Snapshot<>(summary, end));
        when(statistics.privateRecentRuns(start, end, 20)).thenReturn(List.of(
                new RunningActivitySummary(1, end, 20, 7_200, 360),
                new RunningActivitySummary(2, end.minusDays(1), 5, 1_500, 300)));

        String question = "站主最近一个月的长距离和配速区间？";
        assertThat(chat.answer(question, false)).hasValueSatisfying(text ->
                assertThat(text).contains("公开汇总").doesNotContain("20.00 公里"));
        verify(statistics, never()).privateRecentRuns(any(), any(), anyInt());
        assertThat(chat.answer(question, true)).hasValueSatisfying(text ->
                assertThat(text).contains("20.00 公里", "5:00 至 6:00/公里"));
        verify(statistics).privateRecentRuns(start, end, 20);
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

    @ParameterizedTest
    @CsvSource({
            "站主今年跑了多少次？,2026-12-03T02:00:00Z,2026-01-01,2026-12-03",
            "本年站主跑步次数是多少？,2026-12-31T16:30:00Z,2027-01-01,2027-01-01",
            "站主今年跑了多少次？,2024-12-31T02:00:00Z,2024-01-01,2024-12-31"
    })
    void answersVisitorYearToDateFromPublicStatistics(String question, Instant now, LocalDate start, LocalDate end) {
        var summary = new RunningSummary(start, end, 3, 15, 5_400);
        when(statistics.publicSummary(start, end)).thenReturn(new Snapshot<>(summary, end));
        var agent = mock(RunAgentService.class);
        var training = new SiteTrainingChat(statistics, true, Clock.fixed(now, ZoneOffset.UTC));
        var controller = new PrivateChatController(agent, "a".repeat(48), null, true, 10, Optional.empty(), training);

        WebTestClient.bindToController(controller).build().post().uri("/api/v1/chat")
                .bodyValue(Map.of("message", question))
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.content").value(String.class, answer -> assertThat(answer)
                        .contains(start + " 至 " + end, "公开快照", "跑步 3 次"));
        verifyNoInteractions(agent);
    }
}
