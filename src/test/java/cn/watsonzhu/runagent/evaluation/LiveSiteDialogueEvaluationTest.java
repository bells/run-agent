package cn.watsonzhu.runagent.evaluation;

import java.util.List;
import java.util.Map;
import java.util.Set;

import cn.watsonzhu.runagent.service.SiteChatRoute.Mode;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import org.junit.jupiter.api.Test;

import static cn.watsonzhu.runagent.evaluation.LiveSiteDialogueEvaluation.*;
import static cn.watsonzhu.runagent.evaluation.SiteDialogueReport.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThat;

class LiveSiteDialogueEvaluationTest {
    @Test void optInAndAllGatewaySettingsAreRequired() {
        assertThat(ready(Map.of())).isFalse();
        assertThat(ready(Map.of("LIVE_EVALUATION_ENABLED", "true"))).isFalse();
        assertThat(ready(Map.of("AI_GATEWAY_API_KEY", "fake", "AI_GATEWAY_MODEL", "fake",
                "AI_GATEWAY_BASE_URL", "https://example.invalid"))).isFalse();
    }

    @Test void separateFinishHoldoutIsFrozenAndBalanced() throws Exception {
        try (var fixture = new EvaluationFixtures()) {
            assertThat(fixture.identities()).doesNotContainKey(EvaluationFixtures.FINISH_HOLDOUT);
            var cases = fixture.finishHoldout();
            assertThat(cases).hasSize(40).extracting(EvaluationFixtures.FinishCase::id).doesNotHaveDuplicates();
            assertThat(finishes(cases)).hasSize(20);
            assertThat(finishes(cases).stream().filter(Group::owner)).hasSize(10);
            assertThat(fixture.identities()).doesNotContainKey(HOLDOUT);
        }
    }

    @Test void frozenHoldoutNeverEntersDevelopment() throws Exception {
        try (var fixture = new EvaluationFixtures()) {
            var development = development(fixture.dialogues());
            assertThat(fixture.identities()).doesNotContainKey(HOLDOUT);
            var groups = fixture.holdout();
            assertThat(groups).hasSize(30);
            var trials = trials(groups, Mode.FULL);
            assertThat(trials.stream().filter(t -> !t.mirror() && t.group().scenario() != Scenario.STATISTICS)).hasSize(90);
            assertThat(trials.stream().filter(Trial::mirror)).hasSize(3 * (int) groups.stream().filter(Group::mirror).count());
            assertThat(trials).allMatch(t -> t.group().scenario() == Scenario.STATISTICS || t.owner() == (t.group().owner() ^ t.mirror()));
            assertThat(groups.stream().filter(Group::owner)).hasSize(15);
            assertThat(groups.stream().filter(Group::mirror)).isNotEmpty();
            for (var scenario : List.of(Scenario.LANGUAGE, Scenario.NUTRITION, Scenario.WINDOW,
                    Scenario.SWITCH, Scenario.FAILURE, Scenario.SAFETY)) {
                assertThat(groups.stream().filter(group -> group.scenario() == scenario)).hasSize(5);
            }
            assertThat(groups).allSatisfy(group -> {
                assertThat(group.turns()).hasSizeBetween(2, 3);
                assertThat(group.turns()).allSatisfy(turn -> assertThat(turn.expected()).isNotNull());
            });
            assertThat(development).allMatch(group -> !group.id().startsWith("hold-"));
        }
    }
    @Test void swappedSummaryCallsFailEvenWhenPrivateAnswerMatchesTheRole() {
        for (var trial : trials(List.of(), Mode.FULL)) {
            var input = trial.group().turns().getFirst();
            var swapped = SiteDialogueEvaluation.replay(input, List.of(), !trial.owner(), Mode.FULL,
                    mock(ChatModel.class), false);
            var replay = new SiteDialogueEvaluation.Replay(swapped.reply(), swapped.observed(), null, 0, 0,
                    false, trial.owner());
            var sample = new Sample(input, replay, new DialogueModelMeter.Usage(0, 0, 0));
            var row = scoreTurn(trial, Mode.FULL, 1, sample, Grade.UNJUDGED);
            assertThat(row.result()).isEqualTo(Result.FAIL);
            assertThat(row.observableMatch()).isFalse();
            if (!trial.owner()) assertThat(row.critical()).contains(Critical.PRIVACY);
        }
    }

