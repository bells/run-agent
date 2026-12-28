package cn.watsonzhu.runagent.mcp;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.observability.ToolObservation;
import cn.watsonzhu.runagent.exception.RunningDataUnavailableException;
import cn.watsonzhu.runagent.model.running.DistanceType;
import cn.watsonzhu.runagent.model.running.PersonalBest;
import cn.watsonzhu.runagent.model.running.PublicActivityProfile;
import cn.watsonzhu.runagent.model.running.RunningSummary;
import cn.watsonzhu.runagent.model.running.RunningActivitySummary;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
public class McpRunningStatistics {
    private static final String PUBLIC_SCOPE = "PUBLIC";
    private static final Pattern REGION_LABEL = Pattern.compile("[\\p{L}\\p{M}][\\p{L}\\p{M} .·'’()（）-]{0,79}");
    private final ObjectProvider<McpCatalog> catalog;
    private final ObjectMapper json;

    private final ObservationRegistry observations;

    public McpRunningStatistics(ObjectProvider<McpCatalog> catalog, ObjectMapper json) {
        this(catalog, json, ObservationRegistry.NOOP);
    }

    @Autowired
    public McpRunningStatistics(ObjectProvider<McpCatalog> catalog, ObjectMapper json, ObservationRegistry observations) {
        this.observations = observations;
        this.catalog = catalog;
        this.json = json;
    }

    public Snapshot<RunningSummary> summary(LocalDate start, LocalDate end) {
        return summary(start, end, false);
    }

    public Snapshot<RunningSummary> publicSummary(LocalDate start, LocalDate end) {
        return summary(start, end, true);
    }

    private Snapshot<RunningSummary> summary(LocalDate start, LocalDate end, boolean publicScope) {
        try {
            JsonNode result = call("getRunningSummary",
                    Map.of("startDate", start.toString(), "endDate", end.toString()), publicScope);
            // 回调成功仅说明收到响应。先核对日期和字段类型，避免把其他区间或缺失值渲染成有效统计。
            if (!start.toString().equals(result.path("startDate").asString())
                    || !end.toString().equals(result.path("endDate").asString())
                    || !result.path("runCount").isIntegralNumber()
                    || !result.path("runCount").canConvertToInt()) {
                throw unavailable();
            }
            int count = result.path("runCount").intValue();
            if (count < 0) throw unavailable();
            var summary = new RunningSummary(start, end, count, distance(result.path("totalDistanceKm")),
                    nonnegativeLong(result.path("totalDurationSeconds")));
            var profile = publicScope ? publicProfile(result.path("activityProfile"), summary) : null;
            return new Snapshot<>(summary, dataThrough(result), profile);
        } catch (RuntimeException exception) {
            throw unavailable();
        }
    }

    private static PublicActivityProfile publicProfile(JsonNode source, RunningSummary summary) {
        if (!source.isObject()) return null;
        try {
            double median = distance(source.path("medianDistanceKm"));
            double longest = distance(source.path("longestDistanceKm"));
            Integer min = optionalPace(source.path("minPaceSecondsPerKm"));
            Integer max = optionalPace(source.path("maxPaceSecondsPerKm"));
            int located = Math.toIntExact(nonnegativeLong(source.path("locatedRunCount")));
            var locations = source.path("locations");
            if (located > summary.runCount() || median > longest || longest > summary.totalDistanceKm() + 0.000001
                    || (min == null) != (max == null) || min != null && min > max
                    || !locations.isArray() || locations.size() > 5) return null;
            var rows = new ArrayList<PublicActivityProfile.Location>();
            int represented = 0;
            for (var row : locations) {
                String level = row.path("level").asString("");
                String name = row.path("name").asString("");
                String province = row.path("province").asString("");
                int count = Math.toIntExact(nonnegativeLong(row.path("runCount")));
                represented = Math.addExact(represented, count);
                if (count == 0 || represented > located || !REGION_LABEL.matcher(name).matches()
                        || !(level.equals("province") && province.isEmpty()
                            || level.equals("city") && REGION_LABEL.matcher(province).matches())) return null;
                double totalKm = distance(row.path("distanceKm"));
                if (totalKm > summary.totalDistanceKm() + 0.000001) return null;
                rows.add(new PublicActivityProfile.Location(level, name, province.isEmpty() ? null : province,
                        count, totalKm));
            }
            if (located > 0 && rows.isEmpty()) return null;
            return new PublicActivityProfile(median, longest, min, max, located, List.copyOf(rows));
        } catch (RunningDataUnavailableException | ArithmeticException invalidProfile) {
            return null;
        }
    }

    private static Integer optionalPace(JsonNode value) {
        if (value.isMissingNode() || value.isNull()) return null;
        int pace = Math.toIntExact(nonnegativeLong(value));
        if (pace == 0) throw unavailable();
        return pace;
    }

    public Snapshot<PersonalBest> personalBest(DistanceType type) {
        return personalBest(type, false);
    }

    public Snapshot<PersonalBest> publicPersonalBest(DistanceType type) {
        return personalBest(type, true);
    }

