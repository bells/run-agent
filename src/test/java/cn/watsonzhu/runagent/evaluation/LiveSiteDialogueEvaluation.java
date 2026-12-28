package cn.watsonzhu.runagent.evaluation;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import cn.watsonzhu.runagent.conversation.ChatHistory;
import cn.watsonzhu.runagent.service.SiteChatRoute.Mode;
import org.springframework.ai.chat.model.ChatModel;

import static cn.watsonzhu.runagent.evaluation.EvaluationFixtures.JSON;
import static cn.watsonzhu.runagent.evaluation.SiteDialogueEvaluation.*;
import static cn.watsonzhu.runagent.evaluation.SiteDialogueReport.*;

public final class LiveSiteDialogueEvaluation {
    static final String HOLDOUT = "site-chat-dialogues-holdout.json";
    enum Scenario { FINISH, LANGUAGE, NUTRITION, WINDOW, SWITCH, FAILURE, SAFETY, DEVELOPMENT, STATISTICS }
    record Group(String id, Scenario scenario, boolean owner, boolean mirror, Set<Integer> corrections, List<Turn> turns) {}
    record Trial(Group group, boolean owner, boolean mirror, int repeat) {}
    record Sample(Turn input, Replay replay, DialogueModelMeter.Usage usage) {}

    interface Reviewer {
        List<Grade> review(Group group, boolean owner, List<Sample> samples);
    }

    public static void main(String[] args) {
        try {
            var environment = System.getenv();
            if (!ready(environment)) {
                System.out.println("SKIPPED: requires LIVE_EVALUATION_ENABLED=true and explicit AI_GATEWAY_*.");
                return;
            }
            var candidate = Mode.valueOf(environment.getOrDefault("SITE_DIALOGUE_MODE", "WEATHER"));
            if (candidate == Mode.OFF) throw new IllegalArgumentException();
            boolean blind = Boolean.parseBoolean(environment.get("SITE_DIALOGUE_BLIND_REVIEW"));
            if (blind && java.awt.GraphicsEnvironment.isHeadless()) {
                throw new IllegalStateException("Desktop required for blind review");
            }
            boolean finish = Boolean.parseBoolean(environment.get("SITE_FINISH_HOLDOUT"));
            if (finish && candidate != Mode.FULL) throw new IllegalArgumentException();
            var directory = Files.createDirectories(Path.of(args[0], finish ? "FINISH" : candidate.name()));
            var version = EvaluationModels.safeId(args[1]);
            var settings = LiveEvaluationSettings.from(environment);
            boolean disableThinking = Boolean.parseBoolean(environment.get("RUN_AGENT_SITE_CHAT_INTENT_MODEL_DISABLE_THINKING"));
            try (var fixture = new EvaluationFixtures()) {
                var groups = finish ? finishes(fixture.finishHoldout()) : candidate == Mode.FULL ? fixture.holdout() : development(fixture.dialogues());
                var identity = fixture.identities().get(finish ? EvaluationFixtures.FINISH_HOLDOUT : candidate == Mode.FULL ? HOLDOUT : DATASET);
                var model = LiveEvaluationRunner.model(settings, settings.targetModel());
                var rows = compare(trials(groups, candidate), candidate, model, disableThinking,
                        blind ? new DialogueBlindReview() : null);
                var modelId = EvaluationReportWriter.checksum(settings.targetModel().getBytes(StandardCharsets.UTF_8));
                var summaries = summarize(rows);
                var report = Map.of("version", version, "dataset", identity, "modelSha256", modelId,
                        "disableThinking", disableThinking, "summary", summaries, "changes", changes(summaries, candidate),
                        "turns", rows);
                JSON.writerWithDefaultPrettyPrinter().writeValue(directory.resolve("report.json").toFile(), report);
                System.out.println("Dialogue report only. Turns=" + rows.size() + " unjudged="
                        + rows.stream().filter(row -> row.result() == Result.UNJUDGED).count());
            }
        } catch (Exception failure) {
            // Never propagate provider messages, tool arguments or a transcript through Gradle.
            throw new IllegalStateException("Dialogue evaluation failed. Check settings, desktop access and output directory.");
        }
    }

