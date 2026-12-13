package cn.watsonzhu.runagent.marathon;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import static cn.watsonzhu.runagent.marathon.MarathonUpdates.*;
import static org.assertj.core.api.Assertions.assertThat;

class AthletePlacingTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-13T03:00:00Z"), ZoneOffset.UTC);
    private static final LocalDate DAY = LocalDate.parse("2026-12-12");
    private static final Query RANK = new Query(Kind.ATHLETE_RESULT, "林小舟", 2026, DAY, DAY, null,
            List.of(), List.of(), Set.of(Fact.RANK));
    private static final String REPORT = "12月12日，2026云河马拉松赛场上，林小舟，以1小时18分07秒（具体以官方为准）的净成绩获得半程马拉松女子组亚军；冠军由周小雨夺得。";

    @Test
    void generalSearchComplementsNewsAndOneExtractionServesBothRoles() {
        var calls = new AtomicInteger();
        var extracts = new AtomicInteger();
        var http = WebClient.builder().exchangeFunction(request -> {
            String response = calls.incrementAndGet() == 1 ? "{\"results\":[]}" : """
                    {"results":[{"title":"2026云河马拉松","url":"https://sports.example/race","content":"%s"}]}
                    """.formatted(REPORT);
            return Mono.just(ClientResponse.create(HttpStatus.OK).header("Content-Type", "application/json")
                    .body(response).build());
        }).build();
        ChatModel model = prompt -> {
            extracts.incrementAndGet();
            return new ChatResponse(List.of(new Generation(new AssistantMessage("""
                    {"findings":[{"source":0,"fact":"RANK","value":"2","race":"云河马拉松","date":"2026-12-12","quote":"%s"}]}
                    """.formatted(REPORT)))));
        };
        var client = new MarathonUpdatesClient("test", model, ObservationRegistry.NOOP, http, false);
        var updates = new MarathonUpdates(CLOCK, 1, 1, client::lookup);
        String reply = updates.answer(RANK, false);
        assertThat(reply).startsWith("没有夺冠").contains("2026-12-12", "云河马拉松", "女子半马", "林小舟",
                "亚军", "1:18:07", "周小雨", "https://sports.example/race");
        assertThat(updates.answer(RANK, true)).isEqualTo(reply);
        assertThat(calls).hasValue(2);
        assertThat(extracts).hasValue(1);
    }

    @Test
    void aDatedReportStillSuppliesThePlacingWhenTheModelOmitsTheQuote() {
        String article = "本地体育新闻 12月12日，江北市2026云河马拉松赛场上，来自江北的林小舟，"
                + "以1小时18分07秒（具体以官方为准）的净成绩获得半程马拉松女子组亚军；冠军由体育教师周小雨夺得，用时1小时17分09秒。";
        for (String report : List.of(article, article.replace("（具体以官方为准）的净成绩", "的净成绩（具体以官方公布为准）"))) {
            var updates = new MarathonUpdates(CLOCK, 1, 1, q -> new Lookup(List.of(
                    new Source("赛报", URI.create("https://sports.example/race"), DAY, report)), List.of()));
            assertThat(updates.answer(RANK, false)).startsWith("没有夺冠").contains("云河马拉松", "女子半马",
                    "亚军", "1:18:07", "周小雨", "https://sports.example/race");
        }
        for (String report : List.of(article.replace("12月12日", "12月11日"), article.replace("2026", "2025"),
                article.replace("林小舟", "林小舟的队友周小雨"), article.replace("获得", "有望获得"),
                article.replace("林小舟", "林小舟在另一场江北马拉松"))) {
            var updates = new MarathonUpdates(CLOCK, 1, 1, q -> new Lookup(List.of(
                    new Source("赛报", URI.create("https://sports.example/race"), DAY, report)), List.of()));
            assertThat(updates.answer(RANK, false)).as(report).contains("无法确认");
        }
    }

    @Test
    void conflictingReportsDoNotProduceAVerdict() {
        String other = "2026年12月12日云河马拉松，林小舟获得女子半马冠军。";
        var updates = new MarathonUpdates(CLOCK, 1, 1, q -> new Lookup(List.of(
                new Source("赛报", URI.create("https://sport.example/a"), DAY, REPORT),
                new Source("赛报", URI.create("https://sport.example/b"), DAY, other)),
                List.of(new Finding(0, Fact.RANK, "2", "云河马拉松", DAY, REPORT),
                        new Finding(1, Fact.RANK, "1", "云河马拉松", DAY, other))));
        assertThat(updates.answer(RANK, true)).contains("暂无法确认").doesNotStartWith("没有夺冠");
    }
}
