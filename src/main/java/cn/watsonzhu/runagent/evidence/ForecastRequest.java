package cn.watsonzhu.runagent.evidence;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.evidence.AdviceContext.ForecastPeriod;

/** A weather request has no server timezone. Resolve it against the selected place's local day. */
public record ForecastRequest(String city, Kind kind, Day day, LocalDate date, LocalTime time, Window window,
                              ForecastPeriod period, Scope scope) {
    public ForecastRequest(String city, Kind kind, Day day, LocalDate date, LocalTime time, Window window,
                           ForecastPeriod period) {
        this(city, kind, day, date, time, window, period, Scope.DEFAULT);
    }

    public enum Scope { DEFAULT, WHOLE_DAY, RACE_START }
    public enum Kind { NOW, HOUR, WINDOW, DAY, RANGE }
    public enum Day { TODAY, TOMORROW, DAY_AFTER_TOMORROW, ABSOLUTE, MISSING, UNRESOLVED }
    public enum Window {
        RACE_MORNING(7), MORNING(8), AFTERNOON(14), EVENING(18);
        private final int start;
        Window(int start) { this.start = start; }
        public List<Integer> hours() { return List.of(start, start + 1, start + 2, start + 3); }

        // Sample hours are representative only. A 06:30 start still belongs to the morning.
        public boolean matchesStart(LocalTime time) {
            int hour = time.getHour();
            return switch (this) {
                case MORNING, RACE_MORNING -> hour < 12;
                case AFTERNOON -> hour >= 12 && hour < 18;
                case EVENING -> hour >= 18;
            };
        }
    }

    public boolean ready() {
        return city != null && !city.isBlank() && day != Day.UNRESOLVED && day != Day.MISSING
                && (day != Day.ABSOLUTE || date != null) && (scope != Scope.RACE_START || time != null)
                && switch (kind) {
                    case NOW, DAY -> true;
                    case HOUR -> time != null;
                    case WINDOW -> window != null;
                    case RANGE -> period != null;
                };
    }

    public LocalDate resolveDate(LocalDate today) {
        return switch (day) {
            case TODAY -> today;
            case TOMORROW -> today.plusDays(1);
            case DAY_AFTER_TOMORROW -> today.plusDays(2);
            case ABSOLUTE -> date;
            case MISSING, UNRESOLVED -> null;
        };
    }

    private static final Pattern DATE = Pattern.compile("(?<![0-9])(\\d{4})(?:-|年)(\\d{1,2})(?:-|月)(\\d{1,2})(?:日|号)?(?![0-9])"
            + "|大后天|今天|今早|今晚|明天|明早|明晚|后天|昨日|昨天|前天|\\d{1,2}月\\d{1,2}[日号]?|(?:下|这|本)?(?:周|星期)[一二三四五六日天]");
    private static final Pattern CLOCK = Pattern.compile("(?<![0-9])([0-9]{1,2}|[零一二两三四五六七八九十]{1,3})\\s*"
            + "(?:[:：](\\d{2})|点(?:(半)|(\\d{1,2})分?)?)(?![0-9])");
    private static final Pattern SLOT = Pattern.compile("今早|明早|早上|上午|清晨|晨跑|下午|晚上|今晚|明晚|夜跑|傍晚|中午|凌晨");
    private static final Pattern WHOLE_DAY = Pattern.compile("全天|一整天|整天");
    private static final Pattern WHOLE_WINDOW = Pattern.compile("整(?:个)?(上午|早上|下午|晚上)");
    private static final Pattern RACE_START = Pattern.compile("(?:发枪|鸣枪|开跑|起跑|开赛)(?:时|那会|那一刻|的?天气|的?气温)");
    private static final Pattern NOW = Pattern.compile("现在(?!说)|当前|此刻|实时");

    /** Explicit values parsed from one user turn. No relative date from an older turn is executable. */
    public record Timing(Day day, LocalDate date, LocalTime time, Window window, ForecastPeriod period, boolean now,
                         boolean invalid, Scope scope) {
        public boolean hasTime() { return time != null || window != null || scope != Scope.DEFAULT; }
        public boolean hasDate() { return day != null || period != null; }
    }

    public static boolean hasTimeExpression(String text) {
        return SLOT.matcher(text).find() || CLOCK.matcher(text).find();
    }

    public static Timing parse(String question) {
        return parse(question, null);
    }

    public static Timing parse(String question, String timeQuote) {
        var period = ForecastPeriod.detect(question.replace("查一下", ""));
        var dates = DATE.matcher(question);
        Day day = null;
        LocalDate date = null;
        boolean invalid = false;
        while (period == null && dates.find()) {
            if (dates.group(1) != null) {
                try {
                    LocalDate value = LocalDate.of(Integer.parseInt(dates.group(1)), Integer.parseInt(dates.group(2)),
                            Integer.parseInt(dates.group(3)));
                    if (date != null && !date.equals(value)) invalid = true;
                    date = value;
                } catch (DateTimeException badDate) {
                    invalid = true;
                }
            }
            Day value = switch (dates.group()) {
                case "今早", "今晚", "今天" -> Day.TODAY;
                case "明早", "明晚", "明天" -> Day.TOMORROW;
                case "后天" -> Day.DAY_AFTER_TOMORROW;
                default -> dates.group(1) == null ? Day.UNRESOLVED : Day.ABSOLUTE;
            };
            if (day != null && day != value) invalid = true;
            day = value;
        }
        String timeText = effectiveTime(question, timeQuote);
        // A stated start time can select a card within a requested span, never replace the span.
        if (WHOLE_DAY.matcher(timeText).find()) {
            return new Timing(day, date, null, null, period, false, invalid, Scope.WHOLE_DAY);
        }
        var whole = WHOLE_WINDOW.matcher(timeText);
        Window requested = whole.find() ? windowFor(whole.group(1)) : null;
        if (requested != null && whole.find()) invalid = true;
        var slot = SLOT.matcher(requested == null ? timeText : WHOLE_WINDOW.matcher(timeText).replaceAll(""));
        String part = slot.find() ? slot.group() : "";
        if (part.isEmpty() && timeText.length() < question.length()) {
            String original = question.substring(0, question.length() - timeText.length());
            var previous = SLOT.matcher(original);
            if (previous.find()) {
                if (canInheritPeriod(original, previous.end())) part = previous.group();
                else invalid = true;
            }
        }
        Window window = windowFor(part);
        while (slot.find()) {
            if (window != windowFor(slot.group())) invalid = true;
        }
        var clock = CLOCK.matcher(timeText);
        LocalTime time = null;
        if (clock.find()) {
            int hour = AdviceContext.hour(clock.group(1));
            int minute = clock.group(2) != null ? Integer.parseInt(clock.group(2)) : clock.group(3) != null ? 30
                    : clock.group(4) != null ? Integer.parseInt(clock.group(4)) : 0;
            if (hour > 0 && hour < 12 && (window == Window.AFTERNOON || window == Window.EVENING
                    || "中午".equals(part) && hour < 5)) hour += 12;
            if (hour < 0 || hour >= 24 || minute >= 60 || clock.find()) invalid = true;
            else time = LocalTime.of(hour, minute);
            window = null;
        } else if (!part.isEmpty() && window == null) {
            invalid = true;
        }
        Scope scope = Scope.DEFAULT;
        if (requested != null) {
            window = requested;
            if (time != null && !window.matchesStart(time)) time = null;
        } else if (RACE_START.matcher(timeText).find()) {
            // In “明早发枪时” the morning qualifies the start, not the requested forecast span.
            scope = Scope.RACE_START;
        }
        return new Timing(day, date, time, window, period, NOW.matcher(question).find(), invalid, scope);
    }

    /** Only a single, affirmative time like “下午三点” can qualify a replacement clock. */
    private static boolean canInheritPeriod(String original, int periodEnd) {
        if (original.contains("不") || original.contains("没") || original.contains("取消")
                || original.contains("别") || SLOT.matcher(original).find(periodEnd)) return false;
        var clock = CLOCK.matcher(original);
        if (!clock.find() || clock.start() < periodEnd || !original.substring(periodEnd, clock.start()).isBlank()) return false;
        int hour = AdviceContext.hour(clock.group(1));
        return hour >= 0 && hour < 24 && (clock.group(4) == null || Integer.parseInt(clock.group(4)) < 60)
                && !clock.find();
    }

    private static Window windowFor(String part) {
        return switch (part) {
            case "明早", "今早", "早上", "上午", "清晨", "晨跑" -> Window.MORNING;
            case "下午" -> Window.AFTERNOON;
            case "今晚", "明晚", "傍晚", "晚上", "夜跑" -> Window.EVENING;
            default -> null;
        };
    }

    private static String effectiveTime(String question, String timeQuote) {
        // A correction changes the time independently of a date earlier in the same sentence.
        int change = question.lastIndexOf('改');
        if (change >= 0) {
            String revision = question.substring(change + 1);
            if (hasTimeExpression(revision)) return revision;
        }
        if (timeQuote != null && question.contains(timeQuote)) {
            var slots = SLOT.matcher(question);
            while (slots.find()) {
                if (question.startsWith("不是", slots.start() - 2) && question.indexOf(timeQuote, slots.end()) >= 0) {
                    return question.substring(slots.end());
                }
            }
        }
        return question;
    }

    public static ForecastRequest forTurn(String city, Timing current, Timing past, boolean race, LocalDateTime ui,
                                          boolean unresolved) {
        if (current.period() != null) {
            return new ForecastRequest(city, Kind.RANGE, Day.TODAY, null, null, null, current.period());
        }
        Day day = current.day();
        LocalDate date = current.date();
        LocalTime time = current.time();
        Window window = current.window();
        Kind kind = Kind.DAY;
        if (current.now() && day == null && !current.hasTime()) {
            day = Day.TODAY;
            kind = Kind.NOW;
        } else if (past != null) {
            if (day == null && past.day() == Day.ABSOLUTE) {
                day = Day.ABSOLUTE;
                date = past.date();
            }
            // A period of the day is reusable independently of its relative date. A past start time is not.
            if (!current.hasTime() && !past.invalid() && (past.day() == null || day == past.day())
                    && (past.date() == null || past.date().equals(date))) {
                time = past.time();
                if (past.scope() != Scope.RACE_START) window = past.window();
            }
            if (day == null && (past.hasDate() || past.hasTime())) unresolved = true;
        }
        if (day == null && ui != null && !current.hasTime() && !unresolved) {
            day = Day.ABSOLUTE;
            date = ui.toLocalDate();
            time = ui.toLocalTime();
        }
        if (day == null) {
            // Only an absent date can be filled by a verified edition. Conflicting or unsafe input stays unresolved.
            day = race || current.hasTime() ? Day.MISSING : Day.TODAY;
            if (day == Day.TODAY) kind = Kind.NOW;
        }
        if (current.scope() == Scope.RACE_START) kind = Kind.HOUR;
        else if (window != null) kind = Kind.WINDOW;
        else if (time != null) kind = Kind.HOUR;
        if (race && window == Window.MORNING) window = Window.RACE_MORNING;
        return new ForecastRequest(city, kind, unresolved || current.invalid() ? Day.UNRESOLVED : day,
                date, time, window, null, current.scope());
    }
}