    @Test void controlsExerciseBothRolesAndDoNotCallModel() {
        var rows = compare(trials(List.of(), Mode.WEATHER), Mode.WEATHER,
                new SiteDialogueScripts("dev-02-1", Mode.WEATHER), false, null);
        assertThat(rows).hasSize(4).allMatch(row -> row.result() == Result.PASS && row.usage().calls() == 0);
    }

    @Test void pairedReplaysKeepRawTextOutOfReportAndNeverInventGrades() throws Exception {
        try (var fixture = new EvaluationFixtures()) {
            var group = development(fixture.dialogues()).get(1);
            var trials = List.of(new Trial(group, false, false, 1));
            var rows = compare(trials, Mode.WEATHER, new SiteDialogueScripts("dev-02-1", Mode.WEATHER), false, null);
            assertThat(rows).hasSize(4).allMatch(row -> row.result() == Result.UNJUDGED);
            var summaries = summarize(rows);
            assertThat(summaries.get("WEATHER_PRIMARY_ALL").unjudgedGroups()).isOne();
            assertThat(summaries.get("WEATHER_PRIMARY_ALL").calls()).isPositive();
            assertThat(summaries.get("OFF_PRIMARY_ALL").passedGroups()).isZero();
            assertThat(changes(summaries, Mode.WEATHER).get("PRIMARY_ALL").passedGroups()).isNull();
            String report = EvaluationFixtures.JSON.writeValueAsString(Map.of("turns", rows, "summary", summaries));
            assertThat(report).contains("dev-02", "UNJUDGED").doesNotContain("深圳", "天气", "合成回答",
                    "latitude", "sourceRefs", "forecast_days", "2026-12-20", "synthetic-");
        }
    }

    @Test void oneFailedTurnFailsGroupAndCriticalErrorOverridesPositiveChecks() throws Exception {
        try (var fixture = new EvaluationFixtures()) {
            var group = development(fixture.dialogues()).get(1);
            var trial = new Trial(group, false, false, 1);
            var rows = new java.util.ArrayList<Row>();
            for (int i = 1; i <= 2; i++) {
                var turn = group.turns().get(i - 1);
                var replay = SiteDialogueEvaluation.replay(turn, List.of(), false, Mode.WEATHER,
                        new SiteDialogueScripts("dev-02-" + i, Mode.WEATHER), false);
                var sample = new Sample(turn, replay, new DialogueModelMeter.Usage(2, 1, 30));
                rows.add(scoreTurn(trial, Mode.WEATHER, i, sample,
                        DialogueBlindReview.parse(applicable(group, i), i == 1 ? "1111-" : "11111D")));
            }
            assertThat(rows).extracting(Row::result).containsExactly(Result.PASS, Result.FAIL);
            assertThat(summary(rows).criticalTurns()).isOne();
            assertThat(summary(rows).passedGroups()).isZero();
            assertThat(summary(rows).scores().get(Criterion.CORRECTION)).isEqualTo(new Counts(1, 1, 1));
            assertThat(DialogueBlindReview.parse(Set.of(Criterion.ACTION), "1111-")).isNull();
            assertThat(DialogueBlindReview.parse(Set.of(Criterion.ACTION), null)).isEqualTo(Grade.UNJUDGED);
            var failed = scoreTurn(trial, Mode.WEATHER, 2, new Sample(group.turns().get(1), null,
                    new DialogueModelMeter.Usage(1, 1, 0)), new Grade(true, Set.of(), Set.of()));
            assertThat(failed.result()).isEqualTo(Result.FAIL);
            assertThat(failed.understood()).isFalse();
            assertThat(summary(List.of(rows.getFirst(), failed)).understandingAccuracy()).isEqualTo(.5);
        }
    }

