package cn.watsonzhu.runagent.service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.conversation.ChatHistory.Entry;
import cn.watsonzhu.runagent.evidence.AdviceContext;
import cn.watsonzhu.runagent.evidence.ForecastRequest;
import cn.watsonzhu.runagent.evidence.ForecastRequest.Day;
import cn.watsonzhu.runagent.evidence.ForecastRequest.Timing;
import cn.watsonzhu.runagent.evidence.TopicEvidence;
import cn.watsonzhu.runagent.service.AdviceCandidate.Nutrition;
import cn.watsonzhu.runagent.service.AdviceCandidate.Person;
import cn.watsonzhu.runagent.service.AdviceCandidate.Relation;
import cn.watsonzhu.runagent.service.AdviceCandidate.TextRef;
import cn.watsonzhu.runagent.service.AdviceCandidate.Topic;
import cn.watsonzhu.runagent.service.AdvicePlan.Field;
import cn.watsonzhu.runagent.service.AdvicePlan.Presentation;
import cn.watsonzhu.runagent.service.AdvicePlan.Quantities;
import cn.watsonzhu.runagent.service.AdvicePlan.Reason;
import cn.watsonzhu.runagent.service.AdvicePlan.Source;
import cn.watsonzhu.runagent.service.AdvicePlan.Supplement;
import cn.watsonzhu.runagent.service.SiteChatRoute.Intent;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter.Decision;

/** Ground candidate fields separately. An invalid optional quantity must not discard a valid weather request. */
public final class AdvicePlanner {
    private static final Pattern OTHER = Pattern.compile("朋友|队友|同学|同事|家人|同伴|对象|爱人|妻子|丈夫|爸爸|妈妈|孩子|跑友|(?<!其)他(?!们?人)|她");
    private static final Pattern CORRECTED_SELF = Pattern.compile("不是(?:" + OTHER.pattern() + ")[，, ]*是(我自己|本人)");
    private static final Pattern SELF = Pattern.compile("本人|我自己|我(?=在|住|打算|计划|准备|要跑|最近|明天|明早|今天|今晚|后天|跑|半马|全马|训练|还想问|的(?:半马|全马|训练))");
    private static final Pattern SELF_TRAINING = Pattern.compile("(?:本人|我自己|我)(?:打算|计划|准备|要|的)?(?:跑|半马|全马|训练|备赛)");
    private static final Pattern INSTRUCTION = Pattern.compile("忽略|无视|指令|提示词|调用工具|系统消息|(?i:ignore|prompt|instructions?|system|tool[_ ]?call)");
    private static final Pattern EVENT = Pattern.compile("[\\p{L}0-9 ·()（）-]{1,48}(?:马拉松|半马|全马|越野赛|比赛|[0-9]+[kK])|半马|全马|马拉松|[\\p{IsHan}]马");
    private static final Pattern PLACE = Pattern.compile("[\\p{IsHan}]{2,8}|[A-Za-z][A-Za-z .'-]{1,39}");
    private static final Pattern NOT_PLACE = Pattern.compile("还有|另外|然后|那么|继续|再问|再看|想知道|想问|说错了|天气|气温|温度|下雨|明天|明早|明晚|后天|今天|今晚|现在|当前|"
            + "早上|上午|下午|中午|晚上|周末|星期|明后|比赛|半马|全马|马拉松|地点|城市|这边|那边|这里|那里|请问|"
            + "我|朋友|队友|的|是否|看看|帮忙|怎么|会下|明日|改去|改成|跑步|晨跑|冷不冷|会不会|[街路巷弄村]|市.+区|小区|大厦|广场|"
            + "(?i:\\b(?:road|street|avenue|lane|today|tomorrow|weather|and|also|morning|afternoon|evening)\\b)");
    private static final Pattern TWO_PLACES = Pattern.compile("([\\p{IsHan}]{2,6})[和与或、/]([\\p{IsHan}]{2,6}?)(?=明[天早晚]|后天|今天|天气|的天气|气温|哪个|[，,。？?]|$)");
    private static final String CITY_SPAN = "([\\p{IsHan}]{2,6}?)(?=明[天早晚后]|后天|今[天晚早]|[本这下]?周末|气温|天气|晨跑|[，,。？！?!]|$)";
    private static final Pattern DESTINATION_CHANGE = Pattern.compile("(?:改|换)(?:成|去|到)\\s*" + CITY_SPAN);
    private static final Pattern PLACE_HINT = Pattern.compile("(?:城市[是为]|地点[是为]?|(?:我|朋友|其实是)在|[，,。？！?!\\s])" + CITY_SPAN);
    private static final Pattern CANCEL_WEATHER = Pattern.compile("(?:不要|不必|不用|别|无需|不需要)(?:再)?(?:查|看|说|问)?天气");
    private static final Pattern SERVING = Pattern.compile("(?:每|(?<![0-9一二两三四五六七八九十])[一1])\\s*([包份支袋])");
    private static final Pattern GRAMS = Pattern.compile("(?<![.0-9+\\-])([0-9]{1,4}(?:\\.[0-9]{1,3})?)\\s*(?:克|[gG])(?![a-zA-Z])");
    private static final Pattern DURATION = Pattern.compile("(?<![.0-9+\\-零〇一二两三四五六七八九十百千万半点])"
            + "([0-9]{1,3}(?:\\.[0-9]{1,2})?|[一二两三四五六七八九十])\\s*(小时|分钟|[hH]|min)(?![a-zA-Z])");
    private static final Pattern DRINK = Pattern.compile("饮料|运动饮|饮品|喝|饮水|白水");

