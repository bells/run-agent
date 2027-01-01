package cn.watsonzhu.runagent.marathon;

import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static cn.watsonzhu.runagent.marathon.MarathonUpdates.*;
import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class RaceReportEvidenceTest {
    static final LocalDate DAY = LocalDate.of(2027, 1, 1);
    static final String NAME = "粤港澳大湾区女子半程马拉松";
    static final String OPEN = "1月1日,2027" + NAME + "鸣枪开跑。";
    static final String RESULTS = "被称为“晨星”的选手林甲以1小时14分23秒（净成绩）获得冠军；"
            + "被大家称作“快跑者”的王乙以1小时16分35秒（净成绩）获得第二。"
            + "林甲 王乙 曾经的“晨跑者”，2026年转型职业马拉松选手的周丙以1小时17分10秒（净成绩）获得第三名。";

    private static Source source(String body) {
        return new Source("元旦快讯", URI.create("https://sports.example/news"), DAY, body);
    }

    @Test
    void resolvesAbbreviationAndKeepsTimingBasisAndWomenOnlyGroup() {
        var t = RaceReport.target("今天上午粤港澳女子马拉松的排名", List.of(), null, DAY, s -> List.of(), s -> false);
        var query = Query.report(t.name(), 2027, t.day(), MarathonChat.project(t.name()), null,
                t.request().focus(), t.request().category());
        assertThat(query.report().webSearch(query)).contains(NAME);
        assertThat(query.report().newsSearch(query)).isEqualTo("粤港澳女子马拉松 2027年1月1日 女子冠军 前三 成绩 赛报");
        assertThat(RaceReport.answer(query, List.of(source(OPEN + RESULTS)), DAY).content())
                .contains(NAME, "女子半程", "第一名：林甲，1:14:23（净成绩）", "第二名：王乙，1:16:35（净成绩）",
                        "第三名：周丙，1:17:10（净成绩）").doesNotContain("男子", "职业", "全程");
    }

    @Test
    void onlyResolvesUnknownDistanceWithNamedUnambiguousEvidence() {
        var q = Query.report("青溪马拉松", 2027, DAY, null, null, RaceReport.Focus.RESULTS, "Women");
        String half = "1月1日2027青溪半程马拉松开跑。女子冠军林甲，成绩1:19:02。";
        assertThat(RaceReport.answer(q, List.of(source(half)), DAY).content()).contains("女子半程", "林甲");
        for (String bad : List.of("1月1日2027青溪马拉松。半马女子冠军林甲，成绩1:19:02。",
                half.replace("女子", ""), half + "2026年青溪半马冠军林乙。", half + "全马也已结束。",
                half.replace("青溪", "青湖"), half.replace("1月1日", "1月2日"))) {
            assertThat(RaceReport.answer(q, List.of(source(bad)), DAY).content()).as(bad).doesNotContain("林甲");
        }
        var full = Query.report("青溪马拉松", 2027, DAY, "全马", null, RaceReport.Focus.RESULTS, null);
        assertThat(RaceReport.answer(full, List.of(source(half)), DAY).content()).doesNotContain("林甲");
    }
    private static final Query Q = Query.report(NAME, 2027, DAY, "半马", null, RaceReport.Focus.RESULTS, "Women");
    private static final String PROSE = "女子组冠军由江小雨摘得,完赛用时1小时14分23秒。";
    private static final String VALID = """
            {"findings":[{"sentence":0,"runner":"江小雨","rank":1,"time":"1小时14分23秒"}]}
            """;

    private static RaceReport.Budget budget(ChatModel model, WebClient http, int milliseconds) {
        var client = new MarathonUpdatesClient("test", model, ObservationRegistry.NOOP, http, false);
        return new RaceReport.Budget(client, () -> true, System.nanoTime() + milliseconds * 1_000_000L);
    }

    private static ChatResponse completion(String json) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(json))));
    }

    @Test
    void oneModelCallOnlyForUnresolvedSentencesAndOnlyForVerifiableBindings(CapturedOutput out) {
        var calls = new AtomicInteger();
        var budget = budget(prompt -> {
            calls.incrementAndGet();
            assertThat(prompt.getUserMessage().getText()).contains(PROSE.substring(0, PROSE.length() - 1)).doesNotContain("sports.example");
            assertThat(prompt.getOptions().getMaxTokens()).isEqualTo(650);
            return completion(VALID);
        }, WebClient.create(), 10000);
        var sources = List.of(source(OPEN + PROSE));
        var audit = new RaceReportAudit("replay");
        assertThat(RaceReport.answer(Q, sources, DAY, audit, budget).content()).contains("第一名：江小雨，1:14:23");
        assertThat(out.getAll()).contains("model=SUCCESS modelRows=1", "accepted=1", "modelElapsedMs=", "modelTokens=UNKNOWN").doesNotContain("江小雨", "https://sports.example");
        RaceReport.answer(Q, List.of(source(OPEN + RESULTS)), DAY, new RaceReportAudit(null), budget);
        RaceReport.answer(Q, List.of(source(OPEN.replace("2027", "2025") + PROSE)), DAY, new RaceReportAudit(null), budget);
        RaceReport.answer(Q, sources, DAY, new RaceReportAudit(null), new RaceReport.Budget(budget.client(), () -> false, Long.MAX_VALUE));
        RaceReport.answer(Q, sources, DAY, new RaceReportAudit(null), new RaceReport.Budget(budget.client(), () -> true, 0));
        assertThat(calls).hasValue(1);
    }

    @Test
    void fabricatedOrMalformedFindingsNeverBecomeRankedRows() {
        for (String json : List.of(VALID.replace("江小雨", "小雨"), VALID.replace("江小雨", "林甲"),
                VALID.replace("14分", "13分"), VALID.replace("rank\":1", "rank\":2"), VALID.replace(":0", ":7"),
                "{\"findings\":[null]}", "invalid")) {
            var budget = budget(prompt -> completion(json), WebClient.create(), 8000);
            var reply = RaceReport.answer(Q, List.of(source(OPEN + PROSE)), DAY, new RaceReportAudit(null), budget);
            assertThat(reply.content()).contains("报道原文").doesNotContain("总榜第一名", "总榜第二名", "林甲");
        }
    }

    @Test
    void boundedTimeoutKeepsDeterministicRows() {
        var budget = budget(prompt -> {
            try { Thread.sleep(3000); } catch (InterruptedException cancelled) { Thread.currentThread().interrupt(); }
            return completion(VALID);
        }, WebClient.create(), 1050);
        var audit = new RaceReportAudit(null);
        var reply = RaceReport.answer(Q, List.of(source(OPEN + PROSE + "女子亚军林乙，成绩1:16:02。")), DAY, audit, budget);
        assertThat(reply.content()).contains("第二名：林乙").doesNotContain("第一名：江小雨");
        assertThat(audit.model).isEqualTo("TIMEOUT");
    }

    @Test
    void onlyCitedPublisherAndMatchingCaptionCanAttachPhoto(CapturedOutput out) {
        var calls = new AtomicInteger();
        String url = "https://cdn.xkb.com.cn/webpic/W0202701/W020270101/W020270101123456789012.jpg";
        String box = "<div class='app_image_container'><img class='app_image' src='" + url
                + "'><p class='imagenote'>林甲</p></div>";
        var http = WebClient.builder().exchangeFunction(req -> {
            calls.incrementAndGet();
            assertThat(req.url().toString()).isEqualTo("https://www.xkb.com.cn/articleDetail/123");
            assertThat(req.headers().containsHeader("Authorization")).isFalse();
            return Mono.just(ClientResponse.create(HttpStatus.OK).body("<div class='docContentBox'>" + box
                    + box.replace("林甲", "周丙").replace(".jpg", ".jpg?tracking=1")
                    + box.replace("林甲", "王乙").replace("cdn.xkb.com.cn", "evil.example")
                    + "</div>" + box.replace("林甲", "王乙")).build());
        }).build();
        var budget = budget(prompt -> { throw new AssertionError(); }, http, 5000);
        for (String link : List.of("https://www.xkb.com.cn/articleDetail/123", "https://www.xkb.com.cn.evil.example/articleDetail/123",
                "https://www.xkb.com.cn/articleDetail/123?secret=abc")) {
            var src = new Source("快讯", URI.create(link), DAY, OPEN + RESULTS);
            String answer = RaceReport.answer(Q, List.of(src), DAY, new RaceReportAudit("test"), budget).content();
            if (link.endsWith("cn/articleDetail/123")) assertThat(answer).containsOnlyOnce("![赛报照片·林甲](" + url + ")");
            else assertThat(answer).doesNotContain("![");
            assertThat(answer).doesNotContain("照片·王乙", "照片·周丙");
        }
        assertThat(calls).hasValue(1);
        assertThat(out.getAll()).contains("photos=1").doesNotContain("secret=abc", "林甲", "articleDetail/123");
    }

    @Test
    void countsSameChannelAndCrossChannelDuplicatesAndInvalidCandidates(CapturedOutput out) {
        var s = source(OPEN + RESULTS);
        var copy = new Source("标题", URI.create("https://sports.example/news?utm_source=tracking"), DAY, OPEN, "REPORT_WEB");
        var invalid = new Source("标题", null, DAY, "invalid", "REPORT_NEWS");
        var blank = new Source("", URI.create("https://empty.example/post"), DAY, "");
        RaceReport.answer(Q, List.of(s, s, copy, invalid, blank), DAY, new RaceReportAudit("audit"),
                new RaceReport.Budget(null, () -> false, 0));
        assertThat(out.getAll()).contains("candidates=5 duplicates=2 unique=2 accepted=1 rejected=2",
                "INVALID_URL=1", "EMPTY_EXCERPT=1", "sourceId=", "decision=DUPLICATE").doesNotContain("utm_source", "王乙");
    }

    @Test
    void refusesAmbiguousDistancesAndUnsafeGroupInheritance(CapturedOutput out) {
        var offline = budget(prompt -> { throw new AssertionError(); }, WebClient.create(), 5000);
        for (String body : List.of(OPEN + "闺蜜组冠军林甲，成绩1:14:23。",
                OPEN + "男女混合组。冠军林甲，成绩1:14:23。",
                OPEN + "女子组第10名由林甲摘得，完赛用时1:14:23。",
                OPEN + "女子冠军并非林甲，成绩1:14:23。",
                OPEN + "当天还有青溪马拉松。女子冠军林甲，成绩1:14:23。")) {
            var result = RaceReport.answer(Q, List.of(source(body)), DAY, new RaceReportAudit("unsafe"), offline);
            assertThat(result.content()).as(body).doesNotContain("林甲");
        }
        var unknown = Query.report("青溪马拉松", 2027, DAY, null, null, RaceReport.Focus.RESULTS, "Women");
        var half = source("1月1日2027青溪半马。女子冠军林甲，成绩1:19:02。");
        var full = new Source("快讯", URI.create("https://other.example/report"), DAY,
                "1月1日2027青溪马拉松。女子冠军林乙，成绩2:34:56。");
        assertThat(RaceReport.answer(unknown, List.of(half, full), DAY, new RaceReportAudit("distance"), offline).content())
                .contains("请确认").doesNotContain("林甲", "林乙");
        assertThat(out.getAll()).contains("AMBIGUOUS_DISTANCE=2", "UNSUPPORTED_DIVISION", "MULTIPLE_EVENTS");
    }

    @Test
    void articleUnavailableKeepsAllVerifiedResults() {
        var http = WebClient.builder().exchangeFunction(req -> Mono.just(ClientResponse.create(HttpStatus.FOUND)
                .header("Location", "https://untrusted.example/").build())).build();
        var budget = budget(prompt -> { throw new AssertionError(); }, http, 5000);
        var audit = new RaceReportAudit(null);
        var src = new Source("快讯", URI.create("https://www.xkb.com.cn/articleDetail/123"), DAY, OPEN + RESULTS);
        assertThat(RaceReport.answer(Q, List.of(src), DAY, audit, budget).content())
                .contains("林甲", "王乙", "周丙").doesNotContain("![", "untrusted");
        assertThat(audit.photoStatus).isEqualTo("UNAVAILABLE");
    }
}
