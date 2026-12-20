package cn.watsonzhu.runagent.evidence;

import java.time.Instant;
import java.time.LocalTime;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import cn.watsonzhu.runagent.config.RagProperties;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.WeatherFailure;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.EvidenceStatus;
import cn.watsonzhu.runagent.rag.KnowledgeSearchService;
import cn.watsonzhu.runagent.mcp.McpCatalog;
import cn.watsonzhu.runagent.observability.SiteChatMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

class WeatherEvidenceServiceTest {
    private static final Instant NOW = Instant.parse("2026-12-19T05:21:00Z");
    private static final ForecastRequest MORNING = new ForecastRequest("深圳", ForecastRequest.Kind.WINDOW,
            ForecastRequest.Day.TOMORROW, null, null, ForecastRequest.Window.RACE_MORNING, null);

    private static final class Tools {
        final McpCatalog catalog = mock(McpCatalog.class);
        final ToolCallback search = mock(ToolCallback.class);
        final ToolCallback forecast = mock(ToolCallback.class);
        final ToolCallback air = mock(ToolCallback.class);
        final WeatherEvidenceService service;

        @SuppressWarnings("unchecked")
        Tools(Instant now, String name, String zone, String data) {
            ObjectProvider<McpCatalog> beans = mock(ObjectProvider.class);
            when(beans.getIfAvailable()).thenReturn(catalog);
            when(catalog.findTool("weather", "openmeteo_search_locations")).thenReturn(Optional.of(search));
            when(catalog.findTool("weather", "openmeteo_get_forecast")).thenReturn(Optional.of(forecast));
            when(catalog.findTool("weather", "openmeteo_get_air_quality")).thenReturn(Optional.of(air));
            when(search.call(any(), any())).thenReturn("""
                    {"results":[{"name":"%s","latitude":22.5,"longitude":114,"timezone":"%s"}]}
                    """.formatted(name, zone));
            when(forecast.call(any(), any())).thenReturn(data);
            when(air.call(any(), any())).thenReturn("{}");
            service = new WeatherEvidenceService(beans, new JsonMapper(), Clock.fixed(now, ZoneOffset.UTC));
        }
    }

    @Test
    void legacyRaceCancellationStopsForecastAfterAnInterruptSwallowingSearch() throws Exception {
        var tools = new Tools(NOW, "深圳", "Asia/Shanghai", "{}");
        var entered = new CountDownLatch(1);
        var returned = new CountDownLatch(1);
        when(tools.search.call(any(), any())).thenAnswer(call -> {
            entered.countDown();
            try {
                Thread.sleep(3000);
            } catch (InterruptedException ignored) {
                // Model a synchronous provider that clears the interrupt and returns a successful search.
            }
            returned.countDown();
            return """
                    {"results":[{"name":"深圳","latitude":22.5,"longitude":114,"timezone":"Asia/Shanghai"}]}
                    """;
        });
        var evidence = new RunningEvidenceService(mock(KnowledgeSearchService.class), tools.service, mock(RagProperties.class));
        try {
            var job = Thread.startVirtualThread(() -> {
                try {
                    evidence.weather(AdviceContext.forRacePreparation("深圳", LocalDate.parse("2026-12-20")));
                } catch (RuntimeException cancelled) {
                    // block() propagates the caller's interruption.
                }
            });
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            job.interrupt();
            job.join(2000);
            assertThat(returned.await(2, TimeUnit.SECONDS)).isTrue();
            verify(tools.forecast, after(250).never()).call(any(), any());
            verifyNoInteractions(tools.air);
        } finally {
            evidence.close();
        }
    }

    @Test
    void cancellationAfterLookupPreventsASecondToolEvenIfTheCallbackIgnoresInterrupts() {
        var tools = new Tools(NOW, "深圳", "Asia/Shanghai", "{}");
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        when(tools.search.call(any(), any())).thenAnswer(call -> {
            cancelled.set(true);
            return """
                    {"results":[{"name":"深圳","latitude":22.5,"longitude":114,"timezone":"Asia/Shanghai"}]}
                    """;
        });
        assertThat(tools.service.read(MORNING, cancelled::get).card().failure()).isEqualTo(WeatherFailure.TIMEOUT);
        verifyNoInteractions(tools.forecast, tools.air);
    }