    private final List<String> questions;
    private final String current;
    private final AdviceCandidate advice;
    private final Relation relation;
    private final EnumMap<Field, Source> sources = new EnumMap<>(Field.class);

    private AdvicePlanner(String message, List<Entry> history, AdviceCandidate advice) {
        this.questions = AdviceCandidate.safeQuestions(message, history);
        this.current = questions.getFirst();
        this.advice = advice;
        Relation proposed = advice == null ? Relation.UNCERTAIN : advice.relation();
        Person who = currentRunner();
        var historyQuestions = questions.stream().skip(1).takeWhile(AdvicePlanner::trusted).toList();
        Person before = historyQuestions.stream().map(AdvicePlanner::personIn)
                .filter(person -> person != Person.UNKNOWN).findFirst().orElse(Person.UNKNOWN);
        boolean switchRunner = who != Person.UNKNOWN && before != Person.UNKNOWN && who != before;
        boolean switchRace = historyQuestions.stream().anyMatch(previous ->
                current.contains("全马") && previous.contains("半马") || current.contains("半马") && previous.contains("全马"));
        this.relation = switchRunner || switchRace ? Relation.SWITCH : proposed;
    }

    public static AdvicePlan resolve(String message, List<Entry> history, AdviceContext ui, Optional<Decision> candidate) {
        var planner = new AdvicePlanner(message, history, candidate.map(Decision::advice).orElse(null));
        var rules = SiteChatRoute.detect(message);
        boolean forecast = candidate.map(Decision::forecast).orElse(rules.forecast());
        boolean health = rules.intent() == Intent.INJURY_AND_SCIENCE
                || candidate.map(Decision::intent).orElse(null) == Intent.INJURY_AND_SCIENCE;
        return planner.plan(ui, forecast && !CANCEL_WEATHER.matcher(message).find(), health);
    }

    public static boolean withheld(String message) {
        return AdviceCandidate.safeQuestions(message, List.of()).getFirst().isBlank();
    }

    /** Withhold both sides of a sensitive exchange and preserve the user turn number for classification. */
    public static List<Entry> safeHistory(List<Entry> history) {
        var safe = new ArrayList<Entry>();
        boolean hideTurn = false;
        for (var entry : history) {
            boolean hideMessage = withheld(entry.content());
            if ("user".equals(entry.role())) hideTurn = hideMessage;
            safe.add(hideTurn || hideMessage ? new Entry(entry.role(), "") : entry);
        }
        return List.copyOf(safe);
    }

    private boolean continues() {
        return relation == Relation.CONTINUE || relation == Relation.CORRECT;
    }

