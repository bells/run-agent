package cn.watsonzhu.runagent.service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import cn.watsonzhu.runagent.conversation.ChatHistory.Entry;
import cn.watsonzhu.runagent.exception.RunningDataUnavailableException;
import cn.watsonzhu.runagent.mcp.McpRunningStatistics;
import cn.watsonzhu.runagent.mcp.McpRunningStatistics.Snapshot;
import cn.watsonzhu.runagent.model.running.RunningSummary;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SiteTrainingComparisonTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2024-02-28T16:15:00Z"), ZoneOffset.UTC);
    private static final LocalDate TODAY = LocalDate.parse("2024-02-29");
    private final McpRunningStatistics statistics = mock(McpRunningStatistics.class);
    private final SiteTrainingChat training = new SiteTrainingChat(statistics, true, CLOCK);

    @Test
    void comparesYearToDateWithLastYearsMatchingDatesAndIgnoresAssistantClaims() {
        var current = new RunningSummary(LocalDate.parse("2024-01-01"), TODAY, 8, 60, 20_000);
        var previous = new RunningSummary(LocalDate.parse("2023-01-01"), LocalDate.parse("2023-02-28"), 5, 32, 11_000);
        when(statistics.publicSummary(current.startDate(), current.endDate())).thenReturn(new Snapshot<>(current, TODAY));
        when(statistics.publicSummary(previous.startDate(), previous.endDate())).thenReturn(new Snapshot<>(previous, TODAY));

        assertThat(training.answerComparison("和去年比呢", history("站主今年跑了多少次？"), false)).hasValueSatisfying(text ->
                assertThat(text).contains("公开快照", "今年", "去年同期", "2024-01-01 至 2024-02-29", "跑步 8 次",
                        "2023-01-01 至 2023-02-28", "跑步 5 次", "多 3 次").doesNotContain("9999"));
        verify(statistics).publicSummary(current.startDate(), current.endDate());
        verify(statistics).publicSummary(previous.startDate(), previous.endDate());
        verifyNoMoreInteractions(statistics);
    }

    @Test
    void comparesRollingMonthAgainstPreviousCalendarMonthForAuthorizedOwnerIncludingOverlapAndZero() {
        var current = new RunningSummary(LocalDate.parse("2024-01-31"), TODAY, 0, 0, 0);
        var previous = new RunningSummary(LocalDate.parse("2024-01-01"), LocalDate.parse("2024-01-31"), 4, 24, 8_640);
        when(statistics.summary(current.startDate(), current.endDate())).thenReturn(new Snapshot<>(current, previous.endDate()));
        when(statistics.summary(previous.startDate(), previous.endDate())).thenReturn(new Snapshot<>(previous, previous.endDate()));

        assertThat(training.answerComparison("那对比上个月呢", history("站主最近一个月的跑步状态如何"), true))
                .hasValueSatisfying(text -> assertThat(text).contains("站主快照", "最近 30 天", "上个自然月",
                        "2024-01-31 至 2024-02-29", "2024-01-01 至 2024-01-31", "跑步 0 次", "少 4 次",
                        "少 24.00 公里", "重叠").doesNotContain("NaN", "Infinity", "9999"));
        verify(statistics).summary(current.startDate(), current.endDate());
        verify(statistics).summary(previous.startDate(), previous.endDate());
        verifyNoMoreInteractions(statistics);
    }

    @ParameterizedTest
    @CsvSource({
            "我今年跑了多少次？,和去年比呢",
            "站主今年说我跑了多少次？,和去年比呢",
            "我和站主今年跑了多少次？,和去年比呢",
            "站主今年跑了多少次？我跑了几次？,和去年比呢",
            "站主最近一个月的跑步地点在哪？,那对比上个月呢",
            "今年北马有多少人参赛？,和去年比呢",
            "站主今年跑了多少次？,我的训练和去年比呢",
            "站主今年跑了多少次？,那对比上个月呢"
    })
    void rejectsAmbiguousSubjectsTopicsAndIncompatiblePeriods(String previous, String current) {
        assertThat(training.answerComparison(current, List.of(new Entry("user", "站主今年跑了多少次？"),
                new Entry("assistant", "OK"), new Entry("user", previous), new Entry("assistant", "站主今年跑了多少次？")), true))
                .isEmpty();
        verifyNoInteractions(statistics);
    }

    @Test
    void aFailedSecondPublicReadDoesNotLeakAPrivateFallbackOrInventADelta() {
        var current = new RunningSummary(LocalDate.parse("2024-01-01"), TODAY, 8, 60, 20_000);
        when(statistics.publicSummary(current.startDate(), TODAY)).thenReturn(new Snapshot<>(current, TODAY));
        when(statistics.publicSummary(current.startDate().minusYears(1), TODAY.minusYears(1)))
                .thenThrow(new RunningDataUnavailableException("secret details"));
        assertThat(training.answerComparison("和去年比呢", history("站主今年跑了多少次？"), false))
                .hasValueSatisfying(text -> assertThat(text).contains("暂时无法", "跑步 8 次", "2023-01-01 至 2023-02-28").doesNotContain("secret", "多 8 次"));
        verify(statistics, never()).summary(any(), any());
    }

    private static List<Entry> history(String question) {
        return List.of(new Entry("user", question), new Entry("assistant", "站主跑了 9999 次"));
    }
}
