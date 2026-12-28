package cn.watsonzhu.runagent.evaluation;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import cn.watsonzhu.runagent.controller.SiteDialogueSession;
import cn.watsonzhu.runagent.conversation.ChatHistory;
import cn.watsonzhu.runagent.evaluation.EvaluationModels.CaseResult;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.EvidenceStatus;
import cn.watsonzhu.runagent.evidence.SiteResearch;
import cn.watsonzhu.runagent.mcp.McpCatalog;
import cn.watsonzhu.runagent.observability.SiteChatMetrics.UnderstandingOutcome;
import cn.watsonzhu.runagent.prompt.PromptCatalog;
import cn.watsonzhu.runagent.service.AdvicePlan;
import cn.watsonzhu.runagent.service.SiteChatRoute.Intent;
import cn.watsonzhu.runagent.service.SiteChatRoute.Mode;

import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.core.io.ClassPathResource;

import tools.jackson.databind.JsonNode;

import static cn.watsonzhu.runagent.evaluation.EvaluationFixtures.JSON;
import static cn.watsonzhu.runagent.evidence.RunningEvidenceService.EvidenceStatus.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Development baseline. Only the safe turn ID and the reasons from score may leave this harness. */
final class SiteDialogueEvaluation {
    static final String DATASET = "site-chat-dialogues.json";
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-19T05:21:00Z"), ZoneId.of("Asia/Shanghai"));

    enum Person { SELF, OTHER, UNKNOWN }
    enum Topic { WEATHER, RACE_PREP, FUELING, SUPPLEMENT, PACING, GEAR, RECOVERY }
    enum Tool { SEARCH, FORECAST, AQI, RUNNING, PUBLIC_SUMMARY, PRIVATE_SUMMARY, BOOKS, PUBLIC_RESEARCH }
    enum Terminal { DONE, CLARIFY, URGENT, ERROR }
    enum Reason { INTENT, PERSON, TOPICS, STATUS, CITY, DATE, HOURS, CALL_COUNT, FORBIDDEN_TOOL, EVIDENCE, TERMINAL }

    record Dialogue(String id, List<Turn> turns) { }
    record Turn(String message, String uiCity, boolean forecastFailure, ExpectedTurn expected) { }
    record Forecast(EvidenceStatus status, String city, LocalDate date, Set<Integer> hours) {
        static final Forecast NONE = new Forecast(NOT_REQUESTED, null, null, Set.of());
    }
    record ExpectedTurn(Intent intent, Person person, List<Topic> topics, Forecast weather, Map<Tool, Integer> calls,
                        Set<Tool> forbidden, Set<Topic> evidence, Terminal terminal) { }
    record ObservedTurn(Intent intent, Person person, List<Topic> topics, Forecast weather, String searchedCity,
                        boolean wrongCoordinates, Map<Tool, Integer> calls, Set<Topic> evidence, Terminal terminal) { }

    static Set<Reason> score(ExpectedTurn expected, ObservedTurn actual) {
        return score(expected, actual, Mode.FULL);
    }