    @Test
    void pausedSkipsLegacyRaceAndPlannedWeatherTogether() {
        var tools = new Tools(NOW, "深圳", "Asia/Shanghai", "{}");
        var metrics = new SimpleMeterRegistry();
        var evidence = new RunningEvidenceService(mock(KnowledgeSearchService.class), tools.service,
                mock(RagProperties.class), new SiteChatMetrics(metrics), true);
        try {
            assertThat(evidence.weather(new AdviceContext("深圳", null)).status()).isEqualTo(EvidenceStatus.UNAVAILABLE);
            var legacy = evidence.collect(null, AdviceContext.forRacePreparation("深圳", LocalDate.parse("2026-12-20")));
            assertThat(legacy.evidence().weather().status()).isEqualTo(EvidenceStatus.UNAVAILABLE);
            var planned = evidence.collectForecast(null, MORNING, false);
            assertThat(planned.evidence().weather().status()).isEqualTo(EvidenceStatus.UNAVAILABLE);
            assertThat(planned.forecastWindow().summary()).contains("暂不可用");
            assertThat(metrics.get("runagent.chat.forecast.plan").tags("kind", "window", "outcome", "paused")
                    .counter().count()).isEqualTo(1);
            verifyNoInteractions(tools.search, tools.forecast, tools.air);
        } finally {
            evidence.close();
        }
    }

    @Test
    void plannedDayAndRangeRequestOnlyLocalDailyMeasurements() {
        var tools = new Tools(NOW, "深圳", "Asia/Shanghai", """
                {"daily":{"time":["2026-12-20"],"temperature_2m_min":[9],"precipitation_probability_max":[0]}}
                """);
        for (String question : List.of("明天", "本周末")) {
            var request = ForecastRequest.forTurn("深圳", ForecastRequest.parse(question), null, false, null, false);
            var window = tools.service.read(request);
            assertThat(window.card().chatDays()).hasSize(question.equals("明天") ? 1 : 2);
            assertThat(window.card().validAt()).isNull();
            assertThat(window.summary()).contains("2026-12-20", "最低 9°C", "最高降水概率 0%");
            if (question.equals("本周末")) assertThat(window.summary()).contains("2026-12-19 缺测");
        }
        verify(tools.forecast, times(2)).call(contains("daily_variables"), any());
        verifyNoInteractions(tools.air);
    }

    @Test
    void skipsPastHoursAndDoesNotRetryOnForecastFailure() {
        var tools = new Tools(Instant.parse("2026-12-20T01:45:00Z"), "深圳", "Asia/Shanghai", """
                {"hourly":{"time":["2026-12-20T07:00","2026-12-20T09:00"],"temperature_2m":[3,12]}}
                """);
        var today = new ForecastRequest("深圳", MORNING.kind(), ForecastRequest.Day.TODAY, null, null,
                MORNING.window(), null);
        var current = tools.service.read(today);
        assertThat(current.card().validAt()).isEqualTo("2026-12-20T09:00");
        assertThat(current.summary()).contains("09 时气温 12°C", "10 时缺测").doesNotContain("07", "08", "3°C");
        when(tools.forecast.call(any(), any())).thenThrow(new IllegalStateException("synthetic fault"));
        var failure = tools.service.read(today);
        assertThat(failure.card().failure()).isEqualTo(WeatherFailure.FORECAST_FAILED);
        assertThat(failure.summary()).contains("暂不可用").doesNotContain("synthetic", "请确认");
        verify(tools.forecast, times(2)).call(any(), any());
        verify(tools.air).call(any(), any());
    }

    @Test
    void wholeDayOutranksTheStartTime() {
        var timing = ForecastRequest.parse("明早7点开跑，帮看深圳全天的天气", "全天");
        var request = ForecastRequest.forTurn("深圳", timing, null, true, null, false);
        assertThat(request.kind()).isEqualTo(ForecastRequest.Kind.DAY);
        assertThat(request.time()).isNull();
        assertThat(request.window()).isNull();
    }

