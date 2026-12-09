package cn.watsonzhu.runagent.marathon;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import cn.watsonzhu.runagent.marathon.MarathonData.*;
import cn.watsonzhu.runagent.marathon.MarathonService.PodiumResult;

import static org.assertj.core.api.Assertions.assertThat;

class MarathonAnswerTextTest {
    private static final Instant NOW = Instant.parse("2026-12-06T06:42:00Z");
    private static final Instant PUBLISHED = Instant.parse("2026-11-21T01:00:00Z");
    private static final String ORGANIZATION = "示例赛事组委会";
    private static final String URL = "https://result.example/fixture/2026";

    @Test
    void aMissingResultNamesThePassedRaceDayAndAnUnheldRaceDoesNot() {
        var name = "样例马拉松";
        var pending = new PodiumResult(Status.PENDING, null, 2026, List.of(), name, null, LocalDate.of(2026, 12, 6));
        assertThat(MarathonAnswerText.podium(pending))
                .isEqualTo("2026 届 样例马拉松 比赛日（12 月 6 日）已过，已核验官方成绩暂未收录。");
        var postponed = new PodiumResult(Status.PENDING, null, 2026, List.of(), name);
        assertThat(MarathonAnswerText.podium(postponed)).isEqualTo("2026 届 样例马拉松 已核验官方成绩暂未收录。");
        var unavailable = new PodiumResult(Status.UNAVAILABLE, null, 2026, List.of(), name, null,
                LocalDate.of(2026, 12, 6));
        assertThat(MarathonAnswerText.podium(unavailable))
                .isEqualTo("2026 届 样例马拉松 比赛日（12 月 6 日）已过，暂未取得足够的官方成绩证据。");
        var upcoming = new PodiumResult(Status.NOT_STARTED, null, 2026, List.of(), name, null, LocalDate.of(2026, 12, 20));
        assertThat(MarathonAnswerText.podium(upcoming)).isEqualTo("2026 届 样例马拉松 比赛日（12 月 20 日）尚未开赛，暂未产生正式成绩。");
        assertThat(MarathonAnswerText.podium(new PodiumResult(Status.NOT_STARTED, null, 2026, List.of(), name)))
                .isEqualTo("2026 届 样例马拉松 尚未开赛，暂未产生正式成绩。");
    }

    @Test
    void leadsWithTheCountdownAndKeepsTheNotesOutOfTheList() {
        var first = entry("示例市半程马拉松", "示例市", "2026-12-27", "Asia/Shanghai", "08:30", "2026-11-20",
                EventStatus.CONFIRMED, 21, URL);
        var second = entry("示例城市马拉松", "示例市", "2027-01-10", "Asia/Shanghai", null, "2026-12-31",
                EventStatus.PLANNED, 35, URL);
        var result = new CalendarResult(Status.PARTIAL, List.of(first, second), PUBLISHED, LocalDate.parse("2027-01-10"));

        String text = MarathonAnswerText.calendar(result, result.events(), null, NOW);

        assertThat(text).isEqualTo("""
                共 2 场赛事，按比赛日期排列。

                - **2026 示例市半程马拉松**：还有 21 天，2026-12-27（周日） · 已确认
                  - 半马 08:30 开跑 · 报名已于 2026-11-20 截止
                  - 来源：[示例赛事组委会](https://result.example/fixture/2026)，2026-11-21 核验
                - **2027 示例城市马拉松**（示例市）：还有 35 天，2027-01-10（周日） · 待官方确认
                  - 半马 开跑时间待公布 · 报名 2026-12-31 截止（还有 25 天）
                  - 来源：[示例赛事组委会](https://result.example/fixture/2026)，2026-11-21 核验

                赛历目前覆盖至 2027-01-10，之后时段的赛事可能尚未收录。数据更新于 2026-11-21。\
                赛历已 15 天未更新，比赛日期和报名信息请以赛事官网为准。""");
    }

    @Test
    void namesTheCityOnlyWhenTheRaceNameDoesNotCarryIt() {
        var race = entry("千岛湖马拉松", "杭州", "2026-12-27", "Asia/Shanghai", "08:30", null,
                EventStatus.CONFIRMED, 21, URL);
        var result = new CalendarResult(Status.READY, List.of(race), PUBLISHED, LocalDate.parse("2027-12-31"));

        String text = MarathonAnswerText.calendar(result, result.events(), null, NOW);

        assertThat(text).startsWith("- **2026 千岛湖马拉松**（杭州）：还有 21 天，");
        assertThat(text).contains("  - 半马 08:30 开跑 · 报名截止时间未核验");
        assertThat(text).endsWith("赛历覆盖至 2027-12-31。数据更新于 2026-11-21。赛历已 15 天未更新，比赛日期和报名信息请以赛事官网为准。");
    }

    @Test
    void marksStartTimesOutsideBeijingTimeAsLocal() {
        var race = entry("檀香山马拉松", "檀香山", "2026-12-13", "Pacific/Honolulu", "05:00", "2026-12-06",
                EventStatus.CONFIRMED, 7, URL);
        var result = new CalendarResult(Status.READY, List.of(race), PUBLISHED, LocalDate.parse("2027-12-31"));

        assertThat(MarathonAnswerText.calendar(result, result.events(), null, NOW))
                .contains("- **2026 檀香山马拉松**：还有 7 天，2026-12-13（周日） · 已确认\n  - 半马 05:00 开跑（当地时间）"
                        + " · 报名今天截止");
    }