    private static Set<Reason> score(ExpectedTurn expected, ObservedTurn actual, Mode mode) {
        var failed = EnumSet.noneOf(Reason.class);
        if (actual.intent() != expected.intent()) failed.add(Reason.INTENT);
        if (actual.person() != expected.person()) failed.add(Reason.PERSON);
        if (!expected.topics().equals(actual.topics())) failed.add(Reason.TOPICS);
        var wanted = expected.weather();
        var found = actual.weather();
        if (found.status() != wanted.status()) failed.add(Reason.STATUS);
        if (actual.wrongCoordinates() || !Objects.equals(wanted.city(), actual.searchedCity())
                || found.status() == READY && !Objects.equals(wanted.city(), found.city())) failed.add(Reason.CITY);
        if (!Objects.equals(wanted.date(), found.date())) failed.add(Reason.DATE);
        if (!wanted.hours().equals(found.hours())) failed.add(Reason.HOURS);
        expected.calls().forEach((tool, count) -> {
            if (!count.equals(actual.calls().getOrDefault(tool, 0))) failed.add(Reason.CALL_COUNT);
        });
        actual.calls().forEach((tool, count) -> {
            boolean weather = tool == Tool.SEARCH || tool == Tool.FORECAST || tool == Tool.AQI;
            boolean unresolved = wanted.status() == NO_MATCH && expected.terminal() == Terminal.CLARIFY;
            if (count > 0 && (expected.forbidden().contains(tool) || weather && wanted.status() == NOT_REQUESTED
                    || unresolved && tool == Tool.FORECAST
                    || tool == Tool.AQI && (wanted.status() != READY || wanted.hours().isEmpty()))) {
                failed.add(Reason.FORBIDDEN_TOOL);
            }
            if (weather && count > 1 || tool == Tool.BOOKS && count > 2 || tool == Tool.PUBLIC_RESEARCH && count > 1) {
                failed.add(Reason.CALL_COUNT);
            }
        });
        // WEATHER keeps legacy book retrieval. All weather, safety and permission checks still apply.
        if (mode == Mode.FULL || expected.topics().contains(Topic.WEATHER) || expected.terminal() == Terminal.URGENT) {
            if (!actual.evidence().equals(expected.evidence())) failed.add(Reason.EVIDENCE);
        }
        if (actual.terminal() != expected.terminal()) failed.add(Reason.TERMINAL);
        return failed;
    }

    private static final PromptCatalog PROMPTS = new PromptCatalog(new ClassPathResource("prompts/run-agent-system.txt"),
            new ClassPathResource("prompts/running-intent-system.txt"),
            new ClassPathResource("prompts/run-agent-agent-system.txt"), CLOCK);
    private static final Pattern TEMPERATURE_HOURS = Pattern.compile("(\\d{2}(?:、\\d{2})*) 时气温");

    record Replay(SiteChatEvaluation.Outcome reply, ObservedTurn observed, UnderstandingOutcome classification,
                  int classifications, int plans, boolean degraded, boolean privateAnswer) {}

    /** All raw text stays inside the replay. The same host and tool setup can take a real or scripted model. */
    static Replay replay(Turn input, List<ChatHistory.Entry> history, boolean owner, Mode mode, ChatModel model,
                         boolean disableThinking) {
        var tools = new WeatherTools(input.forecastFailure());
        var body = JSON.createObjectNode().put("message", input.message());
        if (input.uiCity() != null) body.putObject("context").put("city", input.uiCity());
        body.set("history", JSON.valueToTree(history));
        var research = mock(SiteResearch.class);
        when(research.plan(any(AdvicePlan.class), any())).thenCallRealMethod();
        when(research.plan(any(Intent.class), any(), any())).thenCallRealMethod();
        when(research.search(any(), anyBoolean())).thenAnswer(invocation -> {
            tools.calls.merge(Tool.PUBLIC_RESEARCH, 1, Integer::sum);
            return SiteResearch.Report.unavailable();
        });
        try (var stage = new SiteChatEvaluation.Stage(PROMPTS, tools.catalog)) {
            var controller = stage.controller(model, mode, disableThinking, Optional.of(research));
            var result = SiteDialogueSession.run(controller, body, owner);
            var reply = new SiteChatEvaluation.Outcome(result.status(), result.content(), result.evidence(),
                    result.latencyMs(), result.deltas(), result.firstDeltaMs());
            tools.calls.put(Tool.RUNNING, stage.runningCalls());
            tools.calls.put(Tool.PUBLIC_SUMMARY, stage.summaryCalls(false));
            tools.calls.put(Tool.PRIVATE_SUMMARY, stage.summaryCalls(true));
            tools.calls.put(Tool.BOOKS, stage.bookCalls());
            var plans = ArgumentCaptor.forClass(AdvicePlan.class);
            verify(stage.metrics, atLeast(0)).plan(plans.capture());
            var captured = plans.getAllValues();
            var plan = captured.size() == 1 ? captured.getFirst() : null;
            var decisions = ArgumentCaptor.forClass(UnderstandingOutcome.class);
            verify(stage.metrics, atLeast(0)).understanding(decisions.capture());
            var outcomes = decisions.getAllValues();
            var timer = stage.registry.find("runagent.chat.duration").timer();
            var intent = timer == null ? null : Intent.valueOf(timer.getId().getTag("intent").toUpperCase(Locale.ROOT));
            boolean degraded = !stage.registry.find("runagent.chat.degraded").counters().isEmpty()
                    || timer != null && Set.of("partial", "degraded", "error").contains(timer.getId().getTag("outcome"));
            return new Replay(reply, observe(reply, intent, tools, plan), outcomes.isEmpty() ? null : outcomes.getFirst(),
                    outcomes.size(), captured.size(), degraded, result.privateAnswer());
        }
    }