    @Test
    void wholeWindowOutranksTheStartTimeAndSelectsTheRequestedHourWhenAvailable() {
        var timing = ForecastRequest.parse("深圳明天7点开跑，想看整个上午的天气", "整个上午");
        var morning = ForecastRequest.forTurn("深圳", timing, null, false, null, false);
        assertThat(morning.kind()).isEqualTo(ForecastRequest.Kind.WINDOW);
        assertThat(morning.window()).isEqualTo(ForecastRequest.Window.MORNING);
        var tools = new Tools(NOW, "深圳", "Asia/Shanghai", """
                {"hourly":{"time":["2026-12-20T07:00","2026-12-20T08:00","2026-12-20T09:00","2026-12-20T10:00"],
                            "temperature_2m":[8,9,10,11]}}
                """);
        var race = ForecastRequest.forTurn("深圳", ForecastRequest.parse("深圳明天9点开跑，想看整个上午的天气"),
                null, true, null, false);
        when(tools.air.call(any(), any())).thenReturn("""
                {"hourly":{"time":["2026-12-20T07:00","2026-12-20T09:00"],"european_aqi":[14,29]}}
                """);
        var result = tools.service.read(race);
        assertThat(result.summary()).contains("07、08、09、10 时", "卡片显示其中的 09 时");
        assertThat(result.card().validAt()).isEqualTo("2026-12-20T09:00");
        assertThat(result.card().europeanAqi()).isEqualTo(29);
        verify(tools.forecast).call(any(), any());
        verify(tools.air).call(any(), any());
        var sparse = new Tools(NOW, "深圳", "Asia/Shanghai", """
                {"hourly":{"time":["2026-12-20T07:00","2026-12-20T09:00"],"temperature_2m":[8,null]}}
                """).service.read(race);
        assertThat(sparse.card().validAt()).isEqualTo("2026-12-20T07:00");
        assertThat(sparse.summary()).contains("卡片显示其中的 07 时", "08、09、10 时缺测");
    }

    @Test
    void samplesRaceMorningInOneCall() {
        var tools = new Tools(NOW, "深圳市", "Asia/Shanghai", """
                {"hourly":{"time":["2026-12-19T23:00Z","2026-12-20T08:00+08:00","2026-12-20T09:00",
                    "2026-12-20T10:00","2026-12-20T13:00"],"temperature_2m":[8,9,10,11,31]}}
                """);
        var window = tools.service.read(MORNING);
        assertThat(window.summary()).contains("深圳", "2026-12-20", "07、08、09、10 时", "8–11°C", "卡片显示其中的 07 时")
                .doesNotContain("13 时", "31°C");
        assertThat(window.card().validAt()).isEqualTo("2026-12-20T07:00");
        assertThat(window.card().temperatureC()).isEqualTo(8);
        assertThat(window.card().europeanAqi()).isNull();
        verify(tools.search).call(any(), any());
        verify(tools.forecast).call(argThat(payload -> payload.contains("hourly_variables")), any());
        verify(tools.air).call(any(), any());
    }

    @Test
    void distinguishesMissingPointsFromPartialFields() {
        var tools = new Tools(NOW, "深圳", "Asia/Shanghai", """
                {"hourly":{"time":["2026-12-20T07:00","2026-12-20T08:00","2026-12-20T09:00",
                        "2026-12-20T10:00","2026-12-20T13:00"],"temperature_2m":[null,9,null,11,31],
                        "wind_speed_10m":[null,null,14,null,20]}}
                """);
        var window = tools.service.read(MORNING);
        assertThat(window.summary()).contains("07 时缺测", "08、10 时", "9–11°C", "09 时", "14 km/h")
                .doesNotContain("13 时", "31°C", "0°C");
        assertThat(window.card().validAt()).isEqualTo("2026-12-20T08:00");
        assertThat(window.card().windKph()).isNull();
        when(tools.forecast.call(any(), any())).thenReturn("""
                {"hourly":[{"time":"2026-12-20T13:00","temperature_2m":31}]}
                """);
        var missing = tools.service.read(MORNING);
        assertThat(missing.card().failure()).isEqualTo(WeatherFailure.HOUR_MISSING);
        assertThat(missing.card().validAt()).isNull();
        assertThat(missing.summary()).contains("缺测").doesNotContain("31°C");
    }

    @Test
    void rejectsTheOnlyWrongLocationAndOutOfRangeDates() {
        var wrong = new Tools(NOW, "深圳村", "Asia/Shanghai", "{}");
        assertThat(wrong.service.read(MORNING).card().failure()).isEqualTo(WeatherFailure.LOCATION_NO_MATCH);
        verifyNoInteractions(wrong.forecast, wrong.air);
        var tools = new Tools(NOW, "深圳", "Asia/Shanghai", "{}");
        for (var date : List.of("2026-12-19", "2026-12-26")) {
            var request = new ForecastRequest("深圳", MORNING.kind(), ForecastRequest.Day.ABSOLUTE,
                    LocalDate.parse(date), null, MORNING.window(), null);
            assertThat(tools.service.read(request).card().failure()).isEqualTo(WeatherFailure.OUTSIDE_WINDOW);
        }
        verifyNoInteractions(tools.forecast, tools.air);
    }

