package cn.watsonzhu.runagent.service;

import java.text.Normalizer;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import cn.watsonzhu.runagent.conversation.ChatHistory;
import cn.watsonzhu.runagent.model.running.DistanceType;
import cn.watsonzhu.runagent.observability.SiteChatMetrics;
import cn.watsonzhu.runagent.observability.SiteChatMetrics.Stage;
import cn.watsonzhu.runagent.observability.SiteChatMetrics.UnderstandingOutcome;
import cn.watsonzhu.runagent.prompt.PromptCatalog;
import cn.watsonzhu.runagent.service.SiteChatRoute.Intent;
import cn.watsonzhu.runagent.service.SiteChatRoute.Mode;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientAttributes;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnProperty(name = "run-agent.private-chat.enabled", havingValue = "true")
public class SiteChatIntentRouter {
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private static final String YEAR_NUMBER = "(?<![0-9])(?:[1-9][0-9]{3}|[0-9]{2})\\s*年";
    static final String ANNUAL_PERIOD = "(?:(?<!大)前年|(?<!(?:最近|过去|连续|长达|近|这)\\s{0,3})" + YEAR_NUMBER + ")"
            + "(?!\\s*(?:[0-9一二三四五六七八九十]+\\s*月|初|底|末|中|前|后|内|以来))度?";
    private static final Pattern ANNUAL = Pattern.compile(ANNUAL_PERIOD);
    private static final Pattern FOLLOW_UP = Pattern.compile(
            "^(?:那|刚才|上次|之前|同样|还有|再查|接着|换成|他|她|为什么)"
                    + "|^(?:今年|去年|本月|上月|这周|上周|跑量|次数|里程|配速|全马|半马|"
                    + ANNUAL_PERIOD + ")(?:的)?呢[？?。]?$");
    private static final Pattern SCOPE_REFERENCE = Pattern.compile(
            "^(?:(?:那么?|还有|同样|再查|接着查|换成|他|她)\\s*)?"
                    + "(?:(?:今年|本年|去年|上年|本月|上(?:一?个)?月|这周|本周|上周|最近|近期|"
                    + ANNUAL_PERIOD + ")(?:的)?"
                    + "(?:跑量|跑步次数|次数|里程|配速|全马|半马|跑了几次)?|跑量|跑步次数|次数|里程|配速|全马|半马|跑了几次)"
                    + "(?:呢|吗|怎么样|如何)?[？?。]?$");
    private static final Pattern SELF = Pattern.compile(
            "(?:^|[，,。？?])\\s*(?:(?:那么?|请问|帮我查(?:一下)?)\\s*)?(?:我(?:的|自己)?|本人)"
                    + "(?:今年|本年|去年|最近|近[一二三四五六七八九十0-9]|过去|本月|上月|上个月|这周|上周|跑|训练|配速|全马|半马|(?i:PB)|"
                    + ANNUAL_PERIOD + ")");
    private static final Pattern EXPLICIT_PERIOD = Pattern.compile(
            "今年|本年|年初|去年|上年|上(?:一?个)?月|本月|这个月|这周|本周|上周|今天|昨天|\\d+月|\\d{4}-"
                    + "|前年|" + YEAR_NUMBER
                    + "|(?:最近|过去|近|这)\\s*的?\\s*(?:[0-9一二两三四五六七八九十百零]+\\s*天|(?:一|1)?个?(?:月|周|星期))");
    private static final Pattern VAGUE_PERIOD = Pattern.compile("最近|过去|近期");
    private static final Pattern DAYS = Pattern.compile("([0-9]+|[零一二两三四五六七八九十百]+)\\s*天");
    private static final Pattern BARE_YEAR = Pattern.compile("(?<![0-9])[0-9]{4}(?![0-9])");
    private static final Pattern CALENDAR = Pattern.compile(
            "今年|本年|年头|年初|开年|去年|上年|上一年|上(?:一?个)?月|本月|这个月|本周|这周|上周");
    private static final Pattern TEMPORAL_TEXT = Pattern.compile("年|月|周|星期|天|日|近期|最近|过去|这段时间|这阵子|[0-9]{4}-");
    private static final Pattern DATE = Pattern.compile(
            "(?<![0-9])([0-9]{4})(?:-([0-9]{1,2})-([0-9]{1,2})|\\s*年\\s*([0-9]{1,2})\\s*月\\s*([0-9]{1,2})\\s*日)(?![0-9])");
    // 拒绝重复键、尾随内容和未知字段，避免同一份模型响应在不同解析阶段产生两种含义。
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();
    private static final BeanOutputConverter<LegacyDecision> LEGACY = new BeanOutputConverter<>(LegacyDecision.class, JSON);
    private static final BeanOutputConverter<Decision> FORMAT = new BeanOutputConverter<>(Decision.class, JSON.rebuild()
            .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).build());

    private final Mode mode;
    private final ChatClient client;
    private final String systemPrompt;
    private final SiteChatMetrics metrics;
    private final boolean enabled;
    private final boolean disableThinking;
    private final Semaphore permits = new Semaphore(2);

    public SiteChatIntentRouter(ChatModel model, ObservationRegistry observations, PromptCatalog prompts,
                                SiteChatMetrics metrics, boolean enabled, boolean disableThinking) {
        this(model, observations, prompts, metrics, enabled, disableThinking, Mode.OFF);
    }

    @Autowired
    public SiteChatIntentRouter(ChatModel model, ObservationRegistry observations, PromptCatalog prompts,
                                SiteChatMetrics metrics,
                                @Value("${run-agent.private-chat.intent-model-enabled:true}") boolean enabled,
                                @Value("${run-agent.private-chat.intent-model-disable-thinking:false}") boolean disableThinking,
                                @Value("${run-agent.private-chat.understanding-mode:OFF}") Mode mode) {
        this.mode = mode;
        this.client = ChatClient.builder(model, observations, null, null).build();
        String prompt = prompts.siteChatRoutingPrompt();
        int extension = prompt.indexOf("\n[Advice V2]");
        if (mode == Mode.OFF && extension >= 0) prompt = prompt.substring(0, extension);
        this.systemPrompt = prompt + "\n" + (mode == Mode.OFF ? LEGACY.getFormat() : FORMAT.getFormat());
        this.metrics = metrics;
        this.enabled = enabled;
        this.disableThinking = disableThinking;
    }

    public boolean enabled() { return enabled; }

    public Mode mode() { return mode; }

    public Optional<Decision> resolve(String message, List<ChatHistory.Entry> history) {
        if (!enabled) return Optional.empty();
        List<String> previous;
        var questions = AdviceCandidate.safeQuestions(message, history);
        String input;
        if (mode == Mode.OFF) {
            boolean raceContext = questions.size() > 1 && questions.get(1).matches("(?s).*(?:马拉松|半马|全马).*");
            boolean resultContext = questions.stream().skip(1).anyMatch(PerformanceAssessment::hasResult);
            int count = isFollowUp(message) || resultContext ? 2 : raceContext ? 1 : 0;
            previous = questions.stream().skip(1).limit(count).filter(q -> !q.isBlank()).toList().reversed();
            String historyText = String.join("\n", previous);
            if (resultContext) {
                var indexed = new ArrayList<String>();
                for (int i = questions.size() - 1; i >= 1; i--) {
                    if (!questions.get(i).isBlank()) indexed.add("Turn " + i + ": " + questions.get(i));
                }
                historyText = String.join("\n", indexed);
            }
            input = "Previous user questions:\n" + historyText + "\n\nCurrent question:\n" + message;
        } else {
            if (questions.getFirst().isBlank()) return failed(UnderstandingOutcome.REDACTED);
            previous = questions.subList(1, questions.size()).reversed();
            var turns = new ArrayList<Question>();
            for (int i = questions.size() - 1; i >= 0; i--) {
                if (!questions.get(i).isBlank()) turns.add(new Question(i, questions.get(i)));
            }
            input = JSON.writeValueAsString(turns);
        }
        Attempt attempt;
        try {
            attempt = metrics.stage(Stage.SITE_INTENT_MODEL,
                    () -> Mono.fromCallable(() -> classify(input)).subscribeOn(Schedulers.boundedElastic()).block(TIMEOUT));
        } catch (RuntimeException failure) {
            return failed(failure.getCause() instanceof TimeoutException
                    ? UnderstandingOutcome.TIMEOUT : UnderstandingOutcome.PROVIDER_ERROR);
        }
        if (attempt.failure() != null) return failed(attempt.failure());
        Decision decision = aligned(normalized(attempt.decision()));
        try {
            if (decision != null && valid(decision, message, previous)
                    && (decision.performance() == null || decision.performance().grounded(questions))) {
                Decision accepted = keepLocationPublic(decision, message, previous);
                metrics.understanding(UnderstandingOutcome.ACCEPTED);
                return Optional.of(accepted);
            }
        } catch (java.time.DateTimeException | IllegalArgumentException invalidPeriod) {
            // A well-formed string may still be an impossible date or a number outside the supported range.
        }
        return failed(UnderstandingOutcome.SEMANTIC_REJECTED);
    }

    private Optional<Decision> failed(UnderstandingOutcome outcome) {
        metrics.understanding(outcome);
        return Optional.empty();
    }

    private record Attempt(Decision decision, UnderstandingOutcome failure) {}

    private Attempt classify(String input) {
        if (!permits.tryAcquire()) return new Attempt(null, UnderstandingOutcome.PERMIT_REJECTED);
        try {
            var options = OpenAiChatOptions.builder().maxTokens(640);
            if (disableThinking) options.extraBody(Map.of("thinking", Map.of("type", "disabled")));
            var response = client.prompt().system(systemPrompt).user(input)
                    .advisors(advisor -> advisor.param(ChatClientAttributes.TOOL_CALLING_ADVISOR_AUTO_REGISTER.getKey(), false))
                    .options(options).call().chatResponse();
            if (response == null || response.getResult() == null) return new Attempt(null, UnderstandingOutcome.PROVIDER_ERROR);
            var output = response.getResult().getOutput();
            String text = output.getText();
            if (output.hasToolCalls() || text == null || text.isBlank() || text.length() > 4000) {
                return new Attempt(null, UnderstandingOutcome.INVALID_SCHEMA);
            }
            try {
                Decision decision = mode == Mode.OFF ? LEGACY.convert(text).decision() : FORMAT.convert(text);
                return new Attempt(decision, decision == null ? UnderstandingOutcome.INVALID_SCHEMA : null);
            } catch (RuntimeException invalidOutput) {
                return new Attempt(null, UnderstandingOutcome.INVALID_SCHEMA);
            }
        } finally {
            permits.release();
        }
    }

    /**
     * Only the owner's statistics route reads the activity and the advice flag. For any other intent the model is told
     * to leave both out, but it sometimes fills them, which must not cost it a correct intent.
     */
    private static Decision normalized(Decision decision) {
        if (decision == null) return null;
        Activity activity = decision.activity();
        boolean empty = activity != null && activity.subject() == null && activity.metric() == null && activity.period() == null
                && activity.periodText() == null && activity.days() == null && activity.startDate() == null
                && activity.endDate() == null && activity.distanceType() == null;
        boolean otherIntent = decision.intent() != Intent.OWNER_ACTIVITY;
        if (!(otherIntent ? activity != null || decision.trainingAdvice() : empty)) return decision;
        return new Decision(decision.intent(), null, false, decision.forecast(), decision.publicRaceNeed(),
                decision.athleteResult(), decision.advice(), decision.raceResult(), decision.performance());
    }

    /**
     * A public race need already says which of the two race-related intents it serves. A question about a named race
     * that also asks about preparation may get the other one, and the need is the more specific reading.
     */
    private static Decision aligned(Decision decision) {
        // No permit or no usable output leaves nothing to align, and the rules keep the route.
        if (decision == null) return null;
        var need = decision.publicRaceNeed();
        Intent intent = decision.intent();
        if (need == null || intent != Intent.RACE_AND_ATHLETE_INFO && intent != Intent.PERSONAL_TRAINING_DECISION
                || intent == need.intent()) return decision;
        return new Decision(need.intent(), decision.activity(), decision.trainingAdvice(), decision.forecast(), need,
                decision.athleteResult(), decision.advice(), decision.raceResult(), decision.performance());
    }

    private static boolean valid(Decision decision, String message, List<String> previous) {
        if (decision.intent() == null) return false;
        if (decision.publicRaceNeed() != null && decision.intent() != decision.publicRaceNeed().intent) return false;
        Activity activity = decision.activity();
        if (decision.intent() != Intent.OWNER_ACTIVITY) return activity == null && !decision.trainingAdvice();
        String latest = normalize(message);
        String lastSubject = refersToPrevious(latest) ? previousSubject(previous) : "";
        boolean explicitOwner = SiteChatRoute.mentionsOwner(latest);
        boolean self = SELF.matcher(latest).find() || !explicitOwner && SELF.matcher(lastSubject).find();
        boolean owner = !self && (explicitOwner || SiteChatRoute.mentionsOwner(lastSubject));
        if (activity == null) return owner && !decision.trainingAdvice();
        // The host answers a visitor's own records before any advice, so advice does not make the subject invalid.
        if (activity.subject() == Subject.SELF) return self;
        if (activity.subject() != Subject.SITE_OWNER || !owner || activity.metric() == null) return false;
        if (activity.metric() == Metric.PERSONAL_BEST) {
            return activity.distanceType() != null && activity.period() == null && !SiteTrainingChat.bestClauseHasPeriod(latest)
                    && mentionsDistance(activity.distanceType(), latest + "\n" + lastSubject);
        }
        if (activity.distanceType() != null) return false;
        if (activity.period() == null) return activity.periodText() == null && activity.days() == null
                && activity.startDate() == null && activity.endDate() == null;
        return validPeriod(activity, latest, previous);
    }

    private static Decision keepLocationPublic(Decision decision, String message, List<String> previous) {
        Activity activity = decision.activity();
        if (activity == null || activity.subject() != Subject.SITE_OWNER || activity.period() == null) return decision;
        String latest = normalize(message);
        boolean location = SiteTrainingChat.mentionsPlace(latest) || refersToPrevious(latest) && mentionsPeriod(latest)
                && SiteTrainingChat.mentionsPlace(previousSubject(previous));
        if (!location) return decision;
        var locationQuery = new Activity(activity.subject(), Metric.LOCATION, activity.period(), activity.periodText(),
                activity.days(), activity.startDate(), activity.endDate(), null);
        return new Decision(decision.intent(), locationQuery, decision.trainingAdvice(), decision.forecast(), null,
                decision.athleteResult(), decision.advice(), decision.raceResult(), decision.performance());
    }

    private static String previousSubject(List<String> previous) {
        if (previous.isEmpty()) return "";
        String latest = normalize(previous.getLast());
        if (previous.size() == 2 && refersToPrevious(latest)
                && !SiteChatRoute.mentionsOwner(latest) && !SELF.matcher(latest).find()) {
            return normalize(previous.getFirst());
        }
        return latest;
    }

    private static boolean validPeriod(Activity activity, String latest, List<String> previous) {
        String phrase = activity.periodText() == null ? "" : normalize(activity.periodText());
        // An English question names a bare year ("in 2025"), and the model copies it without 年.
        boolean bareYear = activity.period() == Period.CALENDAR_YEAR && phrase.matches("[0-9]{4}");
        if (phrase.length() > 100 || !bareYear && !TEMPORAL_TEXT.matcher(phrase).find()) return false;
        String source = mentionsPeriod(latest) || !refersToPrevious(latest) ? latest : previousPeriod(previous);
        if (!source.contains(phrase)) return false;
        Set<LocalDate> dates = absoluteDates(source);
        var annual = ANNUAL.matcher(source).results().map(match -> match.group()).distinct().toList();
        if (activity.period() == Period.CALENDAR_YEAR) {
            // An English question has no 年 to anchor on, so the year is looked for as a number of its own.
            boolean sameYear = bareYear ? BARE_YEAR.matcher(source).results().map(match -> match.group()).distinct().toList()
                    .equals(List.of(phrase)) : annual.equals(List.of(phrase));
            return dates.isEmpty() && sameYear && activity.days() == null
                    && activity.startDate() == null && activity.endDate() == null
                    && !hasExplicitPeriod(source.replace(phrase, ""));
        }
        if (!annual.isEmpty()) return false;
        if (activity.period() == Period.DATE_RANGE) {
            if (activity.days() != null || activity.startDate() == null || activity.endDate() == null) return false;
            LocalDate start = LocalDate.parse(activity.startDate());
            LocalDate end = LocalDate.parse(activity.endDate());
            return dates.size() == (start.equals(end) ? 1 : 2) && dates.contains(start) && dates.contains(end)
                    && absoluteDates(phrase).equals(dates);
        }
        if (!dates.isEmpty() || activity.startDate() != null || activity.endDate() != null
                || !compatibleCalendar(activity.period(), phrase) || !compatibleCalendar(activity.period(), source)) return false;
        var statedDays = DAYS.matcher(source).results().map(match -> parseDays(match.group(1))).distinct().toList();
        if (activity.period() != Period.LAST_N_DAYS) return activity.days() == null && statedDays.isEmpty();
        var daysInPhrase = DAYS.matcher(phrase);
        return activity.days() != null && activity.days() >= 1 && activity.days() <= 366
                && statedDays.equals(List.of(activity.days())) && daysInPhrase.find()
                && parseDays(daysInPhrase.group(1)) == activity.days();
    }

    private static String previousPeriod(List<String> previous) {
        if (previous.isEmpty()) return "";
        String latest = normalize(previous.getLast());
        return previous.size() == 2 && refersToPrevious(latest) && !mentionsPeriod(latest)
                ? normalize(previous.getFirst()) : latest;
    }

    private static boolean compatibleCalendar(Period period, String text) {
        var named = CALENDAR.matcher(text).results().map(match -> calendarPeriod(match.group())).distinct().toList();
        return named.isEmpty() || named.contains(period);
    }

    static Period calendarPeriod(String phrase) {
        return switch (phrase) {
            case "今年", "本年", "年头", "年初", "开年" -> Period.YEAR_TO_DATE;
            case "去年", "上年", "上一年" -> Period.PREVIOUS_YEAR;
            case "本月", "这个月" -> Period.THIS_MONTH;
            case "上月", "上个月", "上一个月" -> Period.PREVIOUS_MONTH;
            case "本周", "这周" -> Period.THIS_WEEK;
            case "上周" -> Period.PREVIOUS_WEEK;
            default -> throw new IllegalArgumentException("Unknown calendar period");
        };
    }

    private static Set<LocalDate> absoluteDates(String text) {
        return DATE.matcher(text).results().map(date -> LocalDate.of(Integer.parseInt(date.group(1)),
                Integer.parseInt(date.group(date.group(2) == null ? 4 : 2)),
                Integer.parseInt(date.group(date.group(3) == null ? 5 : 3)))).collect(Collectors.toSet());
    }

    private static int parseDays(String number) {
        if (number.charAt(0) >= '0' && number.charAt(0) <= '9') return Integer.parseInt(number);
        int total = 0;
        int digit = 0;
        for (char character : number.replace('两', '二').toCharArray()) {
            if (character == '十' || character == '百') {
                total += Math.max(1, digit) * (character == '十' ? 10 : 100);
                digit = 0;
            } else {
                digit = "零一二三四五六七八九".indexOf(character);
            }
        }
        return total + digit;
    }

    private static boolean mentionsDistance(DistanceType distance, String text) {
        return switch (distance) {
            case MARATHON -> text.contains("全马") || text.contains("全程马拉松");
            case HALF_MARATHON -> text.contains("半马") || text.contains("半程马拉松");
            case FIVE_K -> Pattern.compile("(?i)(?<![0-9])5\\s*(?:k|公里)").matcher(text).find();
            case TEN_K -> Pattern.compile("(?i)(?<![0-9])10\\s*(?:k|公里)").matcher(text).find();
        };
    }

    private static boolean isFollowUp(String message) { return FOLLOW_UP.matcher(normalize(message)).find(); }

    private static boolean refersToPrevious(String message) { return SCOPE_REFERENCE.matcher(message).matches(); }

    static boolean hasExplicitPeriod(String message) { return EXPLICIT_PERIOD.matcher(message).find(); }

    private static boolean mentionsPeriod(String message) { return hasExplicitPeriod(message) || VAGUE_PERIOD.matcher(message).find(); }

    private static String normalize(String text) { return Normalizer.normalize(text, Normalizer.Form.NFKC).strip(); }

    public enum Subject { SITE_OWNER, SELF }
    public enum Metric { RUN_COUNT, DISTANCE, SUMMARY, TREND, DETAILS, LOCATION, PERSONAL_BEST }
    public enum Period { YEAR_TO_DATE, PREVIOUS_YEAR, CALENDAR_YEAR, THIS_MONTH, PREVIOUS_MONTH, THIS_WEEK, PREVIOUS_WEEK, LAST_N_DAYS, DATE_RANGE, RECENT }
    public record Activity(Subject subject, Metric metric, Period period, String periodText, Integer days,
                           String startDate, String endDate, DistanceType distanceType) {}
    public enum PublicRaceNeed {
        LINEUP(Intent.RACE_AND_ATHLETE_INFO), RACE_WEEK_PREPARATION(Intent.PERSONAL_TRAINING_DECISION);
        private final Intent intent;
        PublicRaceNeed(Intent intent) { this.intent = intent; }
        Intent intent() { return intent; }
    }

    /** What a question about a public runner's past race asks for. */
    public enum ResultField { RANK, FINISH_TIME, GUN_TIME, NET_TIME, SUMMARY }

    /**
     * A public-athlete-result question the classifier spotted beside the site intent. The fields mirror the
     * athlete-result router's extraction, and the router validates them before anything is searched.
     */
    public record AthleteResultCandidate(String athlete, String race, String dateText, String from, String to,
                                         String projectText, ResultField field) {}

    public record RaceResultCandidate(String race, String dateText) {}

    private record Question(int turn, String text) {}

    private record LegacyDecision(Intent intent, Activity activity, boolean trainingAdvice, boolean forecast,
                                  PublicRaceNeed publicRaceNeed, AthleteResultCandidate athleteResult,
                                  RaceResultCandidate raceResult, PerformanceCandidate performance) {
        Decision decision() {
            return new Decision(intent, activity, trainingAdvice, forecast, publicRaceNeed, athleteResult, null, raceResult, performance);
        }
    }

    public record Decision(Intent intent, Activity activity, boolean trainingAdvice, boolean forecast,
                           PublicRaceNeed publicRaceNeed, AthleteResultCandidate athleteResult, AdviceCandidate advice,
                           RaceResultCandidate raceResult, PerformanceCandidate performance) {
        public Decision(Intent intent, Activity activity, boolean trainingAdvice, boolean forecast,
                        PublicRaceNeed publicRaceNeed, AthleteResultCandidate athleteResult, AdviceCandidate advice,
                        RaceResultCandidate raceResult) {
            this(intent, activity, trainingAdvice, forecast, publicRaceNeed, athleteResult, advice, raceResult, null);
        }

        public Decision(Intent intent, Activity activity, boolean trainingAdvice, boolean forecast,
                        PublicRaceNeed publicRaceNeed, AthleteResultCandidate athleteResult, AdviceCandidate advice) {
            this(intent, activity, trainingAdvice, forecast, publicRaceNeed, athleteResult, advice, null);
        }

        public Decision(Intent intent, Activity activity, boolean trainingAdvice, boolean forecast,
                        PublicRaceNeed publicRaceNeed, AthleteResultCandidate athleteResult) {
            this(intent, activity, trainingAdvice, forecast, publicRaceNeed, athleteResult, null);
        }

        public Decision {
            if (intent != Intent.PERFORMANCE_ASSESSMENT) performance = null;
            else {
                athleteResult = null;
                publicRaceNeed = null;
                advice = null;
                forecast = false;
            }
            if (intent != Intent.RACE_AND_ATHLETE_INFO || publicRaceNeed != null || athleteResult != null) raceResult = null;
            Intent target = publicRaceNeed == null ? intent : publicRaceNeed.intent();
            if (target == Intent.OUT_OF_SCOPE || target == Intent.RACE_AND_ATHLETE_INFO
                    || target == Intent.OWNER_ACTIVITY && !trainingAdvice) advice = null;
        }
    }
}
