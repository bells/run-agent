package cn.watsonzhu.runagent.marathon;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import static cn.watsonzhu.runagent.marathon.MarathonUpdates.*;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(prefix = "run-agent.marathon", name = {"enabled", "updates-enabled", "athlete-schedule-enabled"},
        havingValue = "true")
class AthleteReportSchedule {
    private final MarathonUpdates background;
    private final Clock clock;

    AthleteReportSchedule(MarathonUpdates updates) {
        this.background = updates.forDailyReports();
        this.clock = background.clock();
    }

    @Scheduled(cron = "0 30 5 * * *", zone = "Asia/Shanghai")
    void collectYesterday() {
        var day = LocalDate.now(clock.withZone(CHINA)).minusDays(1);
        int sourced = 0;
        int unavailable = 0;
        for (String runner : PUBLIC_RUNNERS) {
            if (Thread.currentThread().isInterrupted()) break;
            var query = new Query(Kind.ATHLETE_RESULT, runner, day.getYear(), day, day, null,
                    List.of(), List.of(), Set.of(Fact.RANK, Fact.RESULT));
            switch (background.answerWithEvidence(query, false, null).outcome()) {
                case SOURCED, PARTIAL -> sourced++;
                case DEGRADED -> unavailable++;
                default -> { }
            }
        }
        LoggerFactory.getLogger(AthleteReportSchedule.class)
                .info("athlete_reports phase=COMPLETE sourced={} unavailable={}", sourced, unavailable);
    }
}