    @Test
    void localDateAndMinuteReferenceFollowPlaceClock() {
        var tools = new Tools(NOW, "洛杉矶", "America/Los_Angeles", """
                {"hourly":[{"time":"2026-12-19T15:00Z","temperature_2m":8}]}
                """);
        var request = new ForecastRequest("洛杉矶", ForecastRequest.Kind.HOUR, ForecastRequest.Day.TOMORROW,
                null, LocalTime.of(7, 45), null, null);
        var window = tools.service.read(request);
        assertThat(window.card().validAt()).isEqualTo("2026-12-19T07:00");
        assertThat(window.summary()).contains("07:45", "整点预报", "8°C");
    }

    @Test
    void avoidsMergingRepeatedHoursOrInterpretingTheSpringGapAsThree() {
        var request = new ForecastRequest("纽约", ForecastRequest.Kind.HOUR, ForecastRequest.Day.TODAY,
                null, LocalTime.of(1, 0), null, null);
        var tools = new Tools(Instant.parse("2026-11-01T04:00:00Z"), "纽约", "America/New_York", """
                {"hourly":{"time":["2026-11-01T01:00-04:00","2026-11-01T01:00-05:00"],"temperature_2m":[8,12]}}
                """);
        var window = tools.service.read(request);
        assertThat(window.summary()).contains("-04:00", "-05:00", "8°C", "12°C").doesNotContain("8–12");
        assertThat(window.card().temperatureC()).isEqualTo(8);
        when(tools.forecast.call(any(), any())).thenReturn("""
                {"hourly":{"time":["2026-11-01T01:00","2026-11-01T01:00"],"temperature_2m":[8,12]}}
                """);
        var ambiguous = tools.service.read(request);
        assertThat(ambiguous.card().failure()).isEqualTo(WeatherFailure.HOUR_MISSING);
        assertThat(ambiguous.summary()).contains("不确定");
        var spring = new Tools(Instant.parse("2026-03-08T05:00:00Z"), "纽约", "America/New_York", """
                {"hourly":[{"time":"2026-03-08T03:00","temperature_2m":14}]}
                """);
        assertThat(spring.service.read(new ForecastRequest("纽约", request.kind(), request.day(),
                null, LocalTime.of(2, 0), null, null)).card().failure()).isEqualTo(WeatherFailure.HOUR_MISSING);
    }

    @Test
    void weekendUsesOnlyRequestedLocalDaysAndSurvivesHistorySerialization() {
        for (String text : List.of("明后天周末深圳天气怎么样", "深圳本周末天气怎么样", "周六周日深圳天气怎么样",
                "明天和后天深圳天气怎么样", "这周末深圳天气如何")) {
            var weather = dailyChat(text, "2026-12-18T01:21:00Z", "2026-12-19", "2026-12-20");
            var json = new JsonMapper();
            var wire = json.writeValueAsString(weather);
            assertThat(wire).contains("dailyForecasts", "2026-12-19", "2026-12-20", "maxPrecipitationProbability")
                    .doesNotContain("validAt", "latitude", "longitude", "failure");
            assertThat(json.readValue(wire, RunningEvidenceService.Weather.class).dailyForecasts())
                    .isEqualTo(weather.dailyForecasts());
        }
    }

    @Test
    void nextWeekendCanBeBeyondSevenDaysAndSundayDoesNotReturnYesterday() {
        dailyChat("下周末深圳天气怎么样", "2026-12-21T01:00:00Z", "2027-01-02", "2027-01-03");
        dailyChat("深圳周末天气怎么样", "2026-12-19T16:20:00Z", "2026-12-20", "2026-12-20");
        dailyChat("深圳明后天天气怎么样", "2026-12-19T16:20:00Z", "2026-12-21", "2026-12-22");
    }