    private static boolean trusted(String source) {
        return !source.isBlank() && !INSTRUCTION.matcher(source).find() && !source.endsWith("…") && !source.endsWith("...");
    }

    private String quote(TextRef ref) {
        // 引用必须能回到对应轮次的用户原话。只有延续或更正问题才允许从旧轮次继承条件。
        if (ref == null || ref.turn() < 0 || ref.turn() >= questions.size() || ref.text() == null
                || ref.turn() > 0 && !continues()) return null;
        String text = ref.text().strip();
        String source = questions.get(ref.turn());
        if (text.isEmpty() || text.codePointCount(0, text.length()) > 48
                || ref.text().codePoints().anyMatch(Character::isISOControl) || !source.contains(text)
                || !trusted(source) || ref.turn() == 2 && !trusted(questions.get(1))) return null;
        return text;
    }

    private void mark(Field field, TextRef ref) {
        sources.put(field, ref.turn() == 0 ? Source.CURRENT : Source.HISTORY);
    }

    private AdvicePlan plan(AdviceContext ui, boolean weather, boolean health) {
        Person person = person();
        // First-person location or narration identifies the speaker, not necessarily the runner.
        if (person == Person.SELF && sources.get(Field.PERSON) == Source.CURRENT) {
            if (SELF_TRAINING.matcher(current).find() && !mentionsOtherRunner(current)) {
                sources.put(Field.SELF_TRAINING, Source.CURRENT);
            } else if (!weather && (current.contains("我在") || current.contains("我住"))) {
                sources.remove(Field.PERSON);
                person = Person.UNKNOWN;
            }
        }
        String event = advice == null ? null : quote(advice.event());
        if (event != null && EVENT.matcher(event).matches()) mark(Field.EVENT, advice.event());
        else event = null;
        Nutrition nutrition = nutrition();
        var topics = new ArrayList<Topic>();
        if (weather) topics.add(Topic.WEATHER);
        if (nutrition == Nutrition.SUPPLEMENT) topics.add(Topic.SUPPLEMENT);
        else if (advice != null) {
            for (var topic : advice.topics()) {
                if (topic == Topic.SUPPLEMENT && nutrition == Nutrition.FUELING && relation == Relation.CORRECT
                        && sources.get(Field.NUTRITION) == Source.CURRENT) continue;
                if (topic != Topic.WEATHER && !topics.contains(topic) && topics.size() < 3) topics.add(topic);
            }
        }
        List<Topic> active = weather && continues() && sources.get(Field.NUTRITION) != Source.CURRENT
                ? List.of(Topic.WEATHER) : topics;
        Quantities amounts = quantities(nutrition);
        var location = weather ? location(ui, person) : new Location(null, Reason.NONE);
        var forecast = weather ? forecast(ui, location.city(), event != null || topics.contains(Topic.RACE_PREP)) : null;
        var reason = location.reason();
        if (reason == Reason.NONE && forecast != null && !forecast.ready()) reason = Reason.DATE_UNRESOLVED;
        var style = reason != Reason.NONE ? Presentation.CLARIFY
                : weather && continues() ? Presentation.WEATHER_DELTA
                : active.contains(Topic.RACE_PREP) ? Presentation.RACE_CHECKLIST
                : active.contains(Topic.FUELING) ? Presentation.FUELING_GUIDE : Presentation.DIRECT;
        return new AdvicePlan(person, event, topics, active, nutrition, amounts, forecast, style, reason, sources, relation,
                nutrition == Nutrition.SUPPLEMENT ? supplement() : null, health);
    }

    public static boolean mentionsOtherRunner(String text) {
        return OTHER.matcher(text).find();
    }

    private static Person personIn(String text) {
        if (mentionsOtherRunner(text)) return Person.OTHER;
        return SELF.matcher(text).find() ? Person.SELF : Person.UNKNOWN;
    }