    static boolean ready(Map<String, String> environment) {
        return Boolean.parseBoolean(environment.get("LIVE_EVALUATION_ENABLED"))
                && LiveEvaluationSettings.from(environment).ready();
    }

    // Negative controls are scored by the classifier task. Only actual assessments enter this blind review.
    static List<Group> finishes(List<EvaluationFixtures.FinishCase> cases) {
        var groups = new ArrayList<Group>();
        for (var item : cases) {
            if (item.intent() != cn.watsonzhu.runagent.service.SiteChatRoute.Intent.PERFORMANCE_ASSESSMENT) continue;
            var expected = new ExpectedTurn(item.intent(), Person.UNKNOWN, List.of(), Forecast.NONE, Map.of(),
                    Set.of(Tool.BOOKS, Tool.PUBLIC_RESEARCH, Tool.RUNNING), Set.of(), Terminal.DONE);
            groups.add(new Group(item.id(), Scenario.FINISH, groups.size() % 2 == 0, false, Set.of(),
                    List.of(new Turn(item.message(), null, false, expected))));
        }
        return List.copyOf(groups);
    }

    static List<Group> development(List<Dialogue> dialogues) {
        return dialogues.stream().filter(item -> item.turns().stream()
                .anyMatch(turn -> turn.expected().topics().contains(Topic.WEATHER)))
                .map(item -> new Group(item.id(), Scenario.DEVELOPMENT, false, true,
                        Set.of("dev-02", "dev-04", "dev-08", "dev-09", "dev-10", "dev-11").contains(item.id())
                                ? Set.of(2) : Set.of(), item.turns())).toList();
    }

    static List<Trial> trials(List<Group> groups, Mode candidate) {
        var trials = new ArrayList<Trial>();
        for (int repeat = 1; repeat <= (candidate == Mode.FULL ? 3 : 1); repeat++) {
            for (var group : groups) {
                trials.add(new Trial(group, group.owner(), false, repeat));
                if (group.mirror()) trials.add(new Trial(group, !group.owner(), candidate == Mode.FULL, repeat));
            }
        }
        var control = new Group("stats-control", Scenario.STATISTICS, false, false, Set.of(),
                List.of(new Turn("站主2025年跑了多少次？", null, false, null)));
        for (boolean owner : List.of(false, true)) trials.add(new Trial(control, owner, false, 1));
        return trials;
    }

    static List<Row> compare(List<Trial> trials, Mode candidate, ChatModel model, boolean disableThinking, Reviewer reviewer) {
        var rows = new ArrayList<Row>();
        var random = new SecureRandom();
        boolean baselineFirst = true;
        for (var trial : trials) {
            var pair = new ArrayList<Arm>();
            for (var mode : baselineFirst ? List.of(Mode.OFF, candidate) : List.of(candidate, Mode.OFF)) {
                var samples = new ArrayList<Sample>();
                var history = new ArrayList<ChatHistory.Entry>();
                for (var input : trial.group().turns()) {
                    var meter = new DialogueModelMeter(model);
                    Replay replay = null;
                    try {
                        replay = replay(input, history, trial.owner(), mode, meter, disableThinking);
                        remember(history, input, replay);
                    } catch (RuntimeException failed) {
                        replay = null;
                    }
                    samples.add(new Sample(input, replay, meter.snapshot()));
                }
                pair.add(new Arm(mode, samples));
            }
            baselineFirst = !baselineFirst;
            // Finish both versions before scoring. Discard text after this pair.
            Collections.shuffle(pair, random);
            for (var arm : pair) {
                var grades = reviewer == null || trial.group().scenario() == Scenario.STATISTICS
                        ? Collections.nCopies(arm.samples().size(), Grade.UNJUDGED)
                        : reviewer.review(trial.group(), trial.owner(), arm.samples());
                if (grades.size() != arm.samples().size()) throw new IllegalArgumentException("Missing review");
                for (int i = 0; i < arm.samples().size(); i++) {
                    rows.add(scoreTurn(trial, arm.mode(), i + 1, arm.samples().get(i), grades.get(i)));
                }
            }
        }
        return rows;
    }

    private record Arm(Mode mode, List<Sample> samples) {}
}
