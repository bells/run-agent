package cn.watsonzhu.runagent.evidence;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import cn.watsonzhu.runagent.observability.ToolObservation;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.DailyForecast;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.EvidenceStatus;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.Weather;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.WeatherFailure;
import cn.watsonzhu.runagent.mcp.McpCatalog;
import io.micrometer.observation.ObservationRegistry;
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

    private final ObservationRegistry observations;

    @Autowired
    WeatherEvidenceService(ObjectProvider<McpCatalog> catalogs, ObjectMapper json, ObservationRegistry observations) {
        this(catalogs, json, Clock.systemUTC(), observations);
    }

    WeatherEvidenceService(ObjectProvider<McpCatalog> catalogs, ObjectMapper json, Clock clock) {
        this(catalogs, json, clock, ObservationRegistry.NOOP);
    }

    private WeatherEvidenceService(ObjectProvider<McpCatalog> catalogs, ObjectMapper json, Clock clock, ObservationRegistry observations) {
        this.observations = observations;
        this.catalogs = catalogs;
        this.json = json;
        this.clock = clock;
    }

    private record Place(String city, ZoneId zone, double latitude, double longitude, WeatherFailure failure) {
        static Place failed(WeatherFailure reason) {
            return new Place(null, null, 0, 0, reason);
        }

        Map<String, Object> arguments() {
            return new LinkedHashMap<>(Map.of("latitude", latitude, "longitude", longitude, "timezone", zone.getId()));
        }
    }

    private Place resolve(Lookup lookup, String city, boolean exact) {
        if (lookup.catalog() == null) return Place.failed(WeatherFailure.CATALOG_UNAVAILABLE);

        boolean chinese = city.codePoints().anyMatch(
                point -> Character.UnicodeScript.of(point) == Character.UnicodeScript.HAN);
        var search = call(lookup, "openmeteo_search_locations", Map.of(
                "name", city, "count", 5, "language", chinese ? "zh" : "en"));
        if (search.failure() != null) return Place.failed(search.failure());
        var result = search.data().path("results");
        if (!result.isMissingNode() && !result.isArray()) return Place.failed(WeatherFailure.INVALID_RESPONSE);
        var location = location(result, city, exact);
        if (location == null) return Place.failed(WeatherFailure.LOCATION_NO_MATCH);

        double latitude = location.path("latitude").asDouble(Double.NaN);
        double longitude = location.path("longitude").asDouble(Double.NaN);
        if (!Double.isFinite(latitude) || latitude < -90 || latitude > 90
                || !Double.isFinite(longitude) || longitude < -180 || longitude > 180) {
            return Place.failed(WeatherFailure.INVALID_LOCATION);
        }
        String timezone = location.path("timezone").asString();
        ZoneId zone;
        try {
            zone = ZoneId.of(timezone);
        } catch (RuntimeException exception) {
            return Place.failed(WeatherFailure.INVALID_LOCATION);
        }
        return new Place(location.path("name").asString(city), zone, latitude, longitude, null);
    }

    Weather read(AdviceContext context) {
        return read(context, () -> false);
    }

    Weather read(AdviceContext context, BooleanSupplier cancelled) {
        var lookup = new Lookup(catalogs.getIfAvailable(), cancelled);
        var place = resolve(lookup, context.city(), context.raceDate() != null);
        if (place.failure() != null) return Weather.failed(place.failure());
        var zone = place.zone();
        var timezone = zone.getId();
        var city = place.city();
        var arguments = place.arguments();
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), zone).truncatedTo(ChronoUnit.HOURS);
        var today = now.toLocalDate();
        if (context.forecastPeriod() != null) {
            var dates = context.forecastPeriod().dates(today);
            arguments.put("start_date", dates.start().toString());
            arguments.put("end_date", dates.end().toString());
            return dailyForecast(lookup, arguments, city, timezone, dates.start(), dates.end(), false);
        }
        if (context.raceDate() != null) {
            var race = context.raceDate();
            long daysToRace = ChronoUnit.DAYS.between(today, race);
            if (daysToRace < 0 || daysToRace > 6) return Weather.failed(WeatherFailure.OUTSIDE_WINDOW);
            arguments.put("forecast_days", daysToRace + 1);
            return dailyForecast(lookup, arguments, city, timezone, race.isAfter(today) ? race.minusDays(1) : today, race, true);
        }
        LocalDateTime target = context.resolveTime(now).truncatedTo(ChronoUnit.HOURS);
        long days = ChronoUnit.DAYS.between(now.toLocalDate(), target.toLocalDate());
        if (target.isBefore(now) || days > 6) return Weather.failed(WeatherFailure.OUTSIDE_WINDOW);

        var request = new ForecastRequest(city, ForecastRequest.Kind.HOUR, ForecastRequest.Day.ABSOLUTE,
                target.toLocalDate(), target.toLocalTime(), null, null);
        return hourly(lookup, place, request, List.of(target.atZone(zone)), days).card();
    }

    ForecastWindow read(ForecastRequest request) {
        return read(request, () -> false);
    }

    ForecastWindow read(ForecastRequest request, BooleanSupplier cancelled) {
        if (!request.ready()) return ForecastWindow.clarify(request);
        var lookup = new Lookup(catalogs.getIfAvailable(), cancelled);
        var place = resolve(lookup, request.city(), true);
        if (place.failure() != null) return ForecastWindow.failed(place.failure());
        ZonedDateTime now = clock.instant().atZone(place.zone()).truncatedTo(ChronoUnit.HOURS);
        LocalDate today = now.toLocalDate();
        LocalDate date = request.resolveDate(today);
        long days = ChronoUnit.DAYS.between(today, date);
        if (days < 0 || days > 6) return ForecastWindow.failed(WeatherFailure.OUTSIDE_WINDOW);
        if (request.kind() == ForecastRequest.Kind.DAY || request.kind() == ForecastRequest.Kind.RANGE) {
            var range = request.kind() == ForecastRequest.Kind.RANGE ? request.period().dates(today) : null;
            var start = range == null ? date : range.start();
            var end = range == null ? date : range.end();
            var arguments = place.arguments();
            arguments.put("start_date", start.toString());
            arguments.put("end_date", end.toString());
            return ForecastWindow.daily(dailyForecast(lookup, arguments, place.city(), place.zone().getId(), start, end, false));
        }
        if (request.kind() == ForecastRequest.Kind.NOW) return hourly(lookup, place, request, List.of(now), 0);
        var hours = request.kind() == ForecastRequest.Kind.WINDOW ? request.window().hours() : List.of(request.time().getHour());
        var targets = new ArrayList<ZonedDateTime>();
        boolean gap = false;
        for (int hour : hours) {
            var local = date.atTime(hour, 0);
            var offsets = place.zone().getRules().getValidOffsets(local);
            if (offsets.isEmpty()) gap = true;
            for (var offset : offsets) {
                var target = ZonedDateTime.ofStrict(local, offset, place.zone());
                if (!target.isBefore(now)) targets.add(target);
            }
        }
        if (targets.isEmpty()) {
            return gap ? ForecastWindow.hourly(request, place.city(), date, List.of(), WeatherFailure.HOUR_MISSING)
                    : ForecastWindow.failed(WeatherFailure.OUTSIDE_WINDOW);
        }
        // The first measured point receives the single AQI lookup and becomes the card.
        if (request.kind() == ForecastRequest.Kind.WINDOW && request.time() != null) {
            targets.sort(Comparator.comparing(t -> t.getHour() != request.time().getHour()));
        }
        return hourly(lookup, place, request, targets, days);
    }

    private ForecastWindow hourly(Lookup lookup, Place place, ForecastRequest request,
                                  List<ZonedDateTime> targets, long days) {
        var arguments = place.arguments();
        arguments.put("forecast_days", days + 1);
        arguments.put("hourly_variables", List.of("temperature_2m", "apparent_temperature",
                "precipitation_probability", "wind_speed_10m", "wind_gusts_10m", "weather_code"));
        var hourly = call(lookup, "openmeteo_get_forecast", arguments);
        if (hourly.failure() != null) return ForecastWindow.failed(hourly.failure());
        var samples = new ArrayList<ForecastWindow.Sample>();
        var missing = WeatherFailure.HOUR_MISSING;
        boolean first = true;
        String observedAt = clock.instant().toString();
        // 按目标时刻逐个查找，不能用数组相邻项补齐缺测小时，否则可能把另一时段的预报当作开跑天气。
        for (var target : targets) {
            var values = valuesAt(hourly.data().path("hourly"), target);
            Weather reading = null;
            if (values != null) {
                missing = WeatherFailure.MEASUREMENTS_MISSING;
                Double temperature = decimal(values.field("temperature_2m"));
                Double apparent = decimal(values.field("apparent_temperature"));
                Integer precipitation = boundedInteger(values.field("precipitation_probability"), 100);
                Double wind = windSpeed(values.field("wind_speed_10m"));
                if (temperature != null || apparent != null || precipitation != null || wind != null) {
                    Integer air = first && days <= 4 ? Mono.fromCallable(() -> airQuality(lookup, arguments, target))
                            .subscribeOn(Schedulers.boundedElastic()).timeout(Duration.ofMillis(900))
                            .onErrorComplete().block() : null;
                    first = false;
                    boolean overlap = target.getZone().getRules().getValidOffsets(target.toLocalDateTime()).size() > 1;
                    String validAt = overlap ? target.toOffsetDateTime().toString() : target.toLocalDateTime().toString();
                    reading = new Weather(EvidenceStatus.READY, place.city(), place.zone().getId(), validAt, observedAt,
                            temperature, apparent, precipitation, wind, air, decimal(values.field("wind_gusts_10m")),
                            boundedInteger(values.field("weather_code"), 99), List.of());
                }
            }
            samples.add(new ForecastWindow.Sample(target, reading));
        }
        return ForecastWindow.hourly(request, place.city(), targets.getFirst().toLocalDate(), samples, missing);
    }

    private Weather dailyForecast(Lookup lookup, Map<String, Object> arguments, String city, String timezone,
                                  LocalDate start, LocalDate end, boolean race) {
        arguments.put("daily_variables", List.of("temperature_2m_min", "temperature_2m_max",
                "precipitation_probability_max", "wind_speed_10m_max"));
        var forecast = call(lookup, "openmeteo_get_forecast", arguments);
        if (forecast.failure() != null) return Weather.failed(forecast.failure());
        List<DailyForecast> days = new ArrayList<>(2);
        for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
            var row = valuesOn(forecast.data().path("daily"), date);
            days.add(row == null ? new DailyForecast(date, null, null, null, null)
                    : new DailyForecast(date, decimal(row.field("temperature_2m_min")), decimal(row.field("temperature_2m_max")),
                            boundedInteger(row.field("precipitation_probability_max"), 100), windSpeed(row.field("wind_speed_10m_max"))));
        }
        if (days.stream().noneMatch(DailyForecast::hasMeasurements)) return Weather.failed(WeatherFailure.MEASUREMENTS_MISSING);
        return Weather.daily(city, timezone, clock.instant().toString(), days, race);
    }

    private Integer airQuality(Lookup lookup, Map<String, Object> arguments, ZonedDateTime target) {
        arguments.put("hourly_variables", List.of("european_aqi"));
        var data = call(lookup, "openmeteo_get_air_quality", arguments);
        if (data.failure() != null) return null;
        var values = valuesAt(data.data().path("hourly"), target);
        return values == null ? null : boundedInteger(values.field("european_aqi"), Integer.MAX_VALUE);
    }

    private record Lookup(McpCatalog catalog, BooleanSupplier cancelled) { }
    private record ToolResult(JsonNode data, WeatherFailure failure) { }

    private ToolResult call(Lookup lookup, String tool, Map<String, ?> arguments) {
        if (Thread.currentThread().isInterrupted() || lookup.cancelled().getAsBoolean()) {
            return new ToolResult(null, WeatherFailure.TIMEOUT);
        }
        boolean search = tool.equals("openmeteo_search_locations");
        var callback = lookup.catalog().findTool("weather", tool);
        if (callback.isEmpty()) {
            return new ToolResult(null, search ? WeatherFailure.SEARCH_TOOL_MISSING : WeatherFailure.FORECAST_TOOL_MISSING);
        }
        String raw;
        try {
            var operation = switch (tool) {
                case "openmeteo_search_locations" -> ToolObservation.LOCATION;
                case "openmeteo_get_forecast" -> ToolObservation.FORECAST;
                case "openmeteo_get_air_quality" -> ToolObservation.AIR;
                default -> throw new IllegalArgumentException("Unknown weather tool");
            };
            String input = json.writeValueAsString(arguments);
            raw = operation.call(observations, () -> callback.orElseThrow().call(input, new ToolContext(Map.of())));
        } catch (RuntimeException failure) {
            return new ToolResult(null, search ? WeatherFailure.SEARCH_FAILED : WeatherFailure.FORECAST_FAILED);
        }
        try {
            var result = json.readTree(raw);
            if (result.isArray() && result.size() == 1 && result.path(0).path("text").isString()) {
                result = json.readTree(result.path(0).path("text").asString());
            }
            if (result.isObject() && result.path("data").isObject()) result = result.path("data");
            if (!result.isObject() || result.path("error").asBoolean(false)) {
                return new ToolResult(null, WeatherFailure.INVALID_RESPONSE);
            }
            return new ToolResult(result, null);
        } catch (RuntimeException exception) {
            return new ToolResult(null, WeatherFailure.INVALID_RESPONSE);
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
    private static Values valuesAt(JsonNode series, ZonedDateTime target) {
        return match(series, time -> sameInstant(time, target.toInstant(), target.getZone()));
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
                var local = LocalDateTime.parse(time);
                var offsets = zone.getRules().getValidOffsets(local);
                return offsets.size() == 1 && local.toInstant(offsets.getFirst()).equals(target);
            } catch (DateTimeParseException unreadable) {
                return false;
            }
        }
    }

    private static Double decimal(JsonNode value) {
        return value.isNumber() && Double.isFinite(value.asDouble()) ? value.asDouble() : null;
    }

    private static Double windSpeed(JsonNode value) {
        Double speed = decimal(value);
        return speed != null && speed >= 0 ? speed : null;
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
