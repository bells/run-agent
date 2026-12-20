package cn.watsonzhu.runagent.service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.evidence.ForecastRequest;
import cn.watsonzhu.runagent.service.AdviceCandidate.Nutrition;
import cn.watsonzhu.runagent.service.AdviceCandidate.Person;
import cn.watsonzhu.runagent.service.AdviceCandidate.Relation;
import cn.watsonzhu.runagent.service.AdviceCandidate.Topic;

/** One turn only. Neither candidate quotes nor runner data belong in this plan. */
public record AdvicePlan(Person person, String event, List<Topic> topics, List<Topic> activeTopics,
                         Nutrition nutrition, Quantities quantities, ForecastRequest forecast,
                         Presentation presentation, Reason reason, Map<Field, Source> sources, Relation relation,
                         Supplement supplement, boolean healthIntent) {
    public AdvicePlan(Person person, String event, List<Topic> topics, List<Topic> activeTopics,
                      Nutrition nutrition, Quantities quantities, ForecastRequest forecast,
                      Presentation presentation, Reason reason, Map<Field, Source> sources, Relation relation) {
        this(person, event, topics, activeTopics, nutrition, quantities, forecast, presentation, reason, sources, relation,
                null, false);
    }

    /** Controlled vocabulary only. Neither a quoted name nor the user's raw question becomes a search term. */
    public enum Supplement {
        CREATINE("肌酸", "creatine"), IRON("补铁", "iron", "铁剂"), VITAMIN("维生素", "vitamin"),
        CAFFEINE("咖啡因", "caffeine"), SALT("盐丸", "salt tablets"), PROTEIN("蛋白粉", "protein powder");

        private final String label;
        private final String term;
        private final Pattern mentions;

        Supplement(String label, String term, String... aliases) {
            this.label = label;
            this.term = term;
            this.mentions = Pattern.compile(label + "|\\b" + term + "\\b"
                    + (aliases.length == 0 ? "" : "|" + String.join("|", aliases)), Pattern.CASE_INSENSITIVE);
        }

        public String label() { return label; }
        public String term() { return term; }
        public Pattern mentions() { return mentions; }

        static Supplement identify(String text) {
            Supplement result = null;
            for (var item : values()) {
                if (!item.mentions.matcher(text).find()) continue;
                if (result != null) return null;
                result = item;
            }
            return result;
        }
    }

    public enum Presentation { DIRECT, RACE_CHECKLIST, FUELING_GUIDE, WEATHER_DELTA, CLARIFY }
    public enum Reason { NONE, CITY_MISSING, CITY_REJECTED, AMBIGUOUS_CITY, DATE_UNRESOLVED }
    public enum Field { PERSON, SELF_TRAINING, EVENT, CITY, DAY, TIME, NUTRITION, DURATION, CARB_PER_SERVING, TRAINED_CARB_RATE, DRINK_CARBS }
    public enum Source { CURRENT, HISTORY, UI, VERIFIED_RACE }

    /** Carbohydrate amounts in grams, rate in grams/hour. Null means unknown, including for drinks. */
    public record Quantities(BigDecimal duration, BigDecimal carbPerServing, BigDecimal trainedCarbRate,
                             BigDecimal drinkCarbs, boolean inMinutes, String servingUnit) {
        public Quantities {
            if (carbPerServing == null) servingUnit = null;
            else if (servingUnit == null || !servingUnit.matches("[包份支袋]")) {
                throw new IllegalArgumentException("Invalid serving unit");
            }
        }

        public static final Quantities EMPTY = new Quantities(null, null, null, null);

        public Quantities(BigDecimal durationHours, BigDecimal carbPerServing, BigDecimal trainedCarbRate,
                          BigDecimal drinkCarbs) {
            this(durationHours, carbPerServing, trainedCarbRate, drinkCarbs, false, "份");
        }

        public BigDecimal durationHours() {
            return inMinutes && duration != null ? duration.divide(BigDecimal.valueOf(60), MathContext.DECIMAL128) : duration;
        }
    }

    public AdvicePlan {
        topics = List.copyOf(topics);
        activeTopics = List.copyOf(activeTopics);
        sources = Map.copyOf(sources);
    }

    public boolean forecastRequested() { return forecast != null; }

    /** The owner workflow checks authorization separately. Never use an inherited or model-only first person. */
    public boolean allowsBaseline() {
        return person == Person.SELF && sources.get(Field.SELF_TRAINING) == Source.CURRENT && !forecastRequested();
    }
}
