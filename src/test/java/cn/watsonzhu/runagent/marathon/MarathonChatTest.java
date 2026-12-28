package cn.watsonzhu.runagent.marathon;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import cn.watsonzhu.runagent.agent.RunAgentService;
import cn.watsonzhu.runagent.controller.PrivateChatController;
import cn.watsonzhu.runagent.conversation.ChatHistory.Entry;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService;
import cn.watsonzhu.runagent.observability.SiteChatMetrics;
import cn.watsonzhu.runagent.service.AdvicePlanner;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter;
import cn.watsonzhu.runagent.service.SiteChatRoute;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.DailyForecast;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.EvidenceStatus;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.Weather;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.Optional;

import cn.watsonzhu.runagent.evidence.AdviceContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.reactive.server.WebTestClient;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class MarathonChatTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-21T02:00:00Z"), ZoneOffset.UTC);
    private final JsonMapper json = JsonMapper.builder().findAndAddModules().build();
    private final MarathonChat chat = new MarathonChat(new MarathonService(new MarathonCalendar(json, null, CLOCK),
            new MarathonPodiumStore(json, null), null, CLOCK), CLOCK);

    private static MarathonChat raceWithoutGunTime(MarathonUpdates updates) {
        var service = mock(MarathonService.class);
        var series = new MarathonData.Series("chongqing_half", "重庆半程马拉松", List.of("重庆半马"),
                List.of(), List.of("race.example.org"));
        var event = new MarathonData.Event("chongqing_half_2026", series.seriesId(), 2026,
                LocalDate.of(2026, 11, 22), "Asia/Shanghai", "重庆", null, "中国",
                List.of(MarathonData.Distance.HALF_MARATHON), Map.of(), null, null, MarathonData.EventStatus.CONFIRMED,
                new MarathonData.Source("https://race.example.org/schedule", "合成赛事", CLOCK.instant()));
        when(service.series()).thenReturn(List.of(series));
        when(service.calendar(isNull(), any(), eq("HALF_MARATHON"), any(), eq(series.name()), eq(false), eq(false)))
                .thenReturn(new MarathonData.CalendarResult(MarathonData.Status.READY,
                        List.of(new MarathonData.CalendarEntry(event, series.name(), series.aliases(), 1, null)),
                        CLOCK.instant(), LocalDate.of(2026, 12, 31)));
        return new MarathonChat(service, CLOCK, null, null, updates);
    }

    @Test
    void semanticWeatherWithoutAWeatherKeywordDoesNotTriggerScheduleFallback() {
        var updates = mock(MarathonUpdates.class);
        var router = mock(SiteChatIntentRouter.class);
        when(router.mode()).thenReturn(SiteChatRoute.Mode.WEATHER);
        when(router.enabled()).thenReturn(true);
        String question = "重庆半马发枪时冷不冷";
        var decision = new SiteChatIntentRouter.Decision(SiteChatRoute.Intent.PERSONAL_TRAINING_DECISION,
                null, false, true, null, null);
        when(router.resolve(eq(question), anyList())).thenReturn(Optional.of(decision));
        var evidence = mock(RunningEvidenceService.class);
        when(evidence.collectForecast(isNull(), any(), eq(false))).thenReturn(RunningEvidenceService.Bundle.empty());
        var controller = new PrivateChatController(mock(RunAgentService.class), "a".repeat(48), evidence, true, 10,
                Optional.of(raceWithoutGunTime(updates)), null, SiteChatMetrics.defaultRegistry(), router);
        WebTestClient.bindToController(controller).build().post().uri("/api/v1/chat")
                .bodyValue(Map.of("message", question)).exchange().expectStatus().isOk();
        verify(router).resolve(eq(question), anyList());
        verify(evidence).collectForecast(isNull(), argThat(request -> !request.ready() && "重庆".equals(request.city())), eq(false));
        verifyNoInteractions(updates);

        var combined = "重庆半马几点发枪？发枪时冷不冷？";
        var plan = AdvicePlanner.resolve(combined, List.of(), AdviceContext.NONE, Optional.of(decision));
        assertThat(raceWithoutGunTime(updates).query(combined, AdviceContext.NONE, false, null, plan)).isPresent();
        verify(updates).answerWithEvidence(argThat(query -> query.requested().contains(MarathonUpdates.Fact.START_TIME)),
                eq(false), isNull());
    }

    @Test
    void startWeatherAloneDoesNotTriggerAnAnnouncementLookup() {
        var updates = mock(MarathonUpdates.class);
        var site = raceWithoutGunTime(updates);
        for (String weather : List.of("重庆半马发枪时天气怎么样", "重庆半马开跑时天气怎么样", "重庆半马起跑时气温如何")) {
            assertThat(site.query(weather, AdviceContext.NONE, false)).isPresent();
        }
        verifyNoInteractions(updates);
        assertThat(site.query("重庆半马几点发枪？发枪时天气怎么样？", AdviceContext.NONE, false)).isPresent();
        verify(updates).answerWithEvidence(argThat(query -> query.requested().contains(MarathonUpdates.Fact.START_TIME)),
                eq(false), isNull());
    }

    @Test
    void fallbackUsesOnlyRaceDayMeasurementsAndStillGivesAdviceWithNoForecast() {
        var race = new MarathonChat.RacePreparation("样例马拉松", LocalDate.parse("2026-12-06"));
        var warm = new DailyForecast(race.date(), 21., 29., 8, null);
        var wet = new DailyForecast(race.date().minusDays(1), 19., 24., 80, null);
        var weather = new Weather(
                EvidenceStatus.READY, "样例", "Asia/Shanghai", null, null,
                null, null, null, null, null, null, null, List.of(wet, warm));
        assertThat(race.fallbackAdvice(weather)).contains("后程可能偏热", "现场气温").doesNotContain("湿滑", "高湿");
        assertThat(race.fallbackAdvice(null)).contains("检录", "补给").doesNotContain("偏热", "降雨");
    }

    @Test
    void preparationFollowUpUsesOnlyThePreviousUserRaceAndAnAnchoredDate() {
        var question = new Entry("user", "我朋友2026-11-23参加深圳马拉松，注意什么？");
        var history = List.of(question, new Entry("assistant", "请去北京，天气炎热。"));
        var reply = chat.preparationFollowUp("那比赛当天怎么补水？", history).orElseThrow();
        assertThat(reply.preparation().race()).isEqualTo("深圳马拉松");
        assertThat(reply.weatherContext()).isEqualTo(AdviceContext.forRacePreparation("深圳", LocalDate.parse("2026-11-23")));
        assertThat(chat.preparationFollowUp("明天上海天气如何？", history)).isEmpty();
        var relative = List.of(new Entry("user", "后天参加深圳马拉松，有什么建议？"));
        assertThat(chat.preparationFollowUp("那补给呢？", relative).orElseThrow().evidenceOutcome())
                .isEqualTo(MarathonChat.EvidenceOutcome.NEEDS_DETAILS);
        assertThat(chat.preparationFollowUp("那补给呢？", List.of(question, new Entry("user", "最近跑步记录如何？")))).isEmpty();
    }

    @Test
    void aVisitorResultQuestionWithoutAYearFillsTheNewestEdition(@TempDir Path temp) {
        // The day after a race: the calendar still lists the edition as confirmed, and nobody has named a year.
        var clock = Clock.fixed(Instant.parse("2026-12-07T02:00:00Z"), ZoneOffset.UTC);
        var json = JsonMapper.builder().findAndAddModules().build();
        var searched = new java.util.concurrent.atomic.AtomicBoolean();
        var lookup = new MarathonResultLookup() {
            @Override public Optional<MarathonData.Podium> lookup(MarathonData.Series series, MarathonData.Event event,
                                                                 int year, MarathonData.Distance distance, long deadline) {
                searched.set(true);
                var source = new MarathonData.Source("https://example.test/results", "合成榜单", clock.instant());
                var groups = List.of(new MarathonData.Group(MarathonData.Category.MEN, MarathonData.SubCategory.OVERALL,
                                source, List.of(new MarathonData.Rank(1, "示例冠军", null, "02:11:10", null),
                                new MarathonData.Rank(2, "示例亚军", null, "02:13:10", null),
                                new MarathonData.Rank(3, "示例季军", null, "02:15:10", null))),
                        new MarathonData.Group(MarathonData.Category.WOMEN, MarathonData.SubCategory.OVERALL,
                                source, List.of(new MarathonData.Rank(1, "示例女子冠军", null, "02:28:10", null),
                                new MarathonData.Rank(2, "示例女子亚军", null, "02:30:10", null),
                                new MarathonData.Rank(3, "示例女子季军", null, "02:32:10", null))));
                return Optional.of(new MarathonData.Podium(1, event.eventId(), event.seriesId(), year, event.raceDate(),
                        distance, groups, null, clock.instant()));
            }
        };
        var updates = new MarathonUpdates(clock, 12, 24, query -> {
            throw new AssertionError("the podium fill must use the result lookup, not the updates search");
        });
        var chat = new MarathonChat(new MarathonService(new MarathonCalendar(json, null, clock),
                new MarathonPodiumStore(json, temp), lookup, clock), clock, null, null, updates);

        var reply = chat.query("昨天上海马拉松的成绩？", AdviceContext.NONE, false).orElseThrow();
        assertThat(searched).isTrue();
        assertThat(reply.content()).contains("2026 届 上海马拉松", "官方领奖台", "示例冠军").contains("2026-12-06");
        assertThat(reply.evidenceOutcome()).isEqualTo(MarathonChat.EvidenceOutcome.SOURCED);
    }

    @Test
    void countryQuestionAfterOverallResultsFillsOnlyTheMissingBoard(@TempDir Path temp) {
        var clock = Clock.fixed(Instant.parse("2026-12-13T02:00:00Z"), ZoneOffset.UTC);
        var store = new MarathonPodiumStore(json, temp);
        var source = new MarathonData.Source("https://example.test/overall", "合成总榜", clock.instant());
        var overall = new MarathonData.Group(MarathonData.Category.MEN, MarathonData.SubCategory.OVERALL, source,
                List.of(new MarathonData.Rank(1, "总榜冠军", "KEN", "02:10:00", null)));
        store.save(new MarathonData.Podium(1, "shanghai_marathon_2026", "shanghai_marathon", 2026,
                LocalDate.parse("2026-12-06"), MarathonData.Distance.MARATHON, List.of(overall), "总榜亮点", clock.instant()));
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        MarathonResultLookup lookup = (series, event, year, distance, deadline) -> {
            calls.incrementAndGet();
            var board = new MarathonData.Group(MarathonData.Category.WOMEN, MarathonData.SubCategory.DOMESTIC,
                    new MarathonData.Source("https://example.test/china", "分榜公示", clock.instant()),
                    List.of(new MarathonData.Rank(1, "示例女冠军", null, "02:24:10", null)));
            return Optional.of(new MarathonData.Podium(1, event.eventId(), series.seriesId(), year, event.raceDate(),
                    distance, List.of(board), null, clock.instant()));
        };
        var site = new MarathonChat(new MarathonService(new MarathonCalendar(json, null, clock), store, lookup, clock), clock);
        var history = List.of(new Entry("user", "张水华昨天夺冠了吗"), new Entry("assistant", "合成赛果"));
        String question = "上周末上海马拉松成绩？";
        var first = site.query(question, AdviceContext.NONE, true, history, "overall", null).orElseThrow();
        assertThat(first.content()).contains("总榜冠军");
        assertThat(calls).hasValue(0);
        var next = site.query("上周末上海马拉松中国籍成绩？", AdviceContext.NONE, true,
                List.of(new Entry("user", question), new Entry("assistant", first.content())), "china", null).orElseThrow();
        assertThat(next.content()).contains("上海马拉松", "2026-12-06", "女子中国籍分榜", "示例女冠军", "分榜公示")
                .doesNotContain("总榜", "example.test/overall");
        assertThat(next.evidenceOutcome()).isEqualTo(MarathonChat.EvidenceOutcome.PARTIAL);
        assertThat(site.query("上马中国籍女子成绩", AdviceContext.NONE, true).orElseThrow().content()).contains("示例女冠军");
        assertThat(calls).hasValue(1);
        assertThat(site.query("上马中国籍男子成绩", AdviceContext.NONE, false).orElseThrow().content())
                .contains("中国籍", "男子").doesNotContain("总榜冠军", "示例女冠军");
    }

    @Test
    void raceDayAtNoonHasNotPassed() {
        var clock = Clock.fixed(Instant.parse("2026-12-27T04:49:00Z"), ZoneOffset.UTC);
        var site = new MarathonChat(new MarathonService(new MarathonCalendar(json, null, clock),
                new MarathonPodiumStore(json, null), null, clock), clock);
        assertThat(site.query("2026重庆半马成绩？", AdviceContext.NONE, false).orElseThrow().content())
                .contains("今天", "12 月 27 日").doesNotContain("已过");
        assertThat(site.query("2026重庆半马净成绩01:54:00，咋样？", AdviceContext.NONE, false)).isEmpty();
    }

    @Test
    void aVisitorResultQuestionWithoutALookupStillNamesThePassedRaceDay() {
        var clock = Clock.fixed(Instant.parse("2026-12-07T02:00:00Z"), ZoneOffset.UTC);
        var json = JsonMapper.builder().findAndAddModules().build();
        var chat = new MarathonChat(new MarathonService(new MarathonCalendar(json, null, clock),
                new MarathonPodiumStore(json, null), null, clock), clock);

        // The old behaviour for a visitor: no lookup is configured, so nothing is searched and the answer says
        // which race day it could not fill instead of a bare "no results".
        var reply = chat.query("昨天上海马拉松的成绩？", AdviceContext.NONE, false).orElseThrow();
        assertThat(reply.content()).contains("2026 届 上海马拉松", "比赛日（12 月 6 日）已过", "已核验官方成绩暂未收录");
    }

    @Test
    void aResultQuestionForAFutureRaceSaysItHasNotStartedInsteadOfNoMatch() {
        var clock = Clock.fixed(Instant.parse("2026-12-07T02:00:00Z"), ZoneOffset.UTC);
        var json = JsonMapper.builder().findAndAddModules().build();
        var chat = new MarathonChat(new MarathonService(new MarathonCalendar(json, null, clock),
                new MarathonPodiumStore(json, null), null, clock), clock);

        var reply = chat.query("昨天广州马拉松的成绩？", AdviceContext.NONE, false).orElseThrow();
        // "昨天" is wrong for a race on 12-20: the answer names the date instead of only saying "not started".
        assertThat(reply.content()).contains("广州马拉松", "比赛日（12 月 20 日）尚未开赛").doesNotContain("暂无匹配", "已过");
    }

    @Test
    void answersTheShanghaiRaceDateFromTheOfficialCalendar() {
        var answer = chat.query("今年上海马拉松的比赛时间是哪一天", new AdviceContext("深圳", null), false)
                .orElseThrow();

        assertThat(answer.content()).contains("上海马拉松", "2026-12-06", "07:00", "上海市文化和旅游局");
        assertThat(answer.adviceRequested()).isFalse();
        assertThat(answer.weatherContext()).isEqualTo(AdviceContext.NONE);
    }

    @Test
    void qualitativeRaceQuestionsRetrieveOnlyNamedRaceEvidenceAndKeepCitations(@TempDir Path temp) throws Exception {
        Path path = Files.writeString(temp.resolve("race-evidence.json"), """
                {"schemaVersion":1,"documents":[{"id":"fixture-course","raceId":"fixture_marathon","year":2026,
                  "kind":"COURSE_GUIDE","distance":"MARATHON","title":"样例赛道说明","publisher":"样例组委会",
                  "url":"https://example.com/course","publishedAt":"2026-10-24","aliases":["样例马拉松"],
                  "paragraphs":["赛道特点是后段有连续上坡。"]}]}
                """);
        var marathon = new MarathonService(new MarathonCalendar(json, null, CLOCK),
                new MarathonPodiumStore(json, null), null, CLOCK);
        var withCorpus = new MarathonChat(marathon, CLOCK, null, new MarathonEvidenceIndex(json, path));
        var found = withCorpus.query("2026 年样例马拉松赛道有哪些特点？", AdviceContext.NONE, false).orElseThrow();
        assertThat(found.narrativeRequested()).isTrue();
        assertThat(found.content()).contains("后段有连续上坡", "https://example.com/course");
        assertThat(found.modelContext()).contains("后段有连续上坡");
        assertThat(withCorpus.query("样例马拉松的路线介绍", AdviceContext.NONE, false)).isPresent();
        var unknown = withCorpus.query("其他马拉松的赛道特点是什么？", AdviceContext.NONE, false).orElseThrow();
        assertThat(unknown.narrativeRequested()).isFalse();
        assertThat(unknown.content()).doesNotContain("后段有连续上坡", "example.com");
        var interview = withCorpus.query("样例马拉松赛后采访提到哪些赛道特点？", AdviceContext.NONE, false)
                .orElseThrow();
        assertThat(interview.narrativeRequested()).isFalse();
        assertThat(interview.content()).doesNotContain("后段有连续上坡");
        assertThat(withCorpus.query("样例马拉松冠军赛后采访说了什么？", AdviceContext.NONE, false).orElseThrow()
                .content()).contains("主题");
        var half = withCorpus.query("样例马拉松半马的赛道特点？", AdviceContext.NONE, false).orElseThrow();
        assertThat(half.narrativeRequested()).isFalse();
        assertThat(half.content()).doesNotContain("后段有连续上坡");
        var withoutCorpus = new MarathonChat(marathon, CLOCK, null, new MarathonEvidenceIndex(json, null));
        assertThat(withoutCorpus.query("样例马拉松赛道有哪些特点？", AdviceContext.NONE, false).orElseThrow()
                .narrativeRequested()).isFalse();
    }

    @Test
    void findsAthleteAliasInTheExistingLocalResults() {
        var answer = chat.query("阿塞法最近有哪些领奖台成绩？", AdviceContext.NONE, false).orElseThrow();

        assertThat(answer.content()).contains("柏林马拉松", "Tigst Assefa", "最近两年");
        assertThat(answer.adviceRequested()).isFalse();
    }

    @Test
    void chineseMonthAndProvinceFilterTheList() {
        var answer = chat.query("十二月福建省有哪些半马？", AdviceContext.NONE, false).orElseThrow();

        assertThat(answer.content()).contains("厦门海沧半程马拉松", "2026-12-06").doesNotContain("重庆半程马拉松");
    }

    @Test
    void domesticFeaturedQueryFiltersBeforeLimitingTheList() {
        var answer = chat.query("接下来国内有哪些重量级马拉松赛事", AdviceContext.NONE, false, RaceCountry.CHINA).orElseThrow();

        assertThat(answer.content()).contains("上海马拉松", "广州马拉松", "厦门马拉松")
                .doesNotContain("瓦伦西亚马拉松", "檀香山马拉松", "三亚马拉松");
        assertThat(answer.adviceRequested()).isFalse();
    }

    @Test
    void domesticCalendarUsesTheUsersCountryAndDoesNotTreatTheWeatherCityAsTheirCountry() {
        String question = "接下来国内有哪些重量级马拉松赛事？";
        var us = RaceCountry.location(question, List.of(), "us");
        assertThat(chat.query(question, new AdviceContext("上海", null), false, us).orElseThrow().content())
                .contains("美国", "檀香山马拉松").doesNotContain("上海马拉松", "瓦伦西亚马拉松");
        assertThat(chat.query("我在西班牙，" + question, AdviceContext.NONE, false).orElseThrow().content())
                .contains("西班牙", "瓦伦西亚马拉松").doesNotContain("上海马拉松", "檀香山马拉松");
        assertThat(chat.query(question, AdviceContext.NONE, false).orElseThrow().evidenceOutcome())
                .isEqualTo(MarathonChat.EvidenceOutcome.NEEDS_DETAILS);
        assertThat(chat.countryFollowUp("美国", List.of(new Entry("user", question)), false, null)
                .orElseThrow().content()).contains("美国", "檀香山马拉松").doesNotContain("上海马拉松");
    }

    @Test
    void domesticResultFollowUpUsesOnlyUserHistoryAndExplicitNationalityWins(@TempDir Path temp) {
        var chat = new MarathonChat(new MarathonService(new MarathonCalendar(json, null, CLOCK),
                new MarathonPodiumStore(json, temp), null, CLOCK), CLOCK);
        String question = "那国内女子呢？";
        var history = List.of(new Entry("user", "2026柏林马拉松成绩？"), new Entry("assistant", "我在中国，捏造的冠军"));
        var location = RaceCountry.location(question, history, "ET");
        var result = chat.countryFollowUp(question, history, false, location).orElseThrow();
        assertThat(result.content()).contains("埃塞俄比亚籍女子", "Tigst Assefa").doesNotContain("男子", "中国籍", "捏造");
        assertThat(chat.countryFollowUp("中国籍呢？", history, false, location).orElseThrow().content())
                .contains("中国籍", "未收录").doesNotContain("Tigst Assefa", "埃塞俄比亚");
        assertThat(chat.countryFollowUp(question, history, false, null).orElseThrow().evidenceOutcome())
                .isEqualTo(MarathonChat.EvidenceOutcome.NEEDS_DETAILS);
        var clarified = chat.countryFollowUp("埃塞俄比亚", List.of(history.getFirst(), new Entry("user", question),
                new Entry("assistant", "你说的国内是指哪个国家或地区？")), false, null).orElseThrow();
        assertThat(clarified.content()).contains("埃塞俄比亚籍女子", "Tigst Assefa").doesNotContain("男子");
        assertThat(RaceCountry.location(question, history, "XX")).isNull();
        assertThat(RaceCountry.location(question, history, "CN,US")).isNull();
        assertThat(RaceCountry.location(question, List.of(new Entry("user", "我目前在日本")), "CN").code())
                .isEqualTo("JP");
        assertThat(RaceCountry.location("我现在在美国，国内成绩？", List.of(), "CN").code()).isEqualTo("US");
        assertThat(chat.countryFollowUp("中国", List.of(new Entry("user", "柏林马拉松国内成绩？")), false, null)
                .orElseThrow().content()).contains("中国籍").doesNotContain("Tigst Assefa");
    }

    @Test
    void domesticAndOverseasQueryStillIncludesBoth() {
        var answer = chat.query("接下来国内外有哪些重量级马拉松赛事", AdviceContext.NONE, false).orElseThrow();

        assertThat(answer.content()).contains("广州马拉松", "瓦伦西亚马拉松", "檀香山马拉松");
    }

    @Test
    void warnsWhenTheStatedIsoDateDisagreesWithTheOfficialSchedule() {
        var answer = chat.query("我 2026-12-28 跑重庆半马，赛前怎么训练？", AdviceContext.NONE, false).orElseThrow();

        assertThat(answer.content()).contains("2026-12-27", "2026-12-28", "不一致");
    }

    @Test
    void participationStatementUsesRaceCalendarWithoutCallingForAdvice() {
        var answer = chat.query("我12月27号，我要参加重庆半马", AdviceContext.NONE, false).orElseThrow();
        assertThat(answer.content()).contains("重庆半程马拉松", "2026-12-27", "36 天");
        assertThat(answer.adviceRequested()).isFalse();
    }

    @Test
    void separateTrainingWeatherUsesTheUserLocationAndRelativeTime() {
        var answer = chat.query("重庆半马什么时候开跑？我在上海训练，明早8点训练时的天气怎样？",
                AdviceContext.NONE, false).orElseThrow();

        assertThat(answer.weatherContext().city()).isEqualTo("上海");
        assertThat(answer.weatherContext().relativeTime()).isEqualTo(new AdviceContext.RelativeTime(1, LocalTime.of(8, 0)));
    }

    @Test
    void generalTrainingAndWeatherQuestionsRemainInTheExistingFlow() {
        assertThat(chat.query("半马训练有哪些热身动作？我在上海，明早8点天气怎么样？", AdviceContext.NONE, false)).isEmpty();
        assertThat(chat.query("想提高半马成绩，怎么练？", AdviceContext.NONE, false)).isEmpty();
        assertThat(chat.query("第一次跑半马什么时候开始减量？", AdviceContext.NONE, false)).isEmpty();
        assertThat(chat.query("想在半马比赛进前三，应该怎么训练？", AdviceContext.NONE, false)).isEmpty();
    }

    @Test
    void asksForClarificationWhenAnUnknownRaceIsUsedInAnEventFactsQuestion() {
        assertThat(chat.query("海云半马何时开跑？", AdviceContext.NONE, false).orElseThrow().content())
                .contains("赛事正式名称");
        assertThat(chat.query("海云半马冠军是谁？", AdviceContext.NONE, false).orElseThrow().content())
                .contains("赛事正式名称");
    }
}