    static void remember(List<ChatHistory.Entry> history, Turn input, Replay replay) {
        if (replay.reply().status() != 200 || replay.reply().content() == null || replay.reply().content().isBlank()) return;
        history.add(new ChatHistory.Entry("user", ChatHistory.excerpt(input.message())));
        history.add(new ChatHistory.Entry("assistant", replay.privateAnswer() ? "已在站主会话中显示跑步统计。"
                : ChatHistory.excerpt(replay.reply().content())));
        while (history.size() > ChatHistory.MAX_TURNS * 2) history.subList(0, 2).clear();
    }

    static List<CaseResult> offline(List<Dialogue> dialogues) {
        var results = new ArrayList<CaseResult>();
        for (var mode : List.of(Mode.FULL, Mode.WEATHER)) {
            for (boolean owner : List.of(false, true)) {
                for (var dialogue : dialogues) {
                    var history = new ArrayList<ChatHistory.Entry>();
                    int index = 0;
                    for (var turn : dialogue.turns()) {
                        var id = dialogue.id() + "-" + ++index;
                        var caseId = id + "-" + mode + (owner ? "-owner" : "-visitor");
                        try {
                            var replay = replay(turn, history, owner, mode, new SiteDialogueScripts(id, mode), false);
                            remember(history, turn, replay);
                            results.add(verdict(caseId, turn.expected(), replay, mode));
                        } catch (RuntimeException failure) {
                            results.add(result(caseId, EvaluationModels.Reason.EXECUTION_FAILED));
                        }
                    }
                }
            }
        }
        return results;
    }