    @Test
    void saysWhenRaceDayIsToday() {
        var race = entry("示例市半程马拉松", "示例市", "2026-12-06", "Asia/Shanghai", "08:30", "2026-11-20",
                EventStatus.CONFIRMED, 0, URL);
        var result = new CalendarResult(Status.READY, List.of(race), PUBLISHED, LocalDate.parse("2027-12-31"));

        assertThat(MarathonAnswerText.calendar(result, result.events(), null, NOW))
                .startsWith("- **2026 示例市半程马拉松**：比赛日就是今天，2026-12-06（周日） · 已确认")
                .doesNotContain("共 1 场");
    }

    @Test
    void warnsAboutAgeOnlyOnceTheSnapshotIsThreeDaysOld() {
        var race = entry("示例市半程马拉松", "示例市", "2026-12-27", "Asia/Shanghai", "08:30", null,
                EventStatus.CONFIRMED, 21, URL);
        var result = new CalendarResult(Status.READY, List.of(race), PUBLISHED, LocalDate.parse("2027-12-31"));

        assertThat(MarathonAnswerText.calendar(result, result.events(), null, PUBLISHED.plusSeconds(2 * 86_400)))
                .endsWith("赛历覆盖至 2027-12-31。数据更新于 2026-11-21。");
        assertThat(MarathonAnswerText.calendar(result, result.events(), null, PUBLISHED.plusSeconds(3 * 86_400)))
                .endsWith("赛历覆盖至 2027-12-31。数据更新于 2026-11-21。赛历已 3 天未更新，比赛日期和报名信息请以赛事官网为准。");
    }

    @Test
    void keepsRequestsWithoutAListShort() {
        var race = entry("示例市半程马拉松", "示例市", "2026-12-27", "Asia/Shanghai", "08:30", null,
                EventStatus.CONFIRMED, 21, URL);
        var none = new CalendarResult(Status.NO_MATCH, List.of(), PUBLISHED, LocalDate.parse("2027-12-31"));
        var twoSeries = new CalendarResult(Status.AMBIGUOUS, List.of(race,
                entry("示例城市马拉松", "示例市", "2027-01-10", "Asia/Shanghai", null, null, EventStatus.CONFIRMED, 35, URL)),
                PUBLISHED, LocalDate.parse("2027-12-31"));

        assertThat(MarathonAnswerText.calendar(none, none.events(), null, NOW))
                .isEqualTo("在现有赛历和未来三个月的查询范围内没有匹配的赛事。\n\n赛历覆盖至 2027-12-31。数据更新于 2026-11-21。"
                        + "赛历已 15 天未更新，比赛日期和报名信息请以赛事官网为准。");
        assertThat(MarathonAnswerText.calendar(twoSeries, twoSeries.events(), null, NOW))
                .startsWith("请指定一个赛事。候选赛事有：示例市半程马拉松、示例城市马拉松。");
        assertThat(MarathonAnswerText.calendar(new CalendarResult(Status.INVALID, List.of(), PUBLISHED, null), List.of(),
                null, NOW)).isEqualTo("赛事查询条件有误。请使用有效的月份、地点及全马或半马项目。");
    }

    @Test
    void keepsMarkupInsideSourceNamesAndUrlsFromBreakingTheLink() {
        var race = new CalendarEntry(new Event("fixture_half_2026", "fixture_half", 2026, LocalDate.parse("2026-12-27"),
                "Asia/Shanghai", "示例市", null, "中国", List.of(Distance.HALF_MARATHON), Map.of(), null, null,
                EventStatus.CONFIRMED, new Source("https://result.example/a(b)", "示例[公告]", PUBLISHED)),
                "示例半程马拉松", List.of(), 21, null);
        var result = new CalendarResult(Status.READY, List.of(race), PUBLISHED, LocalDate.parse("2027-12-31"));

        assertThat(MarathonAnswerText.calendar(result, result.events(), null, NOW))
                .contains("来源：[示例\\[公告\\]](https://result.example/a%28b%29)，2026-11-21 核验");
    }

    private static CalendarEntry entry(String name, String city, String raceDate, String timezone, String start,
                                       String deadline, EventStatus status, long daysUntilRace, String url) {
        LocalDate date = LocalDate.parse(raceDate);
        LocalDate registration = deadline == null ? null : LocalDate.parse(deadline);
        var event = new Event("fixture_half_" + date.getYear(), "fixture_half", date.getYear(), date, timezone, city,
                "示例省", "中国", List.of(Distance.HALF_MARATHON),
                start == null ? Map.of() : Map.of(Distance.HALF_MARATHON, LocalTime.parse(start)), registration, null,
                status, new Source(url, ORGANIZATION, PUBLISHED));
        return new CalendarEntry(event, name, List.of(), daysUntilRace,
                registration == null ? null : ChronoUnit.DAYS.between(LocalDate.ofInstant(NOW, ZoneOffset.UTC), registration));
    }
}
