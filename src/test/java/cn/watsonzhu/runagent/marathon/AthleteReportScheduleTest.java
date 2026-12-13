package cn.watsonzhu.runagent.marathon;

import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.config.ScheduledTaskHolder;

import static cn.watsonzhu.runagent.marathon.MarathonUpdates.*;
import static org.assertj.core.api.Assertions.assertThat;

class AthleteReportScheduleTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-31T21:30:00Z"), ZoneOffset.UTC);

    @Test
    void scheduleIsOptInAndNeverRunsAtStartup() {
        var runner = new ApplicationContextRunner().withUserConfiguration(AthleteReportSchedule.class)
                .withBean(MarathonUpdates.class, () -> new MarathonUpdates(CLOCK, 1, 1, q -> {
                    throw new AssertionError("unexpected search");
                })).withPropertyValues("run-agent.marathon.enabled=true", "run-agent.marathon.updates-enabled=true");
        runner.run(context -> assertThat(context).doesNotHaveBean(AthleteReportSchedule.class));
        runner.withPropertyValues("run-agent.marathon.athlete-schedule-enabled=true")
                .run(context -> assertThat(context.getBean(ScheduledTaskHolder.class).getScheduledTasks()).hasSize(1));
    }

    @Test
    void dailyResultsSurviveRestartWithoutSpendingChatQuotaOrCrossingDistance(@TempDir Path directory) {
        var day = LocalDate.parse("2026-12-31");
        var calls = new AtomicInteger();
        try (var store = new MarathonFactStore(directory, CLOCK)) {
            var online = new MarathonUpdates(CLOCK, 1, 1, query -> {
                assertThat(query.from()).isEqualTo(day);
                assertThat(query.to()).isEqualTo(day);
                if (calls.incrementAndGet() == 1) throw new IllegalStateException("one provider failure");
                String quote = "2026年12月31日，云河马拉松，" + query.subject() + "获得半程马拉松男子组亚军。";
                return new Lookup(List.of(new Source("赛报", URI.create("https://sports.example/report"), day, quote)),
                        List.of(new Finding(0, Fact.RANK, "2", "云河马拉松", day, quote)));
            }, store);
            var schedule = new AthleteReportSchedule(online);
            schedule.collectYesterday();
            schedule.collectYesterday();
            assertThat(calls).hasValue(PUBLIC_RUNNERS.size());
            assertThat(online.answer(rank(day, "林小舟", "半马"), false)).contains("亚军");
        }
        try (var store = new MarathonFactStore(directory, CLOCK)) {
            var restarted = new MarathonUpdates(CLOCK, 1, 1, q -> new Lookup(List.of(), List.of()), store);
            assertThat(restarted.answer(rank(day, PUBLIC_RUNNERS.getLast(), "半马"), false)).contains("亚军");
            assertThat(restarted.answer(rank(day, PUBLIC_RUNNERS.getLast(), "全马"), false)).contains("未查到可核验");
        }
    }

    private Query rank(LocalDate day, String name, String project) {
        return new Query(Kind.ATHLETE_RESULT, name, day.getYear(), day, day, project,
                List.of(), List.of(), Set.of(Fact.RANK));
    }
}