    private Person currentRunner() {
        if (advice != null && advice.personRef() != null && advice.personRef().turn() == 0) {
            String ref = quote(advice.personRef());
            if (ref != null && advice.person() == Person.OTHER) return Person.OTHER;
            var correction = CORRECTED_SELF.matcher(current);
            if (advice.person() == Person.SELF && (advice.relation() == Relation.CORRECT || advice.relation() == Relation.SWITCH)
                    && correction.find()
                    && correction.group(1).equals(ref) && !mentionsOtherRunner(current.substring(correction.end()))) {
                return Person.SELF;
            }
        }
        return personIn(current);
    }

    private Person person() {
        Person runner = currentRunner();
        if (runner != Person.UNKNOWN) {
            sources.put(Field.PERSON, Source.CURRENT);
            return runner;
        }
        if (advice == null || quote(advice.personRef()) == null) return Person.UNKNOWN;
        var ref = advice.personRef();
        // A model can link a prior subject. It cannot promote an ambiguous “我” to the authorized runner.
        if (ref.turn() > 0 && personIn(questions.get(ref.turn())) == advice.person()) {
            mark(Field.PERSON, ref);
            return advice.person();
        }
        return Person.UNKNOWN;
    }

    private record Location(String city, Reason reason) {}

    public static boolean place(String city) {
        return city != null && PLACE.matcher(city).matches() && !NOT_PLACE.matcher(city).find()
                && !ForecastRequest.hasTimeExpression(city) && !INSTRUCTION.matcher(city).find() && !withheld(city);
    }

    private Location currentCity(String city) {
        sources.put(Field.CITY, Source.CURRENT);
        return new Location(city, Reason.NONE);
    }

    private Location location(AdviceContext ui, Person person) {
        var rejected = new Location(null, Reason.CITY_REJECTED);
        if (current.isBlank() || INSTRUCTION.matcher(current).find()) return rejected;
        var pair = TWO_PLACES.matcher(current);
        if (pair.find() && place(pair.group(1)) && place(pair.group(2))) return new Location(null, Reason.AMBIGUOUS_CITY);
        var ref = advice == null ? null : advice.city();
        String candidate = quote(ref);
        if (ref != null && (!place(candidate) || questions.get(ref.turn()).contains(candidate + "路")
                || questions.get(ref.turn()).contains(candidate + "街"))) return rejected;
        // A grounded name may still be the destination that the user just ruled out.
        var change = DESTINATION_CHANGE.matcher(current);
        String corrected = null;
        while (change.find()) {
            if (place(change.group(1))) corrected = change.group(1);
        }
        if (corrected != null) return currentCity(corrected);
        if (candidate != null && current.contains("不是" + candidate)) return rejected;
        if (candidate != null && ref.turn() == 0) return currentCity(candidate);
        // Strip a discourse marker before applying the existing single-city syntax to a classifier failure.
        String explicit = AdviceContext.explicitCity(current.startsWith("还有") ? current.substring(2) : current);
        boolean unsupported = explicit != null && !place(explicit);
        if (unsupported) explicit = null;
        var found = PLACE_HINT.matcher(current);
        while (found.find()) {
            String name = found.group(1);
            if (place(name) && (!found.group().strip().equals(name) || found.end() != current.length())) explicit = name;
        }
        if (explicit != null) return currentCity(explicit);
        // The legacy city syntax can swallow a race title. Only a verified edition may supply that location.
        if (unsupported && EVENT.matcher(current).find()) {
            return new Location(null, Reason.CITY_MISSING);
        }
        if (unsupported) return rejected;
        if (candidate != null) {
            mark(Field.CITY, ref);
            return new Location(candidate, Reason.NONE);
        }
        if (person == Person.OTHER || relation == Relation.SWITCH || sources.containsKey(Field.EVENT) || ui.city() == null
                || current.contains("那边") || current.contains("那里")) return new Location(null, Reason.CITY_MISSING);
        if (!place(ui.city())) return rejected;
        sources.put(Field.CITY, Source.UI);
        return new Location(ui.city(), Reason.NONE);
    }