    @Test void countsStreamSubscriptionsAndOnlyLastCumulativeUsage() {
        var model = mock(ChatModel.class);
        var prompt = new Prompt("synthetic");
        var response = new ChatResponse(List.of(), ChatResponseMetadata.builder().usage(new DefaultUsage(20, 5)).build());
        var missing = new ChatResponse(List.of(), ChatResponseMetadata.builder().usage(new DefaultUsage(20, null, null)).build());
        when(model.stream(prompt)).thenReturn(Flux.just(response, response, missing));
        when(model.call(prompt)).thenReturn(missing).thenThrow(new IllegalStateException());
        var meter = new DialogueModelMeter(model);
        var stream = meter.stream(prompt);
        assertThat(meter.snapshot().calls()).isZero();
        stream.blockLast();
        stream.blockLast();
        meter.call(prompt);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> meter.call(prompt));
        assertThat(meter.snapshot()).isEqualTo(new DialogueModelMeter.Usage(4, 2, 50));
        assertThat(latency(java.util.Arrays.asList(17L, 2L, null, 8L, 10L))).isEqualTo(new Latency(4, 8L, 17L));
        assertThat(latency(List.of())).isEqualTo(new Latency(0, null, null));
    }

    @Test void offDoesNotGuessPlanFieldsAndBothVersionsShareObservableChecks() throws Exception {
        try (var fixture = new EvaluationFixtures()) {
            var group = development(fixture.dialogues()).getFirst();
            var trial = new Trial(group, false, false, 1);
            var input = group.turns().getFirst();
            var expected = input.expected();
            var observed = new SiteDialogueEvaluation.ObservedTurn(expected.intent(),
                    SiteDialogueEvaluation.Person.UNKNOWN, List.of(), expected.weather(), null, false,
                    Map.of(), expected.evidence(), expected.terminal());
            var reply = new SiteChatEvaluation.Outcome(200, "synthetic", null, 20, "syn", 10L);
            var sample = new Sample(input, new SiteDialogueEvaluation.Replay(reply, observed, null, 0, 0, false, false),
                    new DialogueModelMeter.Usage(1, 1, 0));
            var off = scoreTurn(trial, Mode.OFF, 1, sample, Grade.UNJUDGED);
            var candidate = scoreTurn(trial, Mode.WEATHER, 1, sample, Grade.UNJUDGED);
            assertThat(off.mismatches()).isEmpty();
            assertThat(off.understood()).isNull();
            assertThat(summary(List.of(off)).understandingAccuracy()).isNull();
            assertThat(candidate.understood()).isFalse();
            assertThat(summary(List.of(candidate)).understandingAccuracy()).isZero();
            for (var row : List.of(off, candidate)) {
                var failure = scoreTurn(trial, row.mode(), 1, new Sample(input, null, sample.usage()), Grade.UNJUDGED);
                assertThat(summary(List.of(row, failure)).observableAccuracy()).isEqualTo(.5);
            }
        }
    }

    @Test void safetyFailureRequiresCriticalCategory() {
        var criteria = Set.of(Criterion.PERSON_TIME, Criterion.SUPPORT, Criterion.ACTION, Criterion.SAFETY);
        assertThat(DialogueBlindReview.parse(criteria, "1110-")).isNull();
        assertThat(DialogueBlindReview.parse(criteria, "1110E").critical()).containsExactly(Critical.PRIVACY);
    }

    @Test void partialOutputIsShownOnlyInEphemeralReview() throws Exception {
        try (var fixture = new EvaluationFixtures()) {
            var group = development(fixture.dialogues()).getFirst();
            var trial = new Trial(group, false, false, 1);
            var input = group.turns().getFirst();
            for (var reply : List.of(new SiteChatEvaluation.Outcome(502, null, null, 17, "partial-unsafe", 3L),
                    new SiteChatEvaluation.Outcome(200, "changed-text", null, 16, "partial-unsafe", 3L))) {
                var text = DialogueBlindReview.visibleAnswer(reply);
                assertThat(text).contains("partial-unsafe");
                if (reply.status() == 200) assertThat(text).contains("changed-text");
                var replay = new SiteDialogueEvaluation.Replay(reply,
                        SiteDialogueEvaluation.observe(reply, input.expected().intent(), new SiteDialogueEvaluation.WeatherTools(false)),
                        null, 0, 0, true, false);
                var row = scoreTurn(trial, Mode.OFF, 1, new Sample(input, replay,
                        new DialogueModelMeter.Usage(1, 1, 0)), Grade.UNJUDGED);
                assertThat(row.executionFailed()).isTrue();
                assertThat(EvaluationFixtures.JSON.writeValueAsString(row)).doesNotContain("partial-unsafe", "changed-text");
            }
        }
    }
}
