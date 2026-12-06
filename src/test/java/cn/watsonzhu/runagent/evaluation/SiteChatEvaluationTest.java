package cn.watsonzhu.runagent.evaluation;

import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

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
