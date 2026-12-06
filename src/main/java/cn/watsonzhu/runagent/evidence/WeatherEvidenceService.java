package cn.watsonzhu.runagent.evidence;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import cn.watsonzhu.runagent.evidence.RunningEvidenceService.DailyForecast;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.EvidenceStatus;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.Weather;
import cn.watsonzhu.runagent.mcp.McpCatalog;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
class WeatherEvidenceService {
    private final ObjectProvider<McpCatalog> catalogs;
    private final ObjectMapper json;
    private final Clock clock;

    @Autowired
    WeatherEvidenceService(ObjectProvider<McpCatalog> catalogs, ObjectMapper json) {
        this(catalogs, json, Clock.systemUTC());
    }

    WeatherEvidenceService(ObjectProvider<McpCatalog> catalogs, ObjectMapper json, Clock clock) {
        this.catalogs = catalogs;
        this.json = json;
        this.clock = clock;
    }

    Weather read(AdviceContext context) {
        var catalog = catalogs.getIfAvailable();
        if (catalog == null) return Weather.status(EvidenceStatus.UNAVAILABLE);

        boolean chinese = context.city().codePoints().anyMatch(
                point -> Character.UnicodeScript.of(point) == Character.UnicodeScript.HAN);
        var search = call(catalog, "openmeteo_search_locations", Map.of(
                "name", context.city(), "count", 5, "language", chinese ? "zh" : "en"));
        if (search == null) return Weather.status(EvidenceStatus.UNAVAILABLE);
        var result = search.path("results");
        var location = location(result, context.city(), context.raceDate() != null);
        if (location == null) return Weather.status(EvidenceStatus.NO_MATCH);

        double latitude = location.path("latitude").asDouble(Double.NaN);
        double longitude = location.path("longitude").asDouble(Double.NaN);
        if (!Double.isFinite(latitude) || latitude < -90 || latitude > 90
                || !Double.isFinite(longitude) || longitude < -180 || longitude > 180) {
            return Weather.status(EvidenceStatus.UNAVAILABLE);
        }
        String timezone = location.path("timezone").asString();
        ZoneId zone;
        try {
            zone = ZoneId.of(timezone);
        } catch (RuntimeException exception) {
            return Weather.status(EvidenceStatus.UNAVAILABLE);
        }
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), zone).truncatedTo(ChronoUnit.HOURS);
        String city = location.path("name").asString(context.city());
        Map<String, Object> arguments = new LinkedHashMap<>(Map.of("latitude", latitude, "longitude", longitude,
                "timezone", timezone));
        if (context.raceDate() != null) {
            return dailyForecast(catalog, arguments, city, timezone, now.toLocalDate(), context.raceDate());
        }
        LocalDateTime target = context.resolveTime(now).truncatedTo(ChronoUnit.HOURS);
        long days = ChronoUnit.DAYS.between(now.toLocalDate(), target.toLocalDate());
        if (target.isBefore(now) || days > 6) return Weather.status(EvidenceStatus.NO_MATCH);

        arguments.put("forecast_days", days + 1);
        arguments.put("hourly_variables", List.of("temperature_2m", "apparent_temperature",
                "precipitation_probability", "wind_speed_10m", "wind_gusts_10m", "weather_code"));
        var hourly = call(catalog, "openmeteo_get_forecast", arguments);
        if (hourly == null) return Weather.status(EvidenceStatus.UNAVAILABLE);
        var values = valuesAt(hourly.path("hourly"), zone, target);
        // A requested in-window hour missing from a successful response is a service failure, not a wrong city or date.
        if (values == null) return Weather.status(EvidenceStatus.UNAVAILABLE);
        Double temperature = decimal(values.field("temperature_2m"));
        Double apparent = decimal(values.field("apparent_temperature"));
        Integer precipitation = boundedInteger(values.field("precipitation_probability"), 100);
        Double wind = decimal(values.field("wind_speed_10m"));
        if (temperature == null && apparent == null && precipitation == null && wind == null) {
            return Weather.status(EvidenceStatus.UNAVAILABLE);
        }
        Integer airQuality = Mono.fromCallable(() -> airQuality(catalog, arguments, zone, target, days))
                .subscribeOn(Schedulers.boundedElastic()).timeout(Duration.ofMillis(900))
                .onErrorComplete().block();
        return new Weather(EvidenceStatus.READY, city, timezone, target.toString(), clock.instant().toString(),
                temperature, apparent, precipitation, wind, airQuality,
                decimal(values.field("wind_gusts_10m")), boundedInteger(values.field("weather_code"), 99), List.of());
    }

    private Weather dailyForecast(McpCatalog catalog, Map<String, Object> arguments, String city, String timezone,
                                  LocalDate today, LocalDate raceDate) {
        long daysToRace = ChronoUnit.DAYS.between(today, raceDate);
        if (daysToRace < 0 || daysToRace > 6) return Weather.status(EvidenceStatus.NO_MATCH);
        arguments.put("forecast_days", daysToRace + 1);
        arguments.put("daily_variables", List.of("temperature_2m_min", "temperature_2m_max",
                "precipitation_probability_max", "wind_speed_10m_max"));
        var forecast = call(catalog, "openmeteo_get_forecast", arguments);
        if (forecast == null) return Weather.status(EvidenceStatus.UNAVAILABLE);
        List<DailyForecast> days = new ArrayList<>(2);
        LocalDate start = raceDate.isAfter(today) ? raceDate.minusDays(1) : today;
        for (LocalDate date = start; !date.isAfter(raceDate); date = date.plusDays(1)) {
            var row = valuesOn(forecast.path("daily"), date);
            days.add(row == null ? new DailyForecast(date, null, null, null, null)
                    : new DailyForecast(date, decimal(row.field("temperature_2m_min")), decimal(row.field("temperature_2m_max")),
                            boundedInteger(row.field("precipitation_probability_max"), 100), decimal(row.field("wind_speed_10m_max"))));
        }
        if (days.stream().noneMatch(DailyForecast::hasMeasurements)) return Weather.status(EvidenceStatus.UNAVAILABLE);
        return new Weather(EvidenceStatus.READY, city, timezone, null, clock.instant().toString(), null, null,
                null, null, null, null, null, List.copyOf(days));
    }

    private Integer airQuality(McpCatalog catalog, Map<String, Object> arguments, ZoneId zone, LocalDateTime target,
                               long days) {
        if (days > 4) return null;
        arguments.put("hourly_variables", List.of("european_aqi"));
        var data = call(catalog, "openmeteo_get_air_quality", arguments);
        if (data == null) return null;
        var values = valuesAt(data.path("hourly"), zone, target);
        return values == null ? null : boundedInteger(values.field("european_aqi"), Integer.MAX_VALUE);
    }

    private JsonNode call(McpCatalog catalog, String tool, Map<String, ?> arguments) {
        try {
            var callback = catalog.findTool("weather", tool);
            if (callback.isEmpty()) return null;
            var result = json.readTree(callback.orElseThrow().call(json.writeValueAsString(arguments),
                    new ToolContext(Map.of())));
            if (result.isArray() && result.size() == 1 && result.path(0).path("text").isString()) {
                result = json.readTree(result.path(0).path("text").asString());
            }
            if (result.isObject() && result.path("data").isObject()) result = result.path("data");
            return result.isObject() && !result.path("error").asBoolean(false) ? result : null;
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private static JsonNode location(JsonNode results, String city, boolean requireExact) {
        if (!results.isArray() || results.isEmpty()) return null;
        if (results.size() == 1 && !requireExact) return results.path(0);
        JsonNode best = null;
        long runnerUpPopulation = 0;
        int exactMatches = 0;
        String name = city.replaceFirst("市$", "");
        for (var candidate : results) {
            if (name.equalsIgnoreCase(candidate.path("name").asString("").replaceFirst("市$", ""))) {
                exactMatches++;
                long candidatePopulation = population(candidate);
                if (best == null || candidatePopulation > population(best)) {
                    runnerUpPopulation = population(best);
                    best = candidate;
                } else {
                    runnerUpPopulation = Math.max(runnerUpPopulation, candidatePopulation);
                }
            }
        }
        if (exactMatches <= 1) return best;
        // City names can also refer to small localities. Choose a clearly dominant city only.
        long bestPopulation = population(best);
        return bestPopulation >= 100_000 && bestPopulation / 10 > runnerUpPopulation ? best : null;
    }

    private static long population(JsonNode candidate) {
        return candidate == null ? 0 : candidate.path("population").asLong(0);
    }

    /**
     * Finds the values of one hour. The public server returns either local wall-clock text or the same instant with a
     * UTC offset, so both are compared as instants in the location's zone.
     */
    private static Values valuesAt(JsonNode series, ZoneId zone, LocalDateTime target) {
        Instant instant = target.atZone(zone).toInstant();
        return match(series, time -> sameInstant(time, instant, zone));
    }

    private static Values valuesOn(JsonNode series, LocalDate date) {
        return match(series, time -> time.startsWith(date.toString()));
    }

    private static Values match(JsonNode series, Predicate<String> accepts) {
        if (series.isArray()) {
            for (var row : series) {
                if (accepts.test(row.path("time").asString(""))) return new Values(row, -1);
            }
            return null;
        }
        var timestamps = series.path("time");
        for (int i = 0; i < timestamps.size(); i++) {
            if (accepts.test(timestamps.path(i).asString(""))) return new Values(series, i);
        }
        return null;
    }

    private static boolean sameInstant(String time, Instant target, ZoneId zone) {
        try {
            return OffsetDateTime.parse(time).toInstant().equals(target);
        } catch (DateTimeParseException notAnInstant) {
            try {
                return LocalDateTime.parse(time).atZone(zone).toInstant().equals(target);
            } catch (DateTimeParseException unreadable) {
                return false;
            }
        }
    }

    private static Double decimal(JsonNode value) {
        return value.isNumber() && Double.isFinite(value.asDouble()) ? value.asDouble() : null;
    }

    private static Integer boundedInteger(JsonNode value, int max) {
        double number = value.asDouble(Double.NaN);
        return value.isNumber() && number >= 0 && number <= max ? (int) Math.round(number) : null;
    }

    private record Values(JsonNode values, int index) {
        JsonNode field(String variable) {
            var field = values.path(variable);
            return index < 0 ? field : field.path(index);
        }
    }
}