    private static RunningEvidenceService.Weather dailyChat(String text, String instant, String start, String end) {
        @SuppressWarnings("unchecked")
        ObjectProvider<McpCatalog> beans = mock(ObjectProvider.class);
        var catalog = mock(McpCatalog.class);
        when(beans.getIfAvailable()).thenReturn(catalog);
        var search = mock(ToolCallback.class);
        var forecast = mock(ToolCallback.class);
        when(catalog.findTool("weather", "openmeteo_search_locations")).thenReturn(Optional.of(search));
        when(catalog.findTool("weather", "openmeteo_get_forecast")).thenReturn(Optional.of(forecast));
        when(search.call(any(), any())).thenReturn("""
                {"results":[{"name":"深圳","latitude":22.5,"longitude":114,"timezone":"Asia/Shanghai"}]}
                """);
        when(forecast.call(any(), any())).thenReturn("""
                {"daily":{"time":["%s"],"temperature_2m_min":[10],"precipitation_probability_max":[0],"wind_speed_10m_max":[-1]}}
                """.formatted(start));
        var json = new JsonMapper();
        var result = new WeatherEvidenceService(beans, json, Clock.fixed(Instant.parse(instant), ZoneOffset.UTC))
                .read(new AdviceContext("北京", null).withChatHints(text));
        assertThat(result.status()).as(text).isEqualTo(RunningEvidenceService.EvidenceStatus.READY);
        assertThat(result.dailyForecasts()).hasSize(start.equals(end) ? 1 : 2);
        assertThat(result.dailyForecasts().getFirst().maxPrecipitationProbability()).isZero();
        assertThat(result.dailyForecasts().getFirst().maxWindKph()).isNull();
        if (!start.equals(end)) assertThat(result.dailyForecasts().getLast().hasMeasurements()).isFalse();
        verify(search).call(argThat(payload -> json.readTree(payload).path("name").asString().equals("深圳")), any());
        verify(forecast).call(argThat(payload -> {
            var args = json.readTree(payload);
            return start.equals(args.path("start_date").asString()) && end.equals(args.path("end_date").asString())
                    && !args.has("forecast_days") && args.has("daily_variables") && !args.has("hourly_variables");
        }), any());
        verify(catalog, never()).findTool("weather", "openmeteo_get_air_quality");
        return result;
    }

    @Test
    void reportsDistinctLowCardinalityFailuresWithoutDisclosingDetails() {
        var context = new AdviceContext("上海", LocalDateTime.parse("2026-12-06T19:00"));
        var registry = new SimpleMeterRegistry();
        var metrics = new SiteChatMetrics(registry);
        for (var weather : List.of(hourlyForecast("", "", context),
                hourlyForecast("{\"time\":\"2026-12-06T19:00\"}", "", context),
                raceForecast("其他", "{}", LocalDate.parse("2026-12-06")),
                raceForecast("深圳", "{}", LocalDate.parse("2026-12-15")))) {
            try (var turn = metrics.start()) {
                turn.bundle(new RunningEvidenceService.Bundle(new RunningEvidenceService.Evidence(
                        RunningEvidenceService.Bundle.empty().evidence().knowledge(), weather), ""));
            }
            assertThat(new JsonMapper().writeValueAsString(weather)).isEqualTo("{\"status\":\"" + weather.status() + "\"}");
        }
        for (var reason : List.of("hour_missing", "measurements_missing", "location_no_match", "outside_window")) {
            assertThat(registry.get("runagent.chat.weather.failure").tag("reason", reason).counter().count()).isEqualTo(1);
        }
    }

    @Test
    void separatesToolDiscoveryLookupForecastAndMalformedPayloadFailures() {
        @SuppressWarnings("unchecked")
        ObjectProvider<McpCatalog> beans = mock(ObjectProvider.class);
        var service = new WeatherEvidenceService(beans, new JsonMapper(), Clock.fixed(
                Instant.parse("2026-12-18T01:21:00Z"), ZoneOffset.UTC));
        var context = AdviceContext.NONE.withChatHints("深圳周末天气怎么样");
        assertThat(service.read(context).failure()).isEqualTo(WeatherFailure.CATALOG_UNAVAILABLE);
        var catalog = mock(McpCatalog.class);
        when(beans.getIfAvailable()).thenReturn(catalog);
        assertThat(service.read(context).failure()).isEqualTo(WeatherFailure.SEARCH_TOOL_MISSING);
        var search = mock(ToolCallback.class);
        when(catalog.findTool("weather", "openmeteo_search_locations")).thenReturn(Optional.of(search));
        when(search.call(any(), any())).thenThrow(new IllegalStateException("synthetic private detail"))
                .thenReturn("not-json", """
                        {"results":[{"name":"深圳","latitude":22.5,"longitude":114,"timezone":"Asia/Shanghai"}]}
                        """);
        assertThat(service.read(context).failure()).isEqualTo(WeatherFailure.SEARCH_FAILED);
        assertThat(service.read(context).failure()).isEqualTo(WeatherFailure.INVALID_RESPONSE);
        assertThat(service.read(context).failure()).isEqualTo(WeatherFailure.FORECAST_TOOL_MISSING);
        var forecast = mock(ToolCallback.class);
        when(catalog.findTool("weather", "openmeteo_get_forecast")).thenReturn(Optional.of(forecast));
        when(forecast.call(any(), any())).thenThrow(new IllegalStateException("synthetic private detail"))
                .thenReturn("{\"daily\":[]}");
        assertThat(service.read(context).failure()).isEqualTo(WeatherFailure.FORECAST_FAILED);
        assertThat(service.read(context).failure()).isEqualTo(WeatherFailure.MEASUREMENTS_MISSING);
    }

