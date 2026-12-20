package cn.watsonzhu.runagent.evidence;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.Optional;

import cn.watsonzhu.runagent.service.AdviceCandidate.Nutrition;
import cn.watsonzhu.runagent.service.AdviceCandidate.Topic;
import cn.watsonzhu.runagent.service.AdvicePlan;
import cn.watsonzhu.runagent.service.AdvicePlan.Quantities;

/** Arithmetic on unit-checked user statements only. The remainder is carbohydrate, not another serving. */
public record FuelingCalculation(Quantities inputs, BigDecimal numerator, BigDecimal divisor) {
    public static Optional<FuelingCalculation> from(AdvicePlan plan) {
        if (plan == null || !plan.activeTopics().contains(Topic.FUELING)
                || plan.nutrition() != Nutrition.FUELING || plan.activeTopics().contains(Topic.SUPPLEMENT)) {
            return Optional.empty();
        }
        var q = plan.quantities();
        if (q == null || !positive(q.duration()) || !positive(q.carbPerServing())
                || !positive(q.trainedCarbRate()) || q.drinkCarbs() == null || q.drinkCarbs().signum() < 0) {
            return Optional.empty();
        }
        // Keep minutes as a fraction until after the whole-pack division: 100/60 h can round either way.
        var divisor = q.inMinutes() ? BigDecimal.valueOf(60) : BigDecimal.ONE;
        var numerator = q.trainedCarbRate().multiply(q.duration()).subtract(q.drinkCarbs().multiply(divisor));
        return numerator.signum() > 0 ? Optional.of(new FuelingCalculation(q, numerator, divisor)) : Optional.empty();
    }

    public BigDecimal remainingGrams() { return numerator.divide(divisor, MathContext.DECIMAL128); }

    private static boolean positive(BigDecimal value) { return value != null && value.signum() > 0; }
    private static String display(BigDecimal value) { return value.stripTrailingZeros().toPlainString(); }

    private static String grams(BigDecimal value) {
        var rounded = value.setScale(2, RoundingMode.HALF_UP);
        if (rounded.signum() == 0) return "不足 0.01 g";
        return (rounded.compareTo(value) == 0 ? "" : "约 ") + display(rounded) + " g";
    }

    public String summary() {
        var parts = numerator.divideAndRemainder(inputs.carbPerServing().multiply(divisor));
        String unit = inputs.servingUnit();
        String amount = parts[0].signum() == 0 ? "不足一" + unit : display(parts[0]) + " " + unit;
        if (parts[1].signum() > 0 && parts[0].signum() > 0) {
            amount += "另余 " + grams(parts[1].divide(divisor, MathContext.DECIMAL128)) + " 碳水";
        }
        String duration = display(inputs.duration()) + (inputs.inMinutes() ? " 分钟" : " h");
        return "按练过的摄入量换算，" + display(inputs.trainedCarbRate()) + " g/h × " + duration
                + " − 饮料碳水 " + display(inputs.drinkCarbs()) + " g，剩余 " + grams(remainingGrams())
                + " 碳水。按每" + unit + " " + display(inputs.carbPerServing()) + " g 碳水折合" + amount
                + "。这只是换算，按实际耐受调整，无需凑整。";
    }
}