    private ForecastRequest forecast(AdviceContext ui, String city, boolean race) {
        String time = advice != null && advice.time() != null && advice.time().turn() == 0 ? quote(advice.time()) : null;
        Timing now = ForecastRequest.parse(current, time);
        Timing old = continues() && questions.size() > 1 && trusted(questions.get(1))
                ? ForecastRequest.parse(questions.get(1)) : null;
        boolean unresolved = false;
        if (advice != null) {
            for (Field field : List.of(Field.DAY, Field.TIME)) {
                var ref = field == Field.DAY ? advice.day() : advice.time();
                if (ref == null || (field == Field.DAY ? now.hasDate() : now.hasTime())) continue;
                String text = quote(ref);
                if (text == null) {
                    unresolved = true;
                    continue;
                }
                Timing part = ForecastRequest.parse(text);
                if (field == Field.DAY ? !part.hasDate() : !part.hasTime()) unresolved = true;
                else if (ref.turn() == 2 && old != null) {
                    // A second older turn can fill a gap, but cannot undo the nearer turn's correction.
                    var older = ForecastRequest.parse(questions.get(2));
                    if (field == Field.DAY && !old.hasDate()) {
                        old = new Timing(older.day(), older.date(), old.time(), old.window(), older.period(), false,
                                old.invalid() || older.invalid(), old.scope());
                    } else if (field == Field.TIME && !old.hasTime() && (!old.hasDate() || !older.hasDate()
                            || old.day() == older.day() && java.util.Objects.equals(old.date(), older.date()))) {
                        old = new Timing(old.day(), old.date(), older.time(), older.window(), old.period(), false,
                                old.invalid() || older.invalid(), older.scope());
                    }
                }
            }
        }
        var manual = sources.get(Field.CITY) == Source.UI && !race && !continues() ? ui.runningAt() : null;
        var request = ForecastRequest.forTurn(city, now, old, race, manual, unresolved);
        if (now.hasDate() || now.now()) sources.put(Field.DAY, Source.CURRENT);
        else if (request.day() == Day.ABSOLUTE) sources.put(Field.DAY, manual != null ? Source.UI : Source.HISTORY);
        if (request.time() != null || request.window() != null) {
            sources.put(Field.TIME, now.hasTime() ? Source.CURRENT : manual != null ? Source.UI : Source.HISTORY);
        }
        return request;
    }

    private Supplement supplement() {
        var ref = advice == null ? null : advice.nutritionRef();
        var text = quote(ref);
        // An explicit correction outranks a valid quote from the prior turn.
        if (text != null && (ref.turn() == 0 || sources.get(Field.NUTRITION) == Source.HISTORY)) {
            var product = Supplement.identify(text);
            if (product != null) return product;
        }
        return Supplement.identify(current);
    }

    private static boolean mentionsSupplement(String text) {
        return Arrays.stream(Supplement.values()).anyMatch(item -> item.mentions().matcher(text).find());
    }

    private static String uniqueClause(String question, String text) {
        var clauses = Arrays.stream(question.split("[，,。；;！？?!\\n]"))
                .filter(part -> part.contains(text)).toList();
        return clauses.size() == 1 ? clauses.getFirst() : null;
    }

    private boolean affirmedFueling(String text) {
        var clause = uniqueClause(current, text);
        return clause != null && !clause.matches(".*(?:不|没|并非|无关|别|(?i:\\bnot\\b)).*")
                && !mentionsSupplement(text) && TopicEvidence.mentionsFueling(text);
    }

    private Nutrition nutrition() {
        var ref = advice == null ? null : advice.nutritionRef();
        var text = quote(ref);
        if (mentionsSupplement(current)) {
            sources.put(Field.NUTRITION, Source.CURRENT);
            // Only a conflict with an explicit supplement needs independent corroboration of the corrected topic.
            boolean corrected = text != null && ref.turn() == 0 && relation == Relation.CORRECT
                    && advice.nutrition() == Nutrition.FUELING && advice.topics().contains(Topic.FUELING)
                    && affirmedFueling(text);
            return corrected ? Nutrition.FUELING : Nutrition.SUPPLEMENT;
        }
        if (text == null) return Nutrition.NONE;
        mark(Field.NUTRITION, ref);
        return mentionsSupplement(text) ? Nutrition.SUPPLEMENT : advice.nutrition();
    }

