package cn.watsonzhu.runagent.evidence;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;

public record AdviceContext(String city, LocalDateTime runningAt, String goal, RelativeTime relativeTime,
                            LocalDate raceDate, ForecastPeriod forecastPeriod) {
    public static final AdviceContext NONE = new AdviceContext(null, null);
    private static final Set<String> FIELDS = Set.of("city", "runningAt", "goal");
    private static final Pattern TWO_DAY_HINT = Pattern.compile("明后两?天|明天\\s*(?:和|与|、|及|到|至)?\\s*后天|未来[两2]天");
    private static final Pattern WEEKEND = Pattern.compile(
            "(?:下个?|本|这个?|这一个)?(?:周末|周六\\s*(?:和|、|及|到|至)?\\s*周[日天])");
    private static final String DAY = "今天|今晚|今早|明天|明晚|明早|后天|现在|当前";
    // The city name is matched as shortly as possible, so it must not have to grow over the words that can stand
    // between it and the weather or running words: "明天上海会下雨吗" was read as the city "上海会".
    private static final String BETWEEN = "(?:凌晨|早上|上午|中午|下午|傍晚|晚上|会不会|不会|是不是|有没有|这边|这里|那边"
            + "|附近|一带|市区|是否|将|要|会|有|的){0,8}+";
    private static final String CITY = "([\\p{IsHan}]{2,8}?|[A-Za-z][A-Za-z .'-]{1,40}?)";
    private static final String WEATHER = "(?:天气|气温|降温|降水|降雨|下雨|下雪|降雪|风速|风力|空气质量)";
    private static final String RUN_DECISION = "(?:适不适合|适合|能否|能不能|可以|能跑)";
    // What a visitor does where they are: "我在上海跑步" names Shanghai.
    private static final String ACTIVITY = "训练|跑步|热身|晨跑|夜跑|工作|比赛";
    private static final Pattern CHAT_CITY = Pattern.compile(
            "(?:我(?:现在)?在|我住在|地点[是为])" + CITY + BETWEEN + "\\s*(?=[，,。；;！？!?]|$|"
                    + DAY + "|" + WEATHER + "|" + RUN_DECISION + "|" + ACTIVITY + ")");
    private static final String INTRO = "(?:^|[，,。；;！？!?])\\s*";
    private static final Pattern REQUEST_PREFIX = Pattern.compile(
            "(^|[，,。；;！？!?])\\s*(?:请问|结合|看看|查一下|想知道|想问|帮我查(?:一下)?|根据|在)\\s*");
    private static final String FORECAST_CUE = "(?:" + WEATHER + "|" + RUN_DECISION + ")";
    private static final Pattern FORECAST_CITY = Pattern.compile(INTRO
            + "(?!(?:(?:" + DAY + ")\\s*)?" + BETWEEN + FORECAST_CUE + ")"
            + "(?:(?:" + DAY + ")\\s*" + CITY + BETWEEN + "\\s*(?=" + WEATHER + "|" + RUN_DECISION + ")"
            + "|" + CITY + BETWEEN + "\\s*(?=(?:" + DAY + ")\\s*" + BETWEEN + "\\s*(?:" + WEATHER + "|" + RUN_DECISION + ")"
            + "|(?:的)?" + WEATHER + "(?:怎么样|如何|预报|[？?，,。]|$)))");
    // After stripping a date range, a question can start directly with “会不会下雨” and contain no city.
    private static final Pattern RANGE_CITY = Pattern.compile(INTRO + "(?!" + BETWEEN + FORECAST_CUE + ")"
            + CITY + "\\s*" + BETWEEN + "\\s*(?=" + FORECAST_CUE + ")");
    private static final Pattern CURRENT_DAY = Pattern.compile("今天|现在|当前");
    private static final Pattern DAY_HINT = Pattern.compile("(?:" + DAY + ")");
    private static final String PERIOD = "(凌晨|早上|上午|中午|下午|傍晚|晚上)?\\s*";
    private static final String CLOCK = "(\\d{1,2}|[零一二两三四五六七八九十]{1,3})\\s*(?:[:：]([0-5]\\d)|点(半)?)";
    private static final Pattern CLOCK_HINT = Pattern.compile(PERIOD + CLOCK);
    private static final Pattern CHAT_TIME = Pattern.compile("(今天|今晚|今早|明天|明晚|明早|后天)\\s*" + PERIOD + CLOCK);

    public AdviceContext(String city, LocalDateTime runningAt) {
        this(city, runningAt, null);
    }

    public AdviceContext(String city, LocalDateTime runningAt, String goal) {
        this(city, runningAt, goal, null);
    }

    public AdviceContext(String city, LocalDateTime runningAt, String goal, RelativeTime relativeTime) {
        this(city, runningAt, goal, relativeTime, null, null);
    }

    public static AdviceContext forRacePreparation(String city, LocalDate raceDate) {
        return new AdviceContext(city, null, null, null, java.util.Objects.requireNonNull(raceDate), null);
    }

    public static AdviceContext parse(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return NONE;
        }
        if (!node.isObject() || node.properties().stream().anyMatch(field -> !FIELDS.contains(field.getKey()))) {
            throw new IllegalArgumentException("Invalid advice context");
        }
        String city = text(node, "city", 80);
        String time = text(node, "runningAt", 25);
        String goal = text(node, "goal", 300);
        try {
            return new AdviceContext(city, time == null ? null : LocalDateTime.parse(time), goal);
        } catch (DateTimeParseException exception) {
            throw new IllegalArgumentException("Enter a local date and time");
        }
    }

    public AdviceContext withChatHints(String message) {
        // Strip “查一下” before interpreting “下周末”, so “查一下周末” still refers to this week.
        String placeHint = REQUEST_PREFIX.matcher(message).replaceAll("$1");
        ForecastPeriod period = ForecastPeriod.detect(placeHint);
        String resolvedCity = resolveCity(placeHint, period);
        if (period != null) return new AdviceContext(resolvedCity, null, goal, null, null, period);
        RelativeTime explicit = relativeTime(resolvedCity == null ? message : message.replace(resolvedCity, ""));
        boolean requestsCurrentTime = CURRENT_DAY.matcher(message).find();
        return new AdviceContext(resolvedCity, explicit == null && !requestsCurrentTime ? runningAt : null, goal, explicit);
    }

    /** A place hint only. The planner validates it separately and never uses the legacy hour defaults. */
    public static String explicitCity(String message) {
        String hint = REQUEST_PREFIX.matcher(message).replaceAll("$1");
        return NONE.resolveCity(hint, ForecastPeriod.detect(hint));
    }

    private String resolveCity(String placeHint, ForecastPeriod period) {
        placeHint = CLOCK_HINT.matcher(placeHint).replaceAll("");
        if (period != null) {
            placeHint = WEEKEND.matcher(TWO_DAY_HINT.matcher(placeHint).replaceAll("")).replaceAll("");
        }
        var residence = CHAT_CITY.matcher(placeHint);
        if (residence.find()) return residence.group(1).strip();
        if (period != null) {
            var range = RANGE_CITY.matcher(placeHint);
            return range.find() ? range.group(1).strip() : city;
        }
        var forecast = FORECAST_CITY.matcher(placeHint);
        if (!forecast.find()) return city;
        return (forecast.group(1) == null ? forecast.group(2) : forecast.group(1)).strip();
    }

    LocalDateTime resolveTime(LocalDateTime now) {
        if (runningAt != null) return runningAt;
        if (relativeTime == null) return now;
        return now.toLocalDate().plusDays(relativeTime.days())
                .atTime(relativeTime.time() == null ? now.toLocalTime() : relativeTime.time());
    }

    private static RelativeTime relativeTime(String message) {
        var match = CHAT_TIME.matcher(message);
        if (!match.find()) {
            var hint = DAY_HINT.matcher(message);
            if (!hint.find()) return null;
            String day = hint.group();
            if ("今天".equals(day) || "现在".equals(day) || "当前".equals(day)) return null;
            return new RelativeTime(day.startsWith("明") ? 1 : day.startsWith("后") ? 2 : 0,
                    day.endsWith("晚") ? LocalTime.of(19, 0) : day.endsWith("早") ? LocalTime.of(7, 0) : null);
        }
        String day = match.group(1);
        String period = match.group(2) == null ? day : match.group(2);
        int hour = hour(match.group(3));
        if (hour < 0 || hour > 23) return null;
        if (hour < 12 && (period.contains("晚") || period.equals("下午"))) hour += 12;
        int minute = match.group(4) != null ? Integer.parseInt(match.group(4)) : match.group(5) != null ? 30 : 0;
        int days = day.startsWith("明") ? 1 : day.startsWith("后") ? 2 : 0;
        return new RelativeTime(days, LocalTime.of(hour, minute));
    }

    static int hour(String text) {
        if (text.charAt(0) >= '0' && text.charAt(0) <= '9') return Integer.parseInt(text);
        String digits = "零一二三四五六七八九";
        String normalized = text.replace('两', '二');
        if (normalized.length() == 1) return normalized.equals("十") ? 10 : digits.indexOf(normalized);
        int tens = normalized.indexOf('十');
        if (tens < 0 || tens > 1 || normalized.length() - tens > 2) return -1;
        int tail = normalized.length() == tens + 1 ? 0 : digits.indexOf(normalized.charAt(tens + 1));
        if (tail < 0) return -1;
        return (tens == 0 ? 1 : digits.indexOf(normalized.charAt(0))) * 10 + tail;
    }

    private static String text(JsonNode node, String field, int limit) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (!value.isString() || value.asString().isBlank()
                || value.asString().codePointCount(0, value.asString().length()) > limit
                || value.asString().codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid advice context");
        }
        return value.asString().strip();
    }

    public enum ForecastPeriod {
        NEXT_TWO_DAYS, THIS_WEEKEND, NEXT_WEEKEND;

        static ForecastPeriod detect(String message) {
            if (TWO_DAY_HINT.matcher(message).find()) return NEXT_TWO_DAYS;
            var weekend = WEEKEND.matcher(message);
            if (!weekend.find()) return null;
            return weekend.group().startsWith("下") ? NEXT_WEEKEND : THIS_WEEKEND;
        }

        public ForecastDates dates(LocalDate today) {
            if (this == NEXT_TWO_DAYS) return new ForecastDates(today.plusDays(1), today.plusDays(2));
            LocalDate sunday = today.with(DayOfWeek.SUNDAY).plusWeeks(this == NEXT_WEEKEND ? 1 : 0);
            return new ForecastDates(sunday.equals(today) ? today : sunday.minusDays(1), sunday);
        }
    }

    public record ForecastDates(LocalDate start, LocalDate end) { }

    public record RelativeTime(int days, LocalTime time) { }
}
