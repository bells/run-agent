package cn.watsonzhu.runagent.marathon;

import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import cn.watsonzhu.runagent.agent.RunAgentService;
import cn.watsonzhu.runagent.controller.ConversationController;
import cn.watsonzhu.runagent.controller.PrivateChatController;
import cn.watsonzhu.runagent.conversation.ConversationStore;
import cn.watsonzhu.runagent.evidence.AdviceContext;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import static cn.watsonzhu.runagent.marathon.MarathonUpdates.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class CalendarDiscoveryTest {
    private static final Clock NOW = Clock.fixed(Instant.parse("2026-12-16T12:57:00Z"), ZoneOffset.UTC);
    private static final String QUESTION = "明年有什么马拉松赛事值得报名？";
    private static final JsonMapper JSON = JsonMapper.builder().findAndAddModules().build();

    private static MarathonChat chat(MarathonUpdates updates) {
        var service = new MarathonService(new MarathonCalendar(JSON, null, NOW),
                new MarathonPodiumStore(JSON, null), null, NOW);
        return new MarathonChat(service, NOW, null, null, updates);
    }

    private static Source page(String text) {
        return new Source("公开赛历", URI.create("https://sports.example/events"), LocalDate.parse("2026-12-14"), text);
    }

    @Test
    void visitorAndOwnerBothDiscoverRacesOutsideTheSnapshot(@TempDir Path folder) throws Exception {
        var token = "a".repeat(48);
        var agent = mock(RunAgentService.class);
        var calls = new AtomicInteger();
        var updates = new MarathonUpdates(NOW, 1, 1, query -> {
            calls.incrementAndGet();
            assertThat(query.from()).isEqualTo("2027-01-01");
            assertThat(query.to()).isEqualTo("2027-12-31");
            assertThat(query.searchText()).contains("2027", "马拉松").doesNotContain("值得", "私密");
            return new Lookup(List.of(page("2027秋湖马拉松将于10月17日举行。2027年春湖马拉松将于3月21日开跑，赛道平坦。"
                    + "2026年冬湖马拉松将于12月27日开跑。2027年重庆马拉松将于1月11日举办。")), List.of());
        });
        var controller = new PrivateChatController(agent, token, null, true, 10, Optional.of(chat(updates)));
        var store = new ConversationStore(folder.toString(), JSON);
        var client = WebTestClient.bindToController(controller, new ConversationController(store, controller, token)).build();
        client.post().uri("/api/v1/chat").bodyValue(Map.of("message", QUESTION, "context", Map.of("city", "私密城市"))).exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.content").value(String.class, content ->
                        assertThat(content).contains("重庆马拉松", "厦门马拉松", "2027-01-10", "sports.example", "报名", "平坦")
                                .containsSubsequence("春湖马拉松", "2027-03-21", "秋湖马拉松", "2027-10-17")
                                .doesNotContain("2026-12-27", "2027-01-11", "未来三个月", "正在报名"));
        String id = UUID.randomUUID().toString();
        String turn = UUID.randomUUID().toString();
        client.post().uri("/api/v1/conversations/" + id + "/turns")
                .headers(headers -> headers.setBearerAuth(token))
                .bodyValue(Map.of("message", "2027年有哪些全马值得报名？", "clientTurnId", turn, "create", true))
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.answer").value(String.class, content ->
                        assertThat(content).contains("春湖马拉松", "秋湖马拉松", "sports.example"));
        assertThat(store.findTurn(id, turn).answer()).contains("春湖马拉松");
        assertThat(calls).hasValue(2);
        verifyNoInteractions(agent);
    }

    @Test
    void emptyDistantMonthChecksScopeAndEvidenceAndCachesOnlyPublicResults() {
        var calls = new AtomicInteger();
        var chat = chat(new MarathonUpdates(NOW, 1, 1, query -> {
            calls.incrementAndGet();
            assertThat(query.searchText()).contains("2027年3月", "半马").doesNotContain("私密");
            return new Lookup(List.of(page("2027年3月21日，青溪半程马拉松将鸣枪开跑。"
                    + "2027年3月15日，青山马拉松将开跑。2027海湾半马将于4月1日举行。"
                    + "2027年山谷半马将于3月12日开启报名。2027年北湖半马原定3月18日开跑，现已取消。"
                    + "2027年西湖半马将于3月15日举行。2027年西湖半马将于3月16日举行。"
                    + "2027年南湖半马将于3月32日举行。")), List.of());
        }));
        for (boolean owner : List.of(false, true)) {
            var result = chat.query("明年3月有哪些半马？私密说明", AdviceContext.NONE, owner).orElseThrow();
            assertThat(result.content()).contains("青溪半程马拉松", "2027-03-21", "sports.example")
                    .doesNotContain("青山", "海湾", "山谷", "北湖", "西湖", "南湖", "没有匹配", "未来三个月");
        }
        assertThat(calls).hasValue(1);
    }

    @Test
    void failureKeepsLocalCandidatesAndDoesNotClaimAbsence() {
        var chat = chat(new MarathonUpdates(NOW, 1, 1, query -> { throw new IllegalStateException("private"); }));
        var result = chat.query(QUESTION, AdviceContext.NONE, false).orElseThrow();
        assertThat(result.content()).contains("重庆马拉松", "暂时不可用").doesNotContain("private", "未来三个月");
        assertThat(result.evidenceOutcome()).isEqualTo(MarathonChat.EvidenceOutcome.PARTIAL);
        assertThat(chat(null).query(QUESTION, AdviceContext.NONE, false).orElseThrow().content())
                .contains("2027-01-10").doesNotContain("2026-12-27", "2026-12-20");
    }

    @Test
    void searchesFiveTopicsWithinOneRoundAndCombinesSeparateCitationsEvenIfOneTimesOut() {
        var calls = new AtomicInteger();
        var http = WebClient.builder().exchangeFunction(request -> {
            int attempt = calls.incrementAndGet();
            if (attempt == 1) return Mono.error(new java.util.concurrent.TimeoutException());
            var page = attempt == 2
                    ? Map.of("url", "https://city.example/date", "title", "春湖马拉松2027年3月21日7点半鸣枪", "content", "赛讯")
                    : Map.of("url", "https://news.example/course", "title", "赛事介绍",
                            "content", "2027年春湖马拉松赛道平坦，采用抽签方式。2027年海风马拉松获世界田联金标认证。");
            return Mono.just(ClientResponse.create(HttpStatus.OK).headers(h -> h.setContentType(MediaType.APPLICATION_JSON))
                    .body(JSON.writeValueAsString(Map.of("results", List.of(page)))).build());
        }).build();
        var client = new MarathonUpdatesClient("synthetic", prompt -> { throw new AssertionError("no model"); },
                ObservationRegistry.NOOP, http, false);
        var chat = chat(new MarathonUpdates(NOW, 1, 1, query -> {
            assertThat(CalendarDiscovery.searches(query)).hasSize(5).doesNotHaveDuplicates()
                    .allSatisfy(terms -> assertThat(terms).contains("2027", "马拉松").doesNotContain("私密", "住址"));
            var lookup = client.lookup(query);
            assertThat(lookup.sources()).hasSize(2);
            return lookup;
        }));
        for (int i = 0; i < 2; i++) {
            var answer = chat.query(QUESTION + " 私密备注", new AdviceContext("住址", null), false).orElseThrow();
            assertThat(answer.content()).containsOnlyOnce("春湖马拉松").contains("city.example/date", "news.example/course",
                    "2027-03-21", "平坦", "抽签", "海风马拉松", "赛期待核实", "世界田联金标");
        }
        assertThat(calls).hasValue(5);
    }

    @Test
    void completeFreshCalendarAndInvalidQueriesDoNotSpendSearchQuota() {
        var calendar = mock(MarathonService.class);
        var local = new MarathonCalendar(JSON, null, NOW).query(null, "2027-01", null, null, null, false, false);
        when(calendar.calendarList(isNull(), isNull(), eq(false), isNull(), any())).thenReturn(
                new MarathonData.CalendarResult(MarathonData.Status.READY, local.events(), NOW.instant(), LocalDate.parse("2027-12-31")));
        var updates = new MarathonUpdates(NOW, 1, 1, query -> { throw new AssertionError("unexpected search"); });
        var chat = new MarathonChat(calendar, NOW, null, null, updates);
        assertThat(chat.query("明年1月有哪些马拉松？", AdviceContext.NONE, false).orElseThrow().content()).contains("重庆马拉松");
        for (String invalid : List.of("明年13月有哪些马拉松？", "去年有哪些半马？", "明年国内有哪些马拉松？")) {
            assertThat(chat.query(invalid, AdviceContext.NONE, false).orElseThrow().evidenceOutcome())
                    .isEqualTo(MarathonChat.EvidenceOutcome.NEEDS_DETAILS);
        }
    }

    @Test
    void scopesSearchToExplicitCityAndRejectsWrongPlaceAndRegistrationDates() {
        var chat = chat(new MarathonUpdates(NOW, 1, 1, query -> {
            assertThat(query.searchText()).contains("重庆", "2027年4月").doesNotContain("私密");
            return new Lookup(List.of(page("2027年重庆江畔半马将于4月11日鸣枪。2027年春湖半马将于4月18日鸣枪。"
                    + "2027年重庆北湖半马比赛时间待定，4月1日开始报名。")), List.of());
        }));
        var answer = chat.query("明年4月重庆有哪些半马？", new AdviceContext("私密", null), false).orElseThrow();
        assertThat(answer.content()).contains("重庆江畔半马", "2027-04-11").doesNotContain("春湖", "北湖", "2027-04-01");
    }

    @Test
    void tableRowsKeepSeparateDatesAndNeverUseRegistrationOrPublicationAsRaceDay() {
        var query = CalendarDiscovery.query(new MarathonCalendar.Window(LocalDate.parse("2027-01-01"),
                LocalDate.parse("2027-12-31")), null, null, false, null, List.of(), true);
        var sources = List.of(
                new Source("2027年马拉松赛历", URI.create("https://reports.example/calendar"), null, """
                        | 日期 | 赛事 | 地点 |
                        | 3月21日 | 江城马拉松 | 江城 |
                        | 2027-04-18 | 湖畔马拉松 | 湖畔 |
                        | 2026-04-11 | 旧城马拉松 | 旧城 |
                        """),
                new Source("2027年报名日期", URI.create("https://reports.example/entry"), null, "山城马拉松 3月10日"),
                new Source("2027年梅林马拉松将于3月21日举行", URI.create("http://unsafe.example/item"), null, "摘要"),
                new Source("2027年古城马拉松将于5月1日举行", URI.create("https://reports.example/future"),
                        LocalDate.parse("2027-01-01"), "摘要"),
                page("2027年北城马拉松将于3月15日举行发布会。2027年南城马拉松将于3月17日开启报名。"));
        var answer = CalendarDiscovery.answer(query, sources, LocalDate.parse("2026-12-16"));
        assertThat(answer.content()).containsSubsequence("江城马拉松", "2027-03-21", "湖畔马拉松", "2027-04-18")
                .doesNotContain("山城", "旧城", "梅林", "古城", "北城", "南城");
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 4})
    void emptySearchAndUnavailableSearchHaveDistinctStreamingTerminals(int month) {
        var agent = mock(RunAgentService.class);
        var updates = new MarathonUpdates(NOW, 2, 1, query -> {
            if (query.from().getMonthValue() == 4) throw new IllegalStateException("private");
            assertThat(CalendarDiscovery.searches(query)).hasSize(1);
            return new Lookup(List.of(), List.of());
        });
        var controller = new PrivateChatController(agent, "a".repeat(48), null, true, 10, Optional.of(chat(updates)));
        var client = WebTestClient.bindToController(controller).build();
        client.post().uri("/api/v1/chat").accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue(Map.of("message", "明年" + month + "月有哪些马拉松？")).exchange()
                .expectStatus().isOk().expectBody(String.class).value(body -> assertThat(body)
                        .contains("event:done", month == 3 ? "公开检索未找到" : "暂时不可用")
                        .doesNotContain("event:error", "private", "未来三个月"));
        verifyNoInteractions(agent);
    }

    @Test
    void separatesBriefingAndRegistrationDatesFromTheStartAndMergesBankSponsoredNames() {
        var news = new Source("今日14时报名开启 春湖马拉松2027年3月21日7点半鸣枪",
                URI.create("https://news.example/announcement"), LocalDate.parse("2026-12-14"),
                "12月14日上午，2027示例银行春湖马拉松（以下简称“春马”）新闻通气会举行。"
                        + "组委会宣布：2027示例银行春湖马拉松将于2027年3月21日7点30分鸣枪起跑，"
                        + "赛事报名通道将于2026年12月14日下午2点开启。");
        var chat = chat(new MarathonUpdates(NOW, 1, 1, query -> new Lookup(List.of(news,
                page("2027年春湖马拉松获世界田联金标认证。12月15日，2027江城马拉松新闻通气会举行。"
                        + "2027示例银行晚湖马拉松将于2027年4月18日鸣枪，报名将于2026年12月16日启动。")), List.of())));
        assertThat(chat.query(QUESTION, AdviceContext.NONE, false).orElseThrow().content())
                .containsOnlyOnce("春湖马拉松").contains("2027-03-21", "2027-04-18", "世界田联金标", "晚湖马拉松")
                .doesNotContain("江城马拉松", "2027-12-14", "2027-12-15", "示例银行");
    }
}