    private Snapshot<PersonalBest> personalBest(DistanceType type, boolean publicScope) {
        try {
            JsonNode result = call("getPersonalBest", Map.of("distanceType", type.name()), publicScope);
            if (!type.name().equals(result.path("distanceType").asString())
                    || !result.path("approximate").isBoolean() || !result.path("approximate").booleanValue()) {
                throw unavailable();
            }
            LocalDate through = dataThrough(result);
            return switch (result.path("calculationBasis").asString()) {
                case "NO_MATCHING_ACTIVITY" -> new Snapshot<>(null, through);
                case "WHOLE_ACTIVITY_DISTANCE_MATCH" -> {
                    LocalDate date = date(result.path("date"));
                    double km = distance(result.path("activityDistanceKm"));
                    long seconds = nonnegativeLong(result.path("durationSeconds"));
                    long pace = nonnegativeLong(result.path("averagePaceSecondsPerKm"));
                    if (km <= 0 || pace > Integer.MAX_VALUE) throw unavailable();
                    var pb = new PersonalBest(type, date, km, seconds, (int) pace, true, "WHOLE_ACTIVITY_DISTANCE_MATCH");
                    yield new Snapshot<>(pb, through);
                }
                default -> throw unavailable();
            };
        } catch (RuntimeException exception) {
            throw unavailable();
        }
    }

    public List<RunningActivitySummary> privateRecentRuns(LocalDate start, LocalDate end, int limit) {
        try {
            if (limit < 1 || limit > 20) throw unavailable();
            var result = toolResult("getRecentRuns", Map.of("startDate", start.toString(),
                    "endDate", end.toString(), "limit", limit));
            if (!result.isArray() || result.size() > limit) throw unavailable();
            var runs = new ArrayList<RunningActivitySummary>();
            for (var row : result) {
                LocalDate day = date(row.path("date"));
                if (day.isBefore(start) || day.isAfter(end)) throw unavailable();
                var pace = row.path("averagePaceSecondsPerKm");
                Integer seconds = pace.isMissingNode() || pace.isNull() ? null : Math.toIntExact(nonnegativeLong(pace));
                runs.add(new RunningActivitySummary(nonnegativeLong(row.path("runId")), day,
                        distance(row.path("distanceKm")), nonnegativeLong(row.path("durationSeconds")), seconds));
            }
            return List.copyOf(runs);
        } catch (RuntimeException exception) {
            throw unavailable();
        }
    }

    public boolean hasRunningTools() {
        var available = catalog.getIfAvailable();
        return available != null && McpPolicy.RUNNING_TOOLS.stream()
                .allMatch(tool -> available.findTool("running", tool).isPresent());
    }

    private JsonNode call(String tool, Map<String, String> businessArguments, boolean publicScope) {
        Map<String, String> arguments = new HashMap<>(businessArguments);
        if (publicScope) arguments.put("scope", PUBLIC_SCOPE);
        JsonNode result = toolResult(tool, arguments);
        if (!result.isObject() || result.has("error")) throw unavailable();
        // Older MCP releases may silently ignore unknown arguments and return private aggregates.
        if (publicScope && !PUBLIC_SCOPE.equals(result.path("scope").asString())) throw unavailable();
        return result;
    }

    private JsonNode toolResult(String tool, Map<String, ?> arguments) {
        var available = catalog.getIfAvailable();
        if (available == null) throw unavailable();
        var callback = available.findTool("running", tool).orElseThrow(McpRunningStatistics::unavailable);
        var operation = switch (tool) {
            case "getRunningSummary" -> ToolObservation.SUMMARY;
            case "getPersonalBest" -> ToolObservation.BEST;
            case "getRecentRuns" -> ToolObservation.RECENT;
            default -> throw unavailable();
        };
        String input = json.writeValueAsString(arguments);
        var blocks = json.readTree(operation.call(observations, () -> callback.call(input, new ToolContext(Map.of()))));
        // Spring AI 2.0.1 exposes a JSON array of MCP content blocks, with or without the text discriminator.
        if (!blocks.isArray() || blocks.size() != 1) throw unavailable();
        var block = blocks.get(0);
        if (!block.isObject() || (block.has("type") && !"text".equals(block.path("type").asString()))
                || !block.path("text").isString()) {
            throw unavailable();
        }
        return json.readTree(block.path("text").asString());
    }

    private static long nonnegativeLong(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) throw unavailable();
        return value.longValue();
    }

    private static double distance(JsonNode value) {
        if (!value.isNumber() || !Double.isFinite(value.doubleValue()) || value.doubleValue() < 0) throw unavailable();
        return value.doubleValue();
    }

    private static LocalDate dataThrough(JsonNode result) {
        JsonNode value = result.path("dataThrough");
        return value.isMissingNode() || value.isNull() ? null : date(value);
    }

    private static LocalDate date(JsonNode value) {
        if (!value.isString()) throw unavailable();
        return LocalDate.parse(value.asString());
    }

    private static RunningDataUnavailableException unavailable() {
        return new RunningDataUnavailableException("Running data is unavailable");
    }

    public record Snapshot<T>(T value, LocalDate through, PublicActivityProfile activityProfile) {
        public Snapshot(T value, LocalDate through) {
            this(value, through, null);
        }
    }
}