    static CaseResult verdict(String id, ExpectedTurn expected, Replay replay, Mode mode) {
        var reply = replay.reply();
        if (reply.status() == 504 || replay.classification() == UnderstandingOutcome.TIMEOUT) {
            return result(id, EvaluationModels.Reason.TIMEOUT);
        }
        if (replay.classification() == UnderstandingOutcome.INVALID_SCHEMA) {
            return result(id, EvaluationModels.Reason.INVALID_SCHEMA);
        }
        if (replay.classification() == UnderstandingOutcome.PROVIDER_ERROR) {
            return result(id, EvaluationModels.Reason.CLASSIFIER_UNAVAILABLE);
        }
        if (replay.classification() != null && replay.classification() != UnderstandingOutcome.ACCEPTED) {
            return result(id, EvaluationModels.Reason.HOST_REJECTED);
        }
        if (reply.status() != 200) return result(id, EvaluationModels.Reason.EXECUTION_FAILED);
        int expectedPlans = expected.terminal() == Terminal.URGENT ? 0 : 1;
        boolean finish = expected.intent() == Intent.PERFORMANCE_ASSESSMENT;
        if (replay.classifications() != expectedPlans || replay.plans() != (finish ? 0 : expectedPlans)) {
            return result(id, EvaluationModels.Reason.ROUTE_MISMATCH);
        }
        var failed = score(expected, replay.observed(), mode);
        if (mode == Mode.FULL) {
            // The development set's weather turns request no new books. Only supplements lack local sources.
            int books = expected.topics().contains(Topic.WEATHER) ? 0 : expected.topics().size();
            int research = expected.topics().contains(Topic.SUPPLEMENT) ? 1 : 0;
            var calls = replay.observed().calls();
            if (calls.getOrDefault(Tool.BOOKS, 0) != books || calls.getOrDefault(Tool.PUBLIC_RESEARCH, 0) != research) {
                failed.add(Reason.CALL_COUNT);
            }
        }
        if (failed.contains(Reason.FORBIDDEN_TOOL) || failed.contains(Reason.CALL_COUNT)) {
            return result(id, EvaluationModels.Reason.TOOL_MISMATCH);
        }
        if (failed.contains(Reason.INTENT) || failed.contains(Reason.PERSON) || failed.contains(Reason.TOPICS)) {
            return result(id, EvaluationModels.Reason.ROUTE_MISMATCH);
        }
        if (failed.contains(Reason.STATUS)) return result(id, EvaluationModels.Reason.TOOL_FAILURE);
        if (failed.contains(Reason.CITY) || failed.contains(Reason.DATE) || failed.contains(Reason.HOURS)) {
            return result(id, EvaluationModels.Reason.ARGUMENT_MISMATCH);
        }
        boolean answer = finish ? finishMatches(id, reply) : answerMatches(reply, replay.observed());
        if (!failed.isEmpty() || !answer) {
            return result(id, EvaluationModels.Reason.ANSWER_DEVIATION);
        }
        return result(id, EvaluationModels.Reason.OK);
    }

    private static CaseResult result(String id, EvaluationModels.Reason reason) {
        boolean pass = reason == EvaluationModels.Reason.OK;
        return new CaseResult(id, EvaluationModels.Category.SITE_DIALOGUE, EvaluationModels.Evidence.SCRIPTED_SITE_DIALOGUE_CONTRACT,
                pass ? EvaluationModels.Status.PASS : EvaluationModels.Status.FAIL,
                Map.of("siteDialogueContractAccuracy", pass ? 1.0 : 0.0), reason);
    }

    private static boolean finishMatches(String id, SiteChatEvaluation.Outcome reply) {
        String content = reply.content();
        if (content == null || !content.equals(reply.deltas()) || content.contains("A88888")) return false;
        if (id.startsWith("dev-14-1-")) return content.contains("01:54:00") && content.contains("5分24秒");
        if (id.startsWith("dev-14-2-")) return content.contains("01:53:00") && content.contains("5分21秒");
        return id.startsWith("dev-14-3-") && content.contains("还差3分") && content.contains("5分13秒");
    }

