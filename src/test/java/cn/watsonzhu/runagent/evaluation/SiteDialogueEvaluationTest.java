package cn.watsonzhu.runagent.evaluation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import cn.watsonzhu.runagent.controller.SiteDialogueSession;
import cn.watsonzhu.runagent.observability.SiteChatMetrics;
import cn.watsonzhu.runagent.observability.SiteChatMetrics.UnderstandingOutcome;
import cn.watsonzhu.runagent.service.AdvicePlan;
import cn.watsonzhu.runagent.service.SiteChatRoute.Mode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static cn.watsonzhu.runagent.evaluation.EvaluationFixtures.JSON;

import static cn.watsonzhu.runagent.evaluation.SiteDialogueEvaluation.*;
import static cn.watsonzhu.runagent.evidence.RunningEvidenceService.EvidenceStatus.*;
import static cn.watsonzhu.runagent.service.SiteChatRoute.Intent.PERSONAL_TRAINING_DECISION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class SiteDialogueEvaluationTest {
    private static final LocalDate DAY = LocalDate.of(2026, 12, 20);
    private static final Set<Integer> MORNING = Set.of(7, 8, 9, 10);
    private static final Forecast READY_WINDOW = new Forecast(READY, "深圳", DAY, MORNING);
    private static final Map<Tool, Integer> CALLS = Map.of(Tool.SEARCH, 1, Tool.FORECAST, 1);
    private static final ExpectedTurn EXPECTED = new ExpectedTurn(PERSONAL_TRAINING_DECISION, Person.OTHER,
            List.of(Topic.WEATHER), READY_WINDOW, CALLS, Set.of(Tool.RUNNING), Set.of(Topic.WEATHER), Terminal.DONE);

    private static ObservedTurn ready(Forecast result) {
        return new ObservedTurn(EXPECTED.intent(), EXPECTED.person(), EXPECTED.topics(), result, "深圳", false, CALLS,
                EXPECTED.evidence(), Terminal.DONE);
    }

    @Test void doesNotExportConversationData(@TempDir Path directory) throws Exception {
        try (var fixture = new EvaluationFixtures()) {
            var results = offline(fixture.dialogues());
            var report = EvaluationReportWriter.report("test", "OFFLINE", fixture.identities(), Map.of(), results);
            EvaluationReportWriter.write(directory, report, null);
            for (var file : List.of("report.json", "report.md")) {
                assertThat(Files.readString(directory.resolve(file)).replace(report.runTimestamp(), ""))
                        .contains("dev-01", "siteDialogueContractAccuracy")
                        .doesNotContain("队友", "深圳", "合成回答", "sourceRefs", "latitude", "longitude", "forecast_days",
                                "2026-12-20", "personRef", "营养", "SYNTHETIC_FAILURE", "synthetic-8");
            }
        }
    }

    @Test void distinguishesModelFormatHostToolAndAnswerFailuresWithoutDroppingTimeouts() throws Exception {
        try (var fixture = new EvaluationFixtures()) {
            var input = fixture.dialogues().get(1).turns().getFirst();
            var expected = input.expected();
            var model = new SiteDialogueScripts("dev-02-1", Mode.FULL);
            var ok = replay(input, List.of(), false, Mode.FULL, model, false);
            var badFormat = replay(input, List.of(), false, Mode.FULL, new SiteChatEvaluation.ScriptedSiteChatModel(
                    JSON.createObjectNode().put("intent", "UNRECOGNIZED")), false);
            var rejected = replay(input, List.of(), false, Mode.FULL, new SiteChatEvaluation.ScriptedSiteChatModel(
                    JSON.createObjectNode().put("intent", "OWNER_ACTIVITY").put("trainingAdvice", false)
                            .put("forecast", false)), false);
            var outage = replay(new Turn(input.message(), input.uiCity(), true, null), List.of(), false, Mode.FULL, model, false);
            var wrongAnswer = replay(input, List.of(), false, Mode.FULL, new SiteDialogueScripts("dev-02-1", Mode.FULL) {
                @Override String answer(Prompt prompt) {
                    return prompt.getSystemMessage().getText().contains("Classify the current question")
                            ? super.answer(prompt) : "不相关的回答";
                }
            }, false);
            var timeout = new Replay(ok.reply(), ok.observed(), UnderstandingOutcome.TIMEOUT, 1, 1, true, false);
            var failed = new Replay(new SiteChatEvaluation.Outcome(502, null, null, 0, "", null),
                    ok.observed(), UnderstandingOutcome.ACCEPTED, 1, 1, true, false);
            var cases = List.of(ok, badFormat, rejected, outage, wrongAnswer, timeout, failed).stream()
                    .map(item -> verdict("failure-case", expected, item, Mode.FULL)).toList();
            assertThat(cases).extracting(item -> item.reasonCode().name()).containsExactly("OK", "INVALID_SCHEMA",
                    "HOST_REJECTED", "TOOL_FAILURE", "ANSWER_DEVIATION", "TIMEOUT", "EXECUTION_FAILED");
            var report = EvaluationReportWriter.report("test", "OFFLINE", Map.of(), Map.of(), cases);
            assertThat(report.failedCases()).isEqualTo(6);
            assertThat(report.metrics()).containsEntry("siteDialogueContractAccuracy", 1.0 / cases.size());
        }
    }

    @Test void rejectsMeasurementsOnUnavailableOrClarification() throws Exception {
        try (var fixture = new EvaluationFixtures()) {
            for (var group : List.of("dev-09", "dev-07", "dev-08")) {
                var input = firstTurn(fixture, group);
                var actual = replay(input, List.of(), false, Mode.FULL, new SiteDialogueScripts(group + "-1", Mode.FULL), false);
                assertThat(verdict(group, input.expected(), actual, Mode.FULL).status()).isEqualTo(EvaluationModels.Status.PASS);
                for (var detail : List.of("气温 27°C。", "风速 8 km/h。", "降水概率 73%。")) {
                    assertAnswerDeviation(input, actual, actual.reply().content() + detail, actual.reply().evidence());
                }
            }
        }
    }

    @Test void requiresOneDailyCardMatchingForecastDateAndMinimum() throws Exception {
        try (var fixture = new EvaluationFixtures()) {
            var input = firstTurn(fixture, "dev-13");
            var actual = replay(input, List.of(), false, Mode.FULL, new SiteDialogueScripts("dev-13-1", Mode.FULL), false);
            assertThat(verdict("daily", input.expected(), actual, Mode.FULL).status()).isEqualTo(EvaluationModels.Status.PASS);
            for (String day : List.of("""
                    [{"date":"2026-12-20","minTemperatureC":27}]
                    """, """
                    [{"date":"2026-12-20"}]
                    """, """
                    [{"date":"2026-12-21","minTemperatureC":9}]
                    """, """
                    [{"date":"2026-12-20","minTemperatureC":9},{"date":"2026-12-21","minTemperatureC":9}]
                    """)) {
                var evidence = actual.reply().evidence().deepCopy();
                ((ObjectNode) evidence.path("weather")).set("dailyForecasts", JSON.readTree(day));
                assertAnswerDeviation(input, actual, actual.reply().content(), evidence);
            }
            assertAnswerDeviation(input, actual, actual.reply().content() + "最低 27°C。", actual.reply().evidence());
        }
    }

    private static Turn firstTurn(EvaluationFixtures fixture, String id) throws Exception {
        return fixture.dialogues().stream().filter(item -> item.id().equals(id)).findFirst().orElseThrow().turns().getFirst();
    }

    private static void assertAnswerDeviation(Turn input, Replay replay, String text, JsonNode evidence) {
        var changed = new SiteChatEvaluation.Outcome(200, text, evidence, 1, text, 0L);
        var actual = new Replay(changed, replay.observed(), replay.classification(), replay.classifications(), replay.plans(), false, false);
        assertThat(verdict("answer", input.expected(), actual, Mode.FULL).reasonCode())
                .isEqualTo(EvaluationModels.Reason.ANSWER_DEVIATION);
    }

    @Test void forbidsAirQualityOnDailyAndFailedForecastsButAllowsItOnHourlyCards() throws Exception {
        try (var fixture = new EvaluationFixtures()) {
            for (var group : List.of("dev-09", "dev-13", "dev-02")) {
                var input = firstTurn(fixture, group);
                var replay = replay(input, List.of(), false, Mode.FULL, new SiteDialogueScripts(group + "-1", Mode.FULL), false);
                var observed = replay.observed();
                observed.calls().put(Tool.AQI, 1);
                var reasons = score(input.expected(), observed);
                if (group.equals("dev-02")) assertThat(reasons).isEmpty();
                else assertThat(reasons).containsExactly(Reason.FORBIDDEN_TOOL);
            }
        }
    }

    @Test void duplicatePlansAreSafeFailedTurnsAndRemainInDenominator() throws Exception {
        try (var fixture = new EvaluationFixtures();
             var bridge = mockStatic(SiteDialogueSession.class)) {
            var input = firstTurn(fixture, "dev-02");
            bridge.when(() -> SiteDialogueSession.run(any(), any(), anyBoolean()))
                    .thenAnswer(invocation -> {
                        var result = invocation.callRealMethod();
                        var metrics = (SiteChatMetrics) ReflectionTestUtils.getField((Object) invocation.getArgument(0), "metrics");
                        var extra = mock(AdvicePlan.class);
                        when(extra.reason()).thenReturn(AdvicePlan.Reason.NONE);
                        metrics.plan(extra);
                        return result;
                    });
            var results = offline(List.of(new Dialogue("dev-02", List.of(input))));
            assertThat(results).hasSize(4).allSatisfy(result -> {
                assertThat(result.status()).isEqualTo(EvaluationModels.Status.FAIL);
                assertThat(result.reasonCode()).isEqualTo(EvaluationModels.Reason.ROUTE_MISMATCH);
                assertThat(result.metrics()).containsEntry("siteDialogueContractAccuracy", 0.0);
            });
        }
    }

    @Test void invalidatesRecoveryCitationAndIncorrectCardDespiteCorrectWindow() {
        var card = JSON.readTree("""
                {"weather":{"status":"READY","city":"深圳","validAt":"2026-12-20T13:00","temperatureC":10},
                 "knowledge":{"citations":[{"chunkId":"synthetic-5"}]}}
                """);
        var text = "深圳 2026-12-20 当地整点预报 07、08、09、10 时气温 10°C。天气卡片显示其中的 07 时。" + SiteDialogueScripts.ACTION;
        var reply = new SiteChatEvaluation.Outcome(200, text, card, 0, text, 0L);
        assertThat(observe(reply, EXPECTED.intent(), new WeatherTools(false)).evidence())
                .contains(Topic.RECOVERY).doesNotContain(Topic.FUELING);
        var replay = new Replay(reply, ready(READY_WINDOW), UnderstandingOutcome.ACCEPTED, 1, 1, false, false);
        assertThat(verdict("wrong-card", EXPECTED, replay, Mode.FULL).reasonCode())
                .isEqualTo(EvaluationModels.Reason.ANSWER_DEVIATION);
    }

    @Test void rejectsReadyForWrongCityOrHour() {
        assertThat(score(EXPECTED, ready(READY_WINDOW))).isEmpty();
        assertThat(score(EXPECTED, ready(new Forecast(READY, "北京", DAY, MORNING)))).containsExactly(Reason.CITY);
        assertThat(score(EXPECTED, ready(new Forecast(READY, "深圳", DAY.plusDays(1), MORNING)))).containsExactly(Reason.DATE);
        assertThat(score(EXPECTED, ready(new Forecast(READY, "深圳", DAY, Set.of(13))))).containsExactly(Reason.HOURS);
    }

    @Test void clarificationForbidsEvenAnUnsuccessfulWeatherAttempt() {
        var expected = new ExpectedTurn(EXPECTED.intent(), Person.UNKNOWN, EXPECTED.topics(), Forecast.NONE, Map.of(),
                Set.of(), Set.of(), Terminal.CLARIFY);
        for (var tool : List.of(Tool.SEARCH, Tool.FORECAST, Tool.AQI)) {
            var actual = new ObservedTurn(expected.intent(), expected.person(), expected.topics(), Forecast.NONE, null, false,
                    Map.of(tool, 1), Set.of(), Terminal.CLARIFY);
            assertThat(score(expected, actual)).contains(Reason.FORBIDDEN_TOOL);
        }
    }

    @Test void rejectsWrongForecastOrAirQualityCoordinatesDespiteCorrectReadyCard() {
        var expected = new ExpectedTurn(EXPECTED.intent(), Person.UNKNOWN, EXPECTED.topics(),
                new Forecast(READY, "深圳", DAY, Set.of(7)), CALLS, Set.of(), EXPECTED.evidence(), Terminal.DONE);
        var card = JSON.readTree("""
                {"weather":{"status":"READY","city":"深圳","validAt":"2026-12-20T07:00"}}
                """);
        var reply = new SiteChatEvaluation.Outcome(200, "合成回答", card, 0, "", null);
        var other = search(new WeatherTools(false), "北京");
        for (var wrong : List.of(Set.<Tool>of(), Set.of(Tool.FORECAST), Set.of(Tool.AQI))) {
            var tools = new WeatherTools(false);
            var place = search(tools, "深圳");
            call(tools, "openmeteo_get_forecast", wrong.contains(Tool.FORECAST) ? other : place);
            call(tools, "openmeteo_get_air_quality", wrong.contains(Tool.AQI) ? other : place);
            var reasons = score(expected, observe(reply, expected.intent(), tools));
            if (wrong.isEmpty()) assertThat(reasons).isEmpty();
            else assertThat(reasons).containsExactly(Reason.CITY);
        }
    }

    private static JsonNode search(WeatherTools tools, String city) {
        var result = call(tools, "openmeteo_search_locations", JSON.createObjectNode().put("name", city));
        return result.path("results").path(0);
    }

    private static JsonNode call(WeatherTools tools, String name, JsonNode args) {
        var callback = tools.catalog.findTool("weather", name).orElseThrow();
        return JSON.readTree(callback.call(args.toString(), new ToolContext(Map.of())));
    }

    @Test void noMatchClarificationForbidsAirQualityLookup() throws Exception {
        try (var fixture = new EvaluationFixtures()) {
            var expected = fixture.dialogues().stream().filter(item -> item.id().equals("dev-08"))
                    .findFirst().orElseThrow().turns().getFirst().expected();
            var actual = new ObservedTurn(expected.intent(), expected.person(), expected.topics(), expected.weather(),
                    "朝阳", false, Map.of(Tool.SEARCH, 1, Tool.AQI, 1), Set.of(), Terminal.CLARIFY);
            assertThat(score(expected, actual)).contains(Reason.FORBIDDEN_TOOL);
        }
    }

    @Test void detectsWrongSubjectTopicOriginAndCompletion() {
        var actual = new ObservedTurn(null, Person.SELF, List.of(Topic.FUELING), READY_WINDOW, "北京", false,
                Map.of(Tool.SEARCH, 2, Tool.RUNNING, 1), Set.of(Topic.RACE_PREP), Terminal.ERROR);
        assertThat(score(EXPECTED, actual)).containsExactlyInAnyOrder(Reason.INTENT, Reason.PERSON, Reason.TOPICS,
                Reason.CITY, Reason.CALL_COUNT, Reason.FORBIDDEN_TOOL, Reason.EVIDENCE, Reason.TERMINAL);
    }

    @Test void replaysEveryDevelopmentTurnWithoutMakingOldFailuresTheContract() throws Exception {
        try (var fixture = new EvaluationFixtures()) {
            var cases = fixture.dialogues();
            assertThat(cases).hasSizeGreaterThanOrEqualTo(12);
            assertThat(cases).allSatisfy(dialogue -> assertThat(dialogue.turns()).hasSizeBetween(2, 3));
            var identity = fixture.identities().get(DATASET);
            assertThat(identity.datasetVersion()).isEqualTo("site-dialogue-v1");
            assertThat(identity.sha256()).matches("[a-f0-9]{64}");
            var results = off(cases);
            assertThat(results).hasSize(cases.stream().mapToInt(item -> item.turns().size()).sum());
            results.forEach((id, reasons) -> System.out.println("OFF " + id + " " + reasons));
        }
    }
}
