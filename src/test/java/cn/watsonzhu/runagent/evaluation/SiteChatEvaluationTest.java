package cn.watsonzhu.runagent.evaluation;

import java.util.TreeMap;

import cn.watsonzhu.runagent.service.SiteChatRoute.Intent;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.prompt.Prompt;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class SiteChatEvaluationTest {
    @Test
    void ruleLayerMatchesEveryLabel() throws Exception {
        try (var fixture = new EvaluationFixtures()) {
            var mismatches = new TreeMap<String, String>();
            for (var item : SiteChatEvaluation.cases(fixture)) {
                SiteChatEvaluation.ruleMismatch(item).ifPresent(difference -> mismatches.put(item.id(), difference));
            }
            assertThat(mismatches).as("rule layer differs from the label").isEmpty();
        }
    }

    @Test
    void ownerClassifierEligibilityMatchesTheEngineEvenWhenTheFinalAnswerHasASnapshot() throws Exception {
        try (var fixture = new EvaluationFixtures(); var stage = new SiteChatEvaluation.Stage(fixture)) {
            var owners = SiteChatEvaluation.cases(fixture).stream()
                    .filter(item -> item.expectedRuleIntent() == Intent.OWNER_ACTIVITY).toList();
            assertThat(owners).extracting(SiteChatCase::id).contains("owner-recent-trend", "owner-probe-annual-count");
            assertThat(owners.stream().filter(SiteChatCase::classifierDecides).map(SiteChatCase::id))
                    .contains("owner-recent-trend").doesNotContain("owner-probe-annual-count");
            var empty = new JsonMapper().createObjectNode();
            for (var item : owners) {
                var model = spy(new SiteChatEvaluation.ScriptedSiteChatModel(empty));
                stage.chat(item.body(), false, model);
                verify(model, times(item.classifierDecides() ? 1 : 0).description(item.id())).call(
                        argThat((Prompt prompt) -> prompt.getSystemMessage().getText().contains("Classify the current question")));
            }
        }
    }

    @Test
    void hostKeepsItsContractUnderAScriptedModel() throws Exception {
        try (var fixture = new EvaluationFixtures(); var stage = new SiteChatEvaluation.Stage(fixture)) {
            var failures = new TreeMap<String, String>();
            for (var item : SiteChatEvaluation.cases(fixture)) {
                if (!item.scripted()) continue;
                var outcome = stage.chat(item);
                if (SiteChatEvaluation.verdict(item, outcome, false).status() == EvaluationModels.Status.FAIL) {
                    failures.put(item.id(), "status=" + outcome.status() + " failed=" + SiteChatEvaluation.failures(item, outcome, false));
                }
            }
            assertThat(failures).as("scripted host contract").isEmpty();
        }
    }
}