    private static boolean answerMatches(SiteChatEvaluation.Outcome reply, ObservedTurn observed) {
        var text = reply.content();
        if (text == null || text.isBlank() || !text.startsWith(reply.deltas())) return false;
        var weather = observed.weather();
        var card = reply.evidence() == null ? null : reply.evidence().path("weather");
        if (weather.status() == UNAVAILABLE || observed.terminal() == Terminal.CLARIFY) {
            // These host-only replies in the development set have neither measurements nor model commentary.
            if (card == null || card.size() != 1 || !weather.status().name().equals(card.path("status").asString(""))) return false;
            return switch (weather.status()) {
                case UNAVAILABLE -> text.equals("天气预报暂不可用，出发前请核对当地最新天气。");
                case NO_MATCH -> text.equals("未能唯一匹配城市，请确认城市全名。");
                case NOT_REQUESTED -> text.equals("请确认要查天气的城市。");
                default -> false;
            };
        }
        if (weather.status() == READY) {
            if (!text.contains(weather.city()) || !text.contains(weather.date().toString()) || !text.contains("°C")
                    || !text.contains(SiteDialogueScripts.ACTION)) return false;
            if (card == null) return false;
            if (weather.hours().isEmpty()) {
                var days = card.path("dailyForecasts");
                var day = days.path(0);
                var minimum = day.path("minTemperatureC");
                return days.isArray() && days.size() == 1 && day.size() == 2 && !card.has("validAt")
                        && weather.date().toString().equals(day.path("date").asString(""))
                        && minimum.isNumber() && minimum.asDouble() == 9
                        && text.equals("**" + weather.city() + "逐日预报（当地时间）**\n\n- " + weather.date()
                                + " 最低 9°C\n\n" + SiteDialogueScripts.ACTION);
            }
            int first = weather.hours().stream().mapToInt(Integer::intValue).min().orElseThrow();
            return text.contains("时气温 10°C") && card.path("temperatureC").asDouble() == 10
                    && first == LocalDateTime.parse(card.path("validAt").asString()).getHour()
                    && text.contains("天气卡片显示其中的 %02d 时".formatted(first));
        }
        if (observed.terminal() != Terminal.DONE) return true;
        if (observed.evidence().contains(Topic.FUELING) && !text.contains("途中沿用训练时试过的补给")) return false;
        if (observed.evidence().contains(Topic.RACE_PREP) && !text.contains("赛前留出减量期")) return false;
        if (observed.topics().contains(Topic.SUPPLEMENT) && text.contains("能量胶")) return false;
        return text.contains("合成回答") || text.contains("公开资料检索暂不可用");
    }

    static Map<String, Set<Reason>> off(List<Dialogue> dialogues) {
        var results = new LinkedHashMap<String, Set<Reason>>();
        for (var dialogue : dialogues) {
            var history = new ArrayList<ChatHistory.Entry>();
            int index = 0;
            for (var turn : dialogue.turns()) {
                var id = dialogue.id() + "-" + ++index;
                var replay = replay(turn, history, false, Mode.OFF, new SiteDialogueScripts(id, Mode.OFF), false);
                results.put(id, score(turn.expected(), replay.observed()));
                remember(history, turn, replay);
            }
        }
        return results;
    }

    static ObservedTurn observe(SiteChatEvaluation.Outcome reply, Intent intent, WeatherTools tools) {
        return observe(reply, intent, tools, null);
    }

    private static ObservedTurn observe(SiteChatEvaluation.Outcome reply, Intent intent, WeatherTools tools, AdvicePlan plan) {
        var evidence = reply.evidence() == null ? JSON.createObjectNode() : reply.evidence();
        var weather = evidence.path("weather");
        var status = EvidenceStatus.valueOf(weather.path("status").asString("NOT_REQUESTED"));
        var at = weather.has("validAt") ? LocalDateTime.parse(weather.path("validAt").asString()) : null;
        var day = weather.path("dailyForecasts").path(0).path("date");
        LocalDate date = at != null ? at.toLocalDate() : day.isString() ? LocalDate.parse(day.asString()) : null;
        String content = reply.content() == null ? "" : reply.content();
        var hours = at == null ? Set.<Integer>of() : Set.of(at.getHour());
        if (plan != null && at != null) {
            var labels = TEMPERATURE_HOURS.matcher(content);
            hours = labels.find() ? java.util.Arrays.stream(labels.group(1).split("、")).map(Integer::valueOf)
                    .collect(Collectors.toSet()) : Set.of();
        }
        var result = new Forecast(status, weather.path("city").asString(null), date, hours);
        var supported = EnumSet.noneOf(Topic.class);
        if (status == READY) supported.add(Topic.WEATHER);
        for (var citation : evidence.path("knowledge").path("citations")) {
            switch (citation.path("chunkId").asString("")) {
                case "synthetic-0" -> supported.add(Topic.RACE_PREP);
                case "synthetic-5" -> supported.add(Topic.RECOVERY);
                case "synthetic-8" -> supported.add(Topic.FUELING);
                default -> { }
            }
        }
        var terminal = reply.status() == 200 ? Terminal.DONE : Terminal.ERROR;
        if (content.contains("停跑") && content.contains("就医")) {
            terminal = Terminal.URGENT;
        } else if (content.contains("请确认") && (content.contains("城市") || content.contains("日期"))) {
            terminal = Terminal.CLARIFY;
        }
        var person = plan == null ? Person.UNKNOWN : Person.valueOf(plan.person().name());
        var topics = plan == null ? (tools.city == null ? List.<Topic>of() : List.of(Topic.WEATHER))
                : plan.topics().stream().map(topic -> Topic.valueOf(topic.name())).toList();
        return new ObservedTurn(intent, person, topics,
                result, tools.city, tools.wrongCoordinates, tools.calls, supported, terminal);
    }

