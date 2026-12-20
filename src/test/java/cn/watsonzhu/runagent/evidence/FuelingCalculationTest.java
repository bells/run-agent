package cn.watsonzhu.runagent.evidence;

import java.util.List;
import java.util.Optional;

import cn.watsonzhu.runagent.service.AdviceCandidate;
import cn.watsonzhu.runagent.service.AdviceCandidate.*;
import cn.watsonzhu.runagent.service.AdvicePlan;
import cn.watsonzhu.runagent.service.AdvicePlanner;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter.Decision;
import cn.watsonzhu.runagent.service.SiteChatRoute.Intent;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FuelingCalculationTest {
    @Test
    void doesNotAssumeDrinkCarbsOrRoundUp() {
        var plan = plan("每包碳水25克", "饮料合计碳水30克");
        var calculation = FuelingCalculation.from(plan).orElseThrow();
        assertThat(calculation.remainingGrams()).isEqualByComparingTo("50");
        assertThat(calculation.summary()).contains("40 g/h", "2 h", "30 g", "25 g", "50 g", "2 包");
        assertThat(FuelingCalculation.from(plan("每包碳水25克", "饮料合计碳水20克")).orElseThrow().summary())
                .contains("60 g", "2 包", "10 g").doesNotContain("3 包");
        for (var drink : List.of("饮料未知", "饮料合计500毫升", "饮料合计碳水80克", "饮料合计碳水90克")) {
            assertThat(FuelingCalculation.from(plan("每包碳水25克", drink))).isEmpty();
        }
        for (var serving : List.of("每包净重25克", "每包碳水0克", "每包碳水25毫克", "肌酸每包碳水25克")) {
            assertThat(FuelingCalculation.from(plan(serving, "只喝水"))).isEmpty();
        }
    }

    @Test
    void preservesTheDeclaredServingUnitEvenWhenOnePackContainsTwoServings() {
        for (String unit : List.of("份", "袋", "支")) {
            var result = FuelingCalculation.from(plan("每" + unit + "碳水25克", "饮料共30克碳水，每包两份",
                    "2小时", "练过", "40克")).orElseThrow();
            assertThat(result.summary()).contains("每" + unit + " 25 g", "2 " + unit).doesNotContain("包");
        }
    }

    @Test
    void rejectsDrinkRatesAndBottleLabelsEvenWithTotalKeywords() {
        for (var label : List.of("饮料每小时共含碳水30克", "饮料每瓶总碳水30克", "饮料共含碳水30g/h", "饮料合计碳水30克/瓶")) {
            assertThat(FuelingCalculation.from(plan("每包碳水25克", label))).as(label).isEmpty();
        }
    }

    @Test
    void rejectsNegatedPracticeEvenWhenTheQuotedNumberIsCorrect() {
        for (String practice : List.of("未练过", "从未试过", "还不习惯", "没在训练中试过", "不曾练过")) {
            assertThat(FuelingCalculation.from(plan("每包碳水25克", "只喝水", "2小时", practice, "40克")))
                    .as(practice).isEmpty();
        }
        assertThat(FuelingCalculation.from(plan("每包碳水25克", "只喝水", "2小时", "试过没问题", "40克")))
                .isPresent();
    }

    @Test
    void computesWholePacksBeforeRoundingMinuteConversions() {
        for (String duration : List.of("100分钟", "100 min")) {
            var calculation = FuelingCalculation.from(plan("每包碳水25克", "只喝水", duration, "练过", "30克")).orElseThrow();
            assertThat(calculation.remainingGrams()).isEqualByComparingTo("50");
            assertThat(calculation.summary()).contains("100", "50 g", "2 包").doesNotContain("另余", "66666");
        }
        var partial = FuelingCalculation.from(plan("每包碳水25克", "只喝水", "110分钟", "练过", "30克")).orElseThrow();
        assertThat(partial.summary()).contains("55 g", "2 包", "另余 5 g").doesNotContain("33333");
        var recurring = FuelingCalculation.from(plan("每包碳水25克", "只喝水", "100分钟", "练过", "40克")).orElseThrow();
        assertThat(recurring.summary()).contains("2 包", "约", "66.67", "16.67").doesNotContain("66666");
    }

    private static AdvicePlan plan(String serving, String drink) {
        return plan(serving, drink, "2小时", "练过", "40克");
    }

    private static AdvicePlan plan(String serving, String drink, String duration, String practice, String rate) {
        var candidate = new AdviceCandidate(Relation.NEW, Person.UNKNOWN, null, null, null, null, null,
                List.of(Topic.FUELING), Nutrition.FUELING, new TextRef(0, "能量胶"), new TextRef(0, duration),
                new TextRef(0, serving), new TextRef(0, rate), new TextRef(0, drink.split("，")[0]));
        var decision = new Decision(Intent.PERSONAL_TRAINING_DECISION, null, false, false, null, null, candidate);
        return AdvicePlanner.resolve("能量胶怎么吃，预计" + duration + "，" + practice + "每小时碳水" + rate + "，" + serving + "，" + drink,
                List.of(), AdviceContext.NONE, Optional.of(decision));
    }
}
