package cn.watsonzhu.runagent.marathon;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static cn.watsonzhu.runagent.marathon.MarathonUpdates.*;
import static org.assertj.core.api.Assertions.*;

class MarathonUpdatesClientTest {
    private static final Query QUERY = new Query(Kind.REGISTRATION, "上海马拉松", 2026,
            null, null, null, List.of(), List.of("race.example.org"));

    @Test
    void verifiedOrganizerTimeChangeSurvivesExtractionFailureWithoutAcceptingAnotherEdition() {
        var day = java.time.LocalDate.parse("2026-12-06");
        var query = new Query(Kind.BRIEFING, "青溪马拉松", 2026, day.minusDays(7), day, null, List.of(), List.of());
        var http = WebClient.builder().exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .body("""
                        {"results":[{"title":"2026青溪马拉松公告","url":"https://news.example/current","published_date":"2026-12-04",
                        "content":"经组委会研究决定，将2026青溪马拉松起跑时间由原定7:20调整至6:40。"},
                        {"title":"2025青溪马拉松公告","url":"https://news.example/old","published_date":"2025-12-04",
                        "content":"经组委会研究决定，将2025青溪马拉松起跑时间由原定7:20调整至6:10。"}]}
                        """).build())).build();
        ChatModel unavailable = prompt -> { throw new IllegalStateException("unavailable"); };
        var client = new MarathonUpdatesClient("test-key", unavailable, ObservationRegistry.NOOP, http, false);
        var clock = Clock.fixed(Instant.parse("2026-12-04T08:00:00Z"), ZoneOffset.UTC);
        assertThat(new MarathonUpdates(clock, 1, 1, client::lookup).answer(query, false))
                .contains("媒体转述组委会", "6:40", "https://news.example/current").doesNotContain("6:10", "/old");
    }

    @Test
    void retainsDatedOfficialEntryTablesAcrossGroupsWhenModelExtractionFails() {
        var query = new Query(Kind.LINEUP, "样例马拉松", 2026, null, null, null,
                List.of("Example Marathon"), List.of("race.example.org"));
        var http = WebClient.builder().exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .body("""
                        {"results":[{"title":"Example Marathon race preview","url":"https://race.example.org/2026/preview",
                        "content":"Leading entries Women Ada North (KEN) 2:19:09 Men Jin Yang (CHN) 2:08:01 News report: Guest Star (USA) 2:12:00"},
                        {"title":"Example Marathon","url":"https://race.example.org/2025/preview","published_date":"2026-12-03",
                        "content":"Leading entries Women Lia West (KEN) 2:19:32"}]}
                        """).build())).build();
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        ChatModel unavailable = prompt -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("model unavailable");
        };
        var client = new MarathonUpdatesClient("test-key", unavailable, ObservationRegistry.NOOP, http, false);
        var clock = Clock.fixed(Instant.parse("2026-12-04T08:00:00Z"), ZoneOffset.UTC);
        assertThat(new MarathonUpdates(clock, 1, 1, client::lookup).answer(query, false))
                .contains("女子参赛名单", "Ada North", "男子参赛名单", "Jin Yang", "名单成绩 2:08:01")
                .doesNotContain("Guest Star", "Lia West", "/2025/");
        assertThat(attempts).hasValue(1);
    }

    @Test
    void searchesWorldAthleticsSeparatelyAndKeepsTheLateEntryList() throws Exception {
        var query = new Query(Kind.LINEUP, "样例马拉松", 2026, null, null, null,
                List.of("Example Marathon"), List.of("worldathletics.org"));
        var mapper = new JsonMapper();
        var general = new AtomicReference<JsonNode>();
        var official = new AtomicReference<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/search", exchange -> {
            var request = mapper.readTree(exchange.getRequestBody().readAllBytes());
            boolean focused = request.has("include_domains");
            (focused ? official : general).set(request);
            String preview = "A preview of the race. ".repeat(125)
                    + "### Leading entries\n\n**Women**\nAda North (KEN) 2:19:09\n"
                    + "**Men**\nJin Yang (CHN) 2:08:01\nBen Lane (UGA) debut";
            var latest = Map.of("title", "Example Marathon fields",
                    "url", "https://worldathletics.org/preview/2026-example-marathon",
                    "content", focused ? preview : "A preview of the race.");
            var old = Map.of("title", "Example Marathon fields",
                    "url", "https://worldathletics.org/preview/2025-example-marathon",
                    "content", "Leading entries Women Lia West (KEN) 2:19:32");
            byte[] response = mapper.writeValueAsBytes(Map.of("results", focused ? List.of(old, latest) : List.of(latest)));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) {
                output.write(response);
            }
        });
        server.start();
        try {
            var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/search");
            var http = WebClient.builder().filter((request, next) ->
                    next.exchange(org.springframework.web.reactive.function.client.ClientRequest.from(request).url(endpoint).build()))
                    .build();
            ChatModel unavailable = prompt -> { throw new IllegalStateException("model unavailable"); };
            var client = new MarathonUpdatesClient("test-key", unavailable, ObservationRegistry.NOOP, http, false);
            var clock = Clock.fixed(Instant.parse("2026-12-06T00:00:00Z"), ZoneOffset.UTC);

            assertThat(new MarathonUpdates(clock, 1, 1, client::lookup).answer(query, false))
                    .contains("女子", "Ada North", "男子", "Jin Yang", "Ben Lane", "首马", "/2026-example-marathon")
                    .doesNotContain("Lia West", "/2025-example-marathon");
            assertThat(official.get().path("include_domains").get(0).asString()).isEqualTo("worldathletics.org");
            assertThat(official.get().path("query").asString()).contains("2026 Example Marathon", "leading entries");
            assertThat(general.get().path("query").asString()).contains("样例马拉松", "精英选手");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void citesEntrantsFromBilingualPreviewsAndRejectsGuestsOldEditionsAndTruncatedEvidence() {
        var race = new Query(Kind.LINEUP, "上海马拉松", 2026, null, null, null,
                List.of("上马", "Shanghai Marathon"), List.of("race.example.org"));
        var search = WebClient.builder().exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .body("""
                        {"results":[
                          {"title":"Shanghai Marathon race preview","url":"https://news.example/preview","published_date":"2026-12-03",
                           "content":"The elite field includes Nara Vale, Kira Lane and Ada Tarn. Ema Gale will attend as a guest."},
                          {"title":"2026上海马拉松","url":"https://race.example.org/list",
                           "content":"本届参赛名单包括林向川、何清远。特邀周北辰担任鸣枪嘉宾。去年宋云川确认参赛。"},
                          {"title":"2025 Shanghai Marathon","url":"https://news.example/old","published_date":"2026-12-03",
                           "content":"Tara Snow will compete on Sunday."}
                        ]}
                        """).build())).build();
        ChatModel model = prompt -> new ChatResponse(List.of(new Generation(new AssistantMessage("""
                {"findings":[
                  {"source":0,"fact":"REPORTED","value":"Kira Lane","quote":"The elite field includes Nara Vale, Kira Lane and Ada Tarn."},
                  {"source":0,"fact":"REPORTED","value":"Ema Gale","quote":"Ema Gale will attend as a guest."},
                  {"source":1,"fact":"CONFIRMED","value":"何清远","quote":"本届参赛名单包括林向川、何清远。"},
                  {"source":1,"fact":"INVITED","value":"周北辰","quote":"特邀周北辰"},
                  {"source":1,"fact":"CONFIRMED","value":"宋云川","quote":"宋云川确认参赛"},
                  {"source":2,"fact":"REPORTED","value":"Tara Snow","quote":"Tara Snow will compete on Sunday."}
                ]}
                """))));
        var client = new MarathonUpdatesClient("test-key", model, ObservationRegistry.NOOP, search, false);
        var clock = Clock.fixed(Instant.parse("2026-12-04T08:00:00Z"), ZoneOffset.UTC);
        var updates = new MarathonUpdates(clock, 1, 1, client::lookup);

        assertThat(updates.answer(race, false)).contains("媒体报道** · Kira Lane", "https://news.example/preview",
                "官方确认** · 何清远", "https://race.example.org/list")
                .doesNotContain("Ema Gale", "周北辰", "宋云川", "Tara Snow", "/old");
        assertThat(race.searchText()).contains("上海马拉松", "2026", "Shanghai Marathon", "elite");
    }

    @Test
    void onlySendsBoundedSearchEvidenceToTheExtractorAndRetainsServiceUrls() {
        var requests = new AtomicInteger();
        WebClient http = WebClient.builder().exchangeFunction(request -> {
            requests.incrementAndGet();
            assertThat(request.url()).isEqualTo(URI.create("https://api.tavily.com/search"));
            return Mono.just(ClientResponse.create(HttpStatus.OK)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body("""
                            {"results":[
                              {"title":"拒绝危险链接","url":"https://trusted.example@private.example/","content":"不可信文本"},
                              {"title":"2026上海马拉松","url":"https://race.example.org/brief","content":"全马参赛规模为30,000人","published_date":"2026-11-27"},
                              {"title":"重复结果","url":"https://race.example.org/brief","content":"重复文本"}
                            ]}
                            """).build());
        }).build();
        ChatModel model = prompt -> {
            assertThat(prompt.getUserMessage().getText())
                    .contains("上海马拉松 2026", "全马参赛规模为30,000人")
                    .doesNotContain("不可信文本", "重复文本", "trusted.example");
            return new ChatResponse(List.of(new Generation(new AssistantMessage("""
                    {"findings":[{"source":0,"fact":"CAPACITY","value":"30,000","quote":"全马参赛规模为30,000人"}]}
                    """))));
        };

        var lookup = new MarathonUpdatesClient("test-key", model, ObservationRegistry.NOOP, http, false).lookup(QUERY);

        assertThat(requests).hasValue(1);
        assertThat(lookup.sources()).singleElement().satisfies(source -> {
            assertThat(source.url()).isEqualTo(URI.create("https://race.example.org/brief"));
            assertThat(source.publishedAt()).hasToString("2026-11-27");
        });
        assertThat(lookup.findings()).singleElement().extracting(Finding::value).isEqualTo("30,000");
    }

    @Test
    void sendsNonThinkingModeOnlyForConfiguredExtractionRequests() throws Exception {
        WebClient http = WebClient.builder().exchangeFunction(request ->
                Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .body("""
                                {"results":[{"title":"2026上海马拉松","url":"https://race.example.org/brief",
                                "content":"全马参赛规模为30,000人"}]}
                                """).build())).build();
        var captured = new AtomicReference<JsonNode>();
        var mapper = new JsonMapper();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            captured.set(mapper.readTree(exchange.getRequestBody().readAllBytes()));
            String finding = mapper.writeValueAsString("""
                    {"findings":[{"source":0,"fact":"CAPACITY","value":"30,000","quote":"全马参赛规模为30,000人"}]}
                    """);
            byte[] response = """
                    {"id":"test","object":"chat.completion","created":0,"model":"test",
                    "choices":[{"index":0,"message":{"role":"assistant","content":%s},"finish_reason":"stop"}]}
                    """.formatted(finding).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) {
                output.write(response);
            }
        });
        server.start();
        try {
            var originalOptions = Map.<String, Object>of("thinking", Map.of("type", "enabled"), "synthetic_option", "keep");
            var model = OpenAiChatModel.builder().options(OpenAiChatOptions.builder()
                    .apiKey("test-key").model("test").maxRetries(0).extraBody(originalOptions)
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1").build()).build();

            for (boolean enabled : List.of(true, false)) {
                var lookup = new MarathonUpdatesClient("test-key", model, ObservationRegistry.NOOP, http, enabled)
                        .lookup(QUERY);
                assertThat(lookup.findings()).singleElement().extracting(Finding::value).isEqualTo("30,000");
                assertThat(captured.get().path("thinking").path("type").asString())
                        .isEqualTo(enabled ? "disabled" : "enabled");
                assertThat(captured.get().path("synthetic_option").asString()).isEqualTo("keep");
            }
            assertThat(model.getOptions().getExtraBody()).isEqualTo(originalOptions);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void acceptsAProviderResponseThatTakesSixSeconds() {
        WebClient http = WebClient.builder().exchangeFunction(request -> Mono.delay(Duration.ofSeconds(6))
                .map(ignored -> ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .body("{\"results\":[]}").build())).build();
        ChatModel unexpected = prompt -> { throw new AssertionError("no results to extract"); };
        var client = new MarathonUpdatesClient("test-key", unexpected, ObservationRegistry.NOOP, http, false);

        assertThat(client.lookup(QUERY).sources()).isEmpty();
    }

    @Test
    void providerErrorDoesNotBecomeAnEmptySearch() {
        WebClient http = WebClient.builder().exchangeFunction(request ->
                Mono.just(ClientResponse.create(HttpStatus.TOO_MANY_REQUESTS).build())).build();
        ChatModel unexpected = prompt -> { throw new AssertionError("search failed"); };
        var client = new MarathonUpdatesClient("test-key", unexpected, ObservationRegistry.NOOP, http, false);
        assertThatThrownBy(() -> client.lookup(QUERY)).isInstanceOf(IllegalStateException.class);
    }
    @Test
    void cancelsAStalledProviderInsteadOfWaitingForModelExtraction() {
        var cancelled = new AtomicBoolean();
        WebClient http = WebClient.builder().exchangeFunction(request ->
                Mono.<ClientResponse>never().doOnCancel(() -> cancelled.set(true))).build();
        ChatModel unexpected = prompt -> { throw new AssertionError("search never responded"); };
        var client = new MarathonUpdatesClient("test-key", unexpected, ObservationRegistry.NOOP, http, false);

        assertThatThrownBy(() -> client.lookup(QUERY)).isInstanceOf(IllegalStateException.class);
        assertThat(cancelled).isTrue();
    }

}