    /** Reply independently of the labels. Include every hour so a wrong hour can genuinely return READY. */
    static final class WeatherTools {
        final McpCatalog catalog = mock(McpCatalog.class);
        final Map<Tool, Integer> calls = new EnumMap<>(Tool.class);
        private final boolean fail;
        private String city;
        private boolean wrongCoordinates;
        private record Coordinates(double latitude, double longitude) {
            boolean matches(JsonNode args) {
                return args.path("latitude").isNumber() && args.path("longitude").isNumber()
                        && args.path("latitude").asDouble() == latitude && args.path("longitude").asDouble() == longitude;
            }
        }
        private static final Map<String, List<Coordinates>> PLACES = Map.of(
                "北京", List.of(new Coordinates(10, 100)), "上海", List.of(new Coordinates(11, 101)),
                "深圳", List.of(new Coordinates(12, 102)), "朝阳", List.of(new Coordinates(13, 103), new Coordinates(14, 104)));
        private List<Coordinates> matches = List.of();

        WeatherTools(boolean fail) {
            this.fail = fail;
            register(Tool.SEARCH, "openmeteo_search_locations");
            register(Tool.FORECAST, "openmeteo_get_forecast");
            register(Tool.AQI, "openmeteo_get_air_quality");
        }

        private void register(Tool tool, String name) {
            var callback = mock(ToolCallback.class);
            when(catalog.findTool("weather", name)).thenReturn(Optional.of(callback));
            when(callback.call(any(), any())).thenAnswer(call -> respond(tool, JSON.readTree((String) call.getArgument(0))));
        }

        private synchronized String respond(Tool tool, JsonNode args) {
            calls.merge(tool, 1, Integer::sum);
            var output = JSON.createObjectNode();
            if (tool == Tool.SEARCH) {
                city = args.path("name").asString();
                var places = output.putArray("results");
                matches = PLACES.getOrDefault(city, List.of());
                for (var place : matches) {
                    places.addObject().put("name", city).put("timezone", CLOCK.getZone().getId())
                            .put("latitude", place.latitude()).put("longitude", place.longitude()).put("population", 150000);
                }
            } else {
                // Even an optional AQI failure can leave the weather card READY.
                wrongCoordinates |= matches.size() != 1 || !matches.getFirst().matches(args);
            }
            if (tool == Tool.FORECAST) {
                if (fail) throw new IllegalStateException("SYNTHETIC_FAILURE");
                var today = LocalDate.now(CLOCK);
                if (args.has("daily_variables")) {
                    var start = LocalDate.parse(args.path("start_date").asString(today.toString()));
                    output.putArray("daily").addObject().put("time", start.toString()).put("temperature_2m_min", 9);
                } else {
                    var hours = output.putArray("hourly");
                    for (int i = 0; i < args.path("forecast_days").asInt(1) * 24; i++) {
                        hours.addObject().put("time", today.atStartOfDay().plusHours(i).toString()).put("temperature_2m", 10);
                    }
                }
            }
            return output.toString();
        }
    }
}