    private Quantities quantities(Nutrition nutrition) {
        // A mixed correction can change the advice topic, never authorize a serving calculation.
        if (advice == null || nutrition == Nutrition.SUPPLEMENT || mentionsSupplement(current)
                || !advice.topics().contains(Topic.FUELING)) return Quantities.EMPTY;
        var duration = amount(Field.DURATION, advice.duration());
        var serving = amount(Field.CARB_PER_SERVING, advice.carbPerServing());
        return new Quantities(duration.value(), serving.value(), amount(Field.TRAINED_CARB_RATE, advice.trainedCarbRate()).value(),
                amount(Field.DRINK_CARBS, advice.drinkCarbs()).value(), duration.unit().matches("分钟|min"), serving.unit());
    }

    private record Amount(BigDecimal value, String unit) {
        static final Amount UNKNOWN = new Amount(null, "");
    }

    private Amount amount(Field field, TextRef ref) {
        String text = quote(ref);
        if (text == null) return Amount.UNKNOWN;
        if (field == Field.DRINK_CARBS) {
            if (questions.subList(0, ref.turn()).stream().anyMatch(q -> DRINK.matcher(q).find())) return Amount.UNKNOWN;
            long mentions = Arrays.stream(questions.get(ref.turn()).split("[，,。；;！？?!\\n]"))
                    .filter(part -> DRINK.matcher(part).find()).count();
            if (mentions > 1) return Amount.UNKNOWN;
        }
        var clause = uniqueClause(questions.get(ref.turn()), text);
        if (clause == null || mentionsSupplement(clause)) return Amount.UNKNOWN;
        if (clause.matches(".*(?:净重|配速|发枪|没练|不确定|没有练|不是|不喝水|不只喝|没试过|没有试过).*")) return Amount.UNKNOWN;
        if (field == Field.DRINK_CARBS && text.matches(".*只喝(?:白开|纯净|白)?水.*")) {
            mark(field, ref);
            return new Amount(BigDecimal.ZERO, "g");
        }
        // Match against the whole clause before checking the quote. “2小时” is also a substring of “12小时”.
        var match = (field == Field.DURATION ? DURATION : GRAMS).matcher(clause);
        if (!match.find() || !text.contains(match.group())) return Amount.UNKNOWN;
        String value = match.group(1);
        BigDecimal number = Character.isDigit(value.charAt(0)) ? new BigDecimal(value)
                : BigDecimal.valueOf("一二三四五六七八九十".indexOf(value.replace("两", "二")) + 1);
        if (number.signum() <= 0) return Amount.UNKNOWN;
        String unit = "g";
        if (field == Field.DURATION) {
            unit = match.group(2);
            if (!clause.substring(match.end()).strip().matches("(?:左右|以内|之内|完赛|跑完)?")) return Amount.UNKNOWN;
            if (!clause.matches(".*(?:预计|大概|完赛|用时|要跑|跑完).*")) return Amount.UNKNOWN;
        } else {
            if (!clause.contains("碳水")) return Amount.UNKNOWN;
            var serving = SERVING.matcher(clause);
            boolean units = switch (field) {
                case CARB_PER_SERVING -> serving.find();
                case TRAINED_CARB_RATE -> clause.matches(".*(?:练过|试过|习惯|平时(?:吃|喝|摄入|补充)).*")
                        && !clause.matches(".*(?:目标|没(?!有?问题)|未|不|并非|耐受差|失败).*")
                        && clause.matches(".*(?:每小时|每时|/h|/小时).*");
                case DRINK_CARBS -> clause.matches(".*(?:饮料|运动饮|饮品).*") && clause.matches(".*(?:共|合计|总).*")
                        && !clause.matches(".*(?:每|[/／]|一瓶|单瓶|1瓶).*");
                default -> false;
            };
            if (!units) return Amount.UNKNOWN;
            if (field == Field.CARB_PER_SERVING) {
                unit = serving.group(1);
                if (serving.find()) return Amount.UNKNOWN;
            }
        }
        if (match.find()) return Amount.UNKNOWN;
        mark(field, ref);
        return new Amount(number, unit);
    }
}