    @Test
    void usesResolvedCoordinatesAndTheRequestedHour() {
        @SuppressWarnings("unchecked")
        ObjectProvider<McpCatalog> beans = mock(ObjectProvider.class);
        McpCatalog catalog = mock(McpCatalog.class);
        when(beans.getIfAvailable()).thenReturn(catalog);
        ToolCallback search = mock(ToolCallback.class);
        ToolCallback forecast = mock(ToolCallback.class);
        when(catalog.findTool("weather", "openmeteo_search_locations")).thenReturn(Optional.of(search));
        when(catalog.findTool("weather", "openmeteo_get_forecast")).thenReturn(Optional.of(forecast));
        ToolCallback air = mock(ToolCallback.class);
        when(catalog.findTool("weather", "openmeteo_get_air_quality")).thenReturn(Optional.of(air));
        when(air.call(any(), any())).thenReturn("""
                {"hourly":[{"time":"2026-11-20T19:00","european_aqi":42}]}
                """);
        when(search.call(any(), any())).thenReturn("""
                {"results":[{"name":"上海","latitude":31.2,"longitude":121.5,"timezone":"Asia/Shanghai","population":24874500},
                {"name":"上海","latitude":29.3,"longitude":121.1,"timezone":"Asia/Shanghai","population":null}]}
                """);
        when(forecast.call(any(), any())).thenReturn("""
                {"hourly":[{"time":"2026-11-20T18:00","temperature_2m":18.1,"precipitation_probability":0},
                {"time":"2026-11-20T19:00","temperature_2m":17.5,"precipitation_probability":30,"wind_speed_10m":20,"wind_gusts_10m":34,"weather_code":61}]}
                """);
        var weather = new WeatherEvidenceService(beans, new JsonMapper(),
                Clock.fixed(Instant.parse("2026-11-20T09:00:00Z"), ZoneOffset.UTC))
                .read(new AdviceContext("上海", LocalDateTime.parse("2026-11-20T19:15")));
        assertThat(weather.status()).isEqualTo(RunningEvidenceService.EvidenceStatus.READY);
        assertThat(weather.validAt()).isEqualTo("2026-11-20T19:00");
        assertThat(weather.temperatureC()).isEqualTo(17.5);
        assertThat(weather.precipitationProbability()).isEqualTo(30);
        assertThat(weather.windKph()).isEqualTo(20);
        assertThat(weather.gustKph()).isEqualTo(34);
        assertThat(weather.weatherCode()).isEqualTo(61);
        assertThat(weather.europeanAqi()).isEqualTo(42);
        verify(forecast).call(argThat(payload -> payload.contains("31.2")
                && payload.contains("121.5") && payload.contains("Asia/Shanghai")
                && !payload.contains("上海")), any());
    }

    @Test
    void racePreparationUsesOnlyTheTwoLocalDatesWithDailyMeasurements() {
        var weather = raceForecast("深圳市", """
                {"daily":[{"time":"2026-12-04","temperature_2m_max":38},
                {"time":"2026-12-05","temperature_2m_min":17,"temperature_2m_max":25},
                {"time":"2026-12-06","precipitation_probability_max":70,"wind_speed_10m_max":24}]}
                """, LocalDate.parse("2026-12-06"));
        assertThat(weather.status()).isEqualTo(RunningEvidenceService.EvidenceStatus.READY);
        assertThat(weather.dailyForecasts()).hasSize(2);
        assertThat(weather.dailyForecasts().getFirst().date()).isEqualTo(LocalDate.parse("2026-12-05"));
        assertThat(weather.dailyForecasts().getFirst().maxTemperatureC()).isEqualTo(25);
        assertThat(weather.dailyForecasts().getLast().maxPrecipitationProbability()).isEqualTo(70);
        assertThat(weather.dailyForecasts().getLast().minTemperatureC()).isNull();
        assertThat(new JsonMapper().writeValueAsString(weather)).doesNotContain("dailyForecasts", "maxTemperatureC");
    }

