package cn.watsonzhu.runagent.marathon;

import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import cn.watsonzhu.runagent.conversation.ChatHistory;
import cn.watsonzhu.runagent.observability.SiteChatMetrics;
import cn.watsonzhu.runagent.observability.SiteChatMetrics.Stage;
import cn.watsonzhu.runagent.prompt.PromptCatalog;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientAttributes;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Resolves a public race query when the deterministic rules have not answered it. */
final class AthleteResultRouter {
    private static final Logger LOG = LoggerFactory.getLogger(AthleteResultRouter.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private static final Pattern ATHLETE_NAME = Pattern.compile("\\p{L}[\\p{L}.'’· -]{1,59}");
    private static final Pattern RACE_NAME = Pattern.compile("\\p{L}[\\p{L}\\p{N} .·'’()（）-]{1,79}");
    private static final Pattern PRIVATE_SUBJECT = Pattern.compile("我(?:的)?(?:同事|同学|朋友|家人|孩子|队友|跑友)|我自己|本人");
    private static final Pattern DATE_PHRASE = Pattern.compile(
            "[日天昨前今周星期月年]|礼拜|[0-9]{1,4}[-/][0-9]{1,2}");
    private static final Pattern ABSOLUTE_DATE = Pattern.compile(
            "([0-9]{4})(?:年|[-/])([0-9]{1,2})(?:月|[-/])([0-9]{1,2})[日号]?");
    private static final Pattern MONTH_DAY = Pattern.compile("([0-9]{1,2})月([0-9]{1,2})[日号]");
    private static final Pattern WEEK_DAY = Pattern.compile("([上本这]?)(?:周|星期|礼拜)([一二三四五六日天])");
    private static final Pattern FOLLOW_UP = Pattern.compile("她|他|这位|那位|这场|那场|这次|那次|刚才|上面|前面|还是|同一场|^那");
    private static final Pattern STANDALONE_DATE = Pattern.compile(
            "今日|今天|今早|今晚|昨[天日儿晚早]|前[天日]|[本上这]周|[本上这]月|最近|[0-9]+月[0-9]+[日号]|[0-9]{4}[-/]");

    private final ChatClient client;
    private final PromptCatalog prompts;
    private final boolean disableThinking;
    private final SiteChatMetrics metrics;
    private final Semaphore permits = new Semaphore(2);

    AthleteResultRouter(ChatModel model, ObservationRegistry observations, PromptCatalog prompts, boolean disableThinking) {
        this(model, observations, prompts, disableThinking, SiteChatMetrics.defaultRegistry());
    }

    AthleteResultRouter(ChatModel model, ObservationRegistry observations, PromptCatalog prompts, boolean disableThinking,
                        SiteChatMetrics metrics) {
        this.client = ChatClient.builder(model, observations, null, null).build();
        this.prompts = prompts;
        this.disableThinking = disableThinking;
        this.metrics = metrics;
    }

    Optional<Resolution> resolve(String message, List<ChatHistory.Entry> history, LocalDate today, String requestId) {
        if (PRIVATE_SUBJECT.matcher(message).find()) return Optional.empty();
        var recent = recentDialogue(message, history);
        long started = System.nanoTime();
        try {
            var result = metrics.stage(Stage.INTENT_MODEL, () -> Mono.fromCallable(() -> classify(message, recent, today))
                    .subscribeOn(Schedulers.boundedElastic())
                    .block(TIMEOUT));
            if (result == null) {
                metrics.degraded(Stage.INTENT_MODEL);
                log(requestId, "UNAVAILABLE", started);
                return Optional.empty();
            }
            if (result.intent() != Intent.ATHLETE_RESULT) {
                log(requestId, "NO_MATCH", started);
                return Optional.empty();
            }
            var resolution = validate(result, message, recent, today);
            log(requestId, resolution.query() == null ? "NEEDS_DETAILS" : "MATCH", started);
            return Optional.of(resolution);
        } catch (RuntimeException failure) {
            metrics.degraded(Stage.INTENT_MODEL);
            log(requestId, "UNAVAILABLE", started);
            return Optional.empty();
        }
    }

    private Decision classify(String message, List<ChatHistory.Entry> history, LocalDate today) {
        if (!permits.tryAcquire()) return null;
        try {
            var options = OpenAiChatOptions.builder().maxTokens(480);
            if (disableThinking) options.extraBody(Map.of("thinking", Map.of("type", "disabled")));
            String dialogue = history.stream().map(entry -> entry.role() + ": " + entry.content())
                    .collect(Collectors.joining("\n"));
            var result = client.prompt().messages(new SystemMessage(prompts.athleteResultRoutingPrompt(today)),
                            new UserMessage("Recent dialogue:\n" + dialogue + "\n\nLatest question:\n" + message))
                    .advisors(advisor -> advisor.param(ChatClientAttributes.TOOL_CALLING_ADVISOR_AUTO_REGISTER.getKey(), false))
                    .options(options)
                    .call().responseEntity(Decision.class);
            if (result.response() == null || result.response().getResult() == null
                    || !result.response().getResult().getOutput().getToolCalls().isEmpty()) return null;
            return result.entity();
        } finally {
            permits.release();
        }
    }

    private static Resolution validate(Decision parsed, String message, List<ChatHistory.Entry> history, LocalDate today) {
        String athlete = MarathonUpdates.normalize(parsed.athlete());
        if (!ATHLETE_NAME.matcher(athlete).matches() || !mentioned(athlete, message, history)) {
            return Resolution.ask("你想查哪位跑者的公开赛果？请补充姓名。");
        }
        var dates = dates(parsed, message, history, today);
        if (dates == null) return Resolution.ask("你想查哪天的比赛？请补充比赛日期或一个月内的日期范围。");
        String race = MarathonUpdates.normalize(parsed.race());
        if (!race.isEmpty() && (!RACE_NAME.matcher(race).matches() || !mentioned(race, message, history))) {
            return Resolution.ask("你想查的是哪场赛事？请核对赛事名称。");
        }
        String projectText = MarathonUpdates.normalize(parsed.projectText());
        String project = MarathonChat.project(message);
        if (project == null && !projectText.isEmpty() && mentioned(projectText, message, history)) {
            project = MarathonChat.project(projectText);
        }
        if (parsed.field() == null) return Resolution.ask("你想查名次还是完赛时间？");
        return new Resolution(new Request(athlete, dates.from(), dates.to(), race.isEmpty() ? null : race,
                project, parsed.field()), null);
    }

    private static Dates dates(Decision parsed, String message, List<ChatHistory.Entry> history, LocalDate today) {
        String phrase = MarathonUpdates.normalize(parsed.dateText());
        if (phrase.isEmpty() || phrase.length() > 48 || !DATE_PHRASE.matcher(phrase).find()) return null;
        var absolute = ABSOLUTE_DATE.matcher(phrase);
        if (absolute.matches() && mentioned(phrase, message, history)) {
            try {
                LocalDate day = LocalDate.of(Integer.parseInt(absolute.group(1)), Integer.parseInt(absolute.group(2)),
                        Integer.parseInt(absolute.group(3)));
                return day.getYear() >= 1900 && !day.isAfter(today) ? new Dates(day, day) : null;
            } catch (DateTimeException invalidDate) {
                return null;
            }
        }
        if (!contains(message, phrase)) return null;
        Dates period;
        try {
            period = currentDates(phrase.replace(" ", ""), today);
        } catch (DateTimeException invalidDate) {
            return null;
        }
        if (period != null) return period.to().isAfter(today) ? null : period;
        LocalDate from = parsed.from();
        LocalDate to = parsed.to();
        if (from == null || to == null || from.getYear() < 1900 || from.isAfter(to) || to.isAfter(today)
                || ChronoUnit.DAYS.between(from, to) >= 31) return null;
        return new Dates(from, to);
    }

    static Optional<LocalDate> raceDay(String phrase, LocalDate today) {
        try {
            if ("明天".equals(phrase)) return Optional.of(today.plusDays(1));
            if ("后天".equals(phrase)) return Optional.of(today.plusDays(2));
            var absolute = ABSOLUTE_DATE.matcher(phrase);
            if (absolute.matches()) return Optional.of(LocalDate.of(Integer.parseInt(absolute.group(1)),
                    Integer.parseInt(absolute.group(2)), Integer.parseInt(absolute.group(3))));
            var dates = currentDates(phrase, today);
            return dates != null && dates.from().equals(dates.to()) ? Optional.of(dates.from()) : Optional.empty();
        } catch (DateTimeException invalid) {
            return Optional.empty();
        }
    }

    private static Dates currentDates(String phrase, LocalDate today) {
        var monthDay = MONTH_DAY.matcher(phrase);
        if (monthDay.matches()) {
            return Dates.day(LocalDate.of(today.getYear(), Integer.parseInt(monthDay.group(1)),
                    Integer.parseInt(monthDay.group(2))));
        }
        LocalDate weekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        var weekday = WEEK_DAY.matcher(phrase);
        if (weekday.matches()) {
            LocalDate week = weekday.group(1).equals("上") ? weekStart.minusWeeks(1) : weekStart;
            return Dates.day(week.plusDays("一二三四五六日天".indexOf(weekday.group(2).replace('天', '日'))));
        }
        LocalDate monthStart = today.withDayOfMonth(1);
        return switch (phrase) {
            case "今天", "今日", "今早", "今晚", "今天早上", "今天上午", "今天下午", "今天晚上" -> Dates.day(today);
            case "昨天", "昨日", "昨儿", "昨早", "昨晚", "昨儿个", "昨天早上", "昨天上午", "昨天晚上" -> Dates.day(today.minusDays(1));
            case "前天", "前日" -> Dates.day(today.minusDays(2));
            case "上周", "上星期", "上礼拜" -> new Dates(weekStart.minusWeeks(1), weekStart.minusDays(1));
            case "上周末", "上星期末" -> new Dates(weekStart.minusDays(2), weekStart.minusDays(1));
            case "本周", "这周", "本星期", "这个星期", "这礼拜" -> new Dates(weekStart, today);
            case "本月", "这个月", "这月" -> new Dates(monthStart, today);
            case "上月", "上个月" -> new Dates(monthStart.minusMonths(1), monthStart.minusDays(1));
            case "最近", "近期", "近一个月", "最近一个月", "过去30天", "最近30天", "近30天" ->
                    new Dates(today.minusDays(29), today);
            default -> null;
        };
    }

    private static boolean mentioned(String field, String message, List<ChatHistory.Entry> history) {
        return contains(message, field) || history.stream().anyMatch(entry -> contains(entry.content(), field));
    }

    private static boolean contains(String text, String value) {
        return MarathonUpdates.normalize(text).toLowerCase(Locale.ROOT).contains(value.toLowerCase(Locale.ROOT));
    }

    private static List<ChatHistory.Entry> recentDialogue(String message, List<ChatHistory.Entry> history) {
        return STANDALONE_DATE.matcher(message).find() && !FOLLOW_UP.matcher(message).find()
                ? List.<ChatHistory.Entry>of() : history.subList(Math.max(0, history.size() - 4), history.size());
    }

    /**
     * Validates a candidate the site intent classifier produced in the same call as the site intent. The classifier
     * may fill the object on any kind of question, so anything here that the question itself does not support is
     * dropped silently and the question takes its normal route: a runner, race or date the classifier read out of
     * an earlier turn must not turn a fresh question into a lookup. Only a runner the question names, whose date or
     * result field is genuinely missing, is asked about. A follow-up may take those details from the dialogue.
     */
    static Optional<Resolution> resolveCandidate(SiteChatIntentRouter.AthleteResultCandidate candidate, String message,
                                                 List<ChatHistory.Entry> history, LocalDate today) {
        if (candidate == null || PRIVATE_SUBJECT.matcher(message).find()) return Optional.empty();
        try {
            boolean followUp = FOLLOW_UP.matcher(message).find();
            String athlete = MarathonUpdates.normalize(candidate.athlete());
            if (!ATHLETE_NAME.matcher(athlete).matches() || !grounded(athlete, message, history, followUp)) {
                return Optional.empty();
            }
            String race = MarathonUpdates.normalize(candidate.race());
            if (!race.isEmpty() && (!RACE_NAME.matcher(race).matches() || !grounded(race, message, history, followUp))) {
                return Optional.empty();
            }
            Dates dates = candidateDates(candidate, message, history, today, followUp);
            if (dates == MISSING) return Optional.empty();
            if (dates == null) return Optional.of(Resolution.ask("你想查哪天的比赛？请补充比赛日期或一个月内的日期范围。"));
            if (candidate.field() == null) return Optional.of(Resolution.ask("你想查名次还是完赛时间？"));
            String projectText = MarathonUpdates.normalize(candidate.projectText());
            // A project narrows a result, so it is honoured only when the question states it.
            String project = projectText.isEmpty() || !grounded(projectText, message, List.of(), false)
                    ? null : MarathonChat.project(projectText);
            return Optional.of(new Resolution(new Request(athlete, dates.from(), dates.to(),
                    race.isEmpty() ? null : race, project, Field.valueOf(candidate.field().name())), null));
        } catch (RuntimeException failure) {
            // A malformed candidate must never break the chat; the question falls through to the normal route.
            return Optional.empty();
        }
    }

    /** Whether the value is written in the latest question, or in the dialogue a follow-up continues. */
    private static boolean grounded(String value, String message, List<ChatHistory.Entry> history, boolean followUp) {
        return contains(message, value) || followUp && history.stream().anyMatch(entry -> contains(entry.content(), value));
    }

    /** Stands for a date the question does not support, as opposed to a date it still has to be asked for. */
    private static final Dates MISSING = new Dates(LocalDate.of(1900, 1, 1), LocalDate.of(1900, 1, 1));

    private static Dates candidateDates(SiteChatIntentRouter.AthleteResultCandidate candidate, String message,
                                        List<ChatHistory.Entry> history, LocalDate today, boolean followUp) {
        var from = parseDate(candidate.from());
        var to = parseDate(candidate.to());
        String phrase = MarathonUpdates.normalize(candidate.dateText());
        if (from != null && to != null) {
            if (phrase.isEmpty() || !grounded(phrase, message, history, followUp)) return MISSING;
            return from.isAfter(to) || to.isAfter(today) || ChronoUnit.DAYS.between(from, to) >= 31
                    ? MISSING : new Dates(from, to);
        }
        if (phrase.isEmpty()) return null;
        if (phrase.length() > 48 || !DATE_PHRASE.matcher(phrase).find() || !grounded(phrase, message, history, followUp)) {
            return MISSING;
        }
        Dates period;
        try {
            period = currentDates(phrase.replace(" ", ""), today);
        } catch (DateTimeException invalidDate) {
            return MISSING;
        }
        // The phrase is written in the question but resolves to no day this host understands, or to a day still
        // ahead such as 明天 or 下周: a race that has not been run is not a reason to ask which day was meant.
        return period == null || period.to().isAfter(today) ? MISSING : period;
    }

    private static LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return LocalDate.parse(value.strip());
        } catch (DateTimeException invalidDate) {
            return null;
        }
    }

    private static void log(String requestId, String status, long started) {
        LOG.info("athlete_result_route requestId={} status={} elapsedMs={}", requestId, status,
                Duration.ofNanos(System.nanoTime() - started).toMillis());
    }

    enum Intent { ATHLETE_RESULT, OTHER }
    enum Field { RANK, FINISH_TIME, GUN_TIME, NET_TIME, SUMMARY }
    record Decision(Intent intent, String athlete, String race, String dateText, LocalDate from, LocalDate to,
                    String projectText, Field field) {}
    record Request(String athlete, LocalDate from, LocalDate to, String race, String project, Field field) {}
    record Resolution(Request query, String clarification) {
        static Resolution ask(String question) {
            return new Resolution(null, question);
        }
    }
    private record Dates(LocalDate from, LocalDate to) {
        static Dates day(LocalDate date) {
            return new Dates(date, date);
        }
    }
}