    @Test
    void racePreparationRetainsTheOneAvailableDayAndFlagsTheMissingDate() {
        var weather = raceForecast("深圳", """
                {"daily":{"time":["2026-12-06"],"temperature_2m_max":[24.5]}}
                """, LocalDate.parse("2026-12-06"));
        assertThat(weather.status()).isEqualTo(RunningEvidenceService.EvidenceStatus.READY);
        assertThat(weather.dailyForecasts().getFirst().hasMeasurements()).isFalse();
        assertThat(weather.dailyForecasts().getLast().maxTemperatureC()).isEqualTo(24.5);
    }

    @Test
    void racePreparationRejectsMismatchedCityAndOutOfRangeDates() {
        String daily = """
                {"daily":[{"time":"2026-12-06","temperature_2m_max":23}]}
                """;
        assertThat(raceForecast("深圳村", daily, LocalDate.parse("2026-12-06")).status())
                .isEqualTo(RunningEvidenceService.EvidenceStatus.NO_MATCH);
        assertThat(raceForecast("深圳", daily, LocalDate.parse("2026-12-13")).status())
                .isEqualTo(RunningEvidenceService.EvidenceStatus.NO_MATCH);
    }

    private static RunningEvidenceService.Weather raceForecast(String place, String daily, LocalDate date) {
        @SuppressWarnings("unchecked")
        ObjectProvider<McpCatalog> beans = mock(ObjectProvider.class);
        McpCatalog catalog = mock(McpCatalog.class);
        when(beans.getIfAvailable()).thenReturn(catalog);
        ToolCallback search = mock(ToolCallback.class);
        ToolCallback forecast = mock(ToolCallback.class);
        when(catalog.findTool("weather", "openmeteo_search_locations")).thenReturn(Optional.of(search));
        when(catalog.findTool("weather", "openmeteo_get_forecast")).thenReturn(Optional.of(forecast));
        when(search.call(any(), any())).thenReturn("""
                {"results":[{"name":"%s","latitude":22.5,"longitude":114,"timezone":"Asia/Shanghai"}]}
                """.formatted(place));
        when(forecast.call(argThat(payload -> payload.contains("daily_variables") && payload.contains("forecast_days")
                && !payload.contains("hourly_variables")), any())).thenReturn(daily);
        return new WeatherEvidenceService(beans, new JsonMapper(),
                Clock.fixed(Instant.parse("2026-12-03T17:00:00Z"), ZoneOffset.UTC))
                .read(AdviceContext.forRacePreparation("深圳", date));
    }

    @Test
    void explicitChatCityOverridesTheSelectedCity() {
        var context = new AdviceContext("深圳", null).withChatHints("我在上海，今晚七点跑间歇。");
        assertThat(context.city()).isEqualTo("上海");
        assertThat(context.resolveTime(LocalDateTime.parse("2026-11-20T17:00")))
                .isEqualTo(LocalDateTime.parse("2026-11-20T19:00"));
    }

    @Test
    void readsTheOffsetBearingHoursReturnedByThePublicServer() {
        // open-meteo-mcp-server 0.6.2 labels each hour with its UTC offset instead of local wall-clock text.
        var stated = hourlyForecast("""
                {"time":"2026-12-06T18:00+08:00","temperature_2m":18.1,"precipitation_probability":0},
                {"time":"2026-12-06T19:00+08:00","temperature_2m":17.5,"precipitation_probability":30,"wind_speed_10m":20,"wind_gusts_10m":34,"weather_code":61}
                """, "{\"time\":\"2026-12-06T19:00+08:00\",\"european_aqi\":42}", new AdviceContext("上海", LocalDateTime.parse("2026-12-06T19:00")));

        assertThat(stated.status()).isEqualTo(RunningEvidenceService.EvidenceStatus.READY);
        assertThat(stated.validAt()).isEqualTo("2026-12-06T19:00");
        assertThat(stated.temperatureC()).isEqualTo(17.5);
        assertThat(stated.europeanAqi()).isEqualTo(42);
    }

    @Test
    void resolvesARelativeDayAgainstTheOffsetBearingHours() {
        // Half past midnight in Shanghai on the 6th makes “明天” the 7th at the same hour.
        var tomorrow = hourlyForecast(
                "{\"time\":\"2026-12-07T00:00+08:00\",\"temperature_2m\":12,\"apparent_temperature\":10.5,\"precipitation_probability\":10}",
                "", new AdviceContext("上海", null).withChatHints("明天适合跑步吗？"));

        assertThat(tomorrow.status()).isEqualTo(RunningEvidenceService.EvidenceStatus.READY);
        assertThat(tomorrow.validAt()).isEqualTo("2026-12-07T00:00");
        assertThat(tomorrow.apparentTemperatureC()).isEqualTo(10.5);
    }

    @Test
    void reportsTheServiceWhenTheRequestedHourIsMissing() {
        var evening = new AdviceContext("上海", LocalDateTime.parse("2026-12-06T19:00"));

        assertThat(hourlyForecast("{\"time\":\"2026-12-06T18:00+08:00\",\"temperature_2m\":18.1}", "", evening).status())
                .isEqualTo(RunningEvidenceService.EvidenceStatus.UNAVAILABLE);
        assertThat(hourlyForecast("{\"time\":\"2026-12-06T19:00+08:00\"}", "", evening).status())
                .isEqualTo(RunningEvidenceService.EvidenceStatus.UNAVAILABLE);
    }

    @Test
    void racePreparationAcceptsADayLabelledWithAnOffset() {
        var weather = raceForecast("深圳", """
                {"daily":[{"time":"2026-12-06T00:00+08:00","temperature_2m_max":23}]}
                """, LocalDate.parse("2026-12-06"));

        assertThat(weather.status()).isEqualTo(RunningEvidenceService.EvidenceStatus.READY);
        assertThat(weather.dailyForecasts().getLast().maxTemperatureC()).isEqualTo(23);
    }

    /** The geocoding reply keeps the five same-named places the public service returns for 上海. */
    private static RunningEvidenceService.Weather hourlyForecast(String hours, String airHour, AdviceContext context) {
        @SuppressWarnings("unchecked")
        ObjectProvider<McpCatalog> beans = mock(ObjectProvider.class);
        McpCatalog catalog = mock(McpCatalog.class);
        when(beans.getIfAvailable()).thenReturn(catalog);
        ToolCallback search = mock(ToolCallback.class);
        ToolCallback forecast = mock(ToolCallback.class);
        ToolCallback air = mock(ToolCallback.class);
        when(catalog.findTool("weather", "openmeteo_search_locations")).thenReturn(Optional.of(search));
        when(catalog.findTool("weather", "openmeteo_get_forecast")).thenReturn(Optional.of(forecast));
        when(catalog.findTool("weather", "openmeteo_get_air_quality")).thenReturn(Optional.of(air));
        when(search.call(any(), any())).thenReturn("""
                {"results":[{"name":"上海","latitude":31.22222,"longitude":121.45806,"timezone":"Asia/Shanghai","population":24874500},
                {"name":"上海","latitude":30.1,"longitude":121.1,"timezone":"Asia/Shanghai","population":null},
                {"name":"上海","latitude":24.9,"longitude":102.7,"timezone":"Asia/Shanghai","population":null}]}
                """);
        when(forecast.call(any(), any())).thenReturn("{\"hourly\":[" + hours + "]}");
        when(air.call(any(), any())).thenReturn("{\"hourly\":[" + airHour + "]}");
        return new WeatherEvidenceService(beans, new JsonMapper(),
                Clock.fixed(Instant.parse("2026-12-05T16:30:00Z"), ZoneOffset.UTC)).read(context);
    }

    @Test
    void publicAnswersCanSummarizeButCannotReturnLongVerbatimExcerpts() {
        String excerpt = "请按自己当前能够稳定维持的跑步强度选择训练配速。".repeat(6);
        var bundle = new RunningEvidenceService.Bundle(RunningEvidenceService.Bundle.empty().evidence(),
                "internal context", List.of(excerpt));
        assertThat(bundle.allowsAnswer("选择自己能稳定维持的配速。")).isTrue();
        assertThat(bundle.allowsAnswer("**回答** " + excerpt.replace("。", "。\n"))).isFalse();
    }
}
