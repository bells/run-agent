package cn.watsonzhu.runagent.marathon;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.time.DayOfWeek;
import java.util.Optional;
import java.util.regex.Pattern;

/** A city-named race and a date stated together by the runner. */
record RaceWeekRequest(String race, String city, LocalDate date) {
    private static final String DAY = "(今天|明天|后天|(?:本|这)?周[一二三四五六日天]|[0-9]{4}-[0-9]{2}-[0-9]{2})";
    private static final String CITY_RACE = "([\\p{IsHan}]{2,7}?)(半程马拉松|马拉松|半马|全马)";
    private static final Pattern BEFORE_NAME = Pattern.compile(DAY + "\\s*(?:周[一二三四五六日天])?"
            + "(?:我(?:朋友)?)?(?:准备|打算|计划|将|要)?(?:去)?(?:参加|参赛|跑)\\s*" + CITY_RACE);
    private static final Pattern AFTER_NAME = Pattern.compile("(?:^|参加|报名了|去跑|[，,。])\\s*" + CITY_RACE
            + "(?:将于|定于|在)?\\s*" + DAY + "(?:就要|就|要|将)?(?:开跑|起跑|开赛|举行)");
    private static final Pattern UNSPECIFIED = Pattern.compile("一场|这场|那场|哪场|哪个|一[个次]|朋友|同事|同学|我的|人生|首场|首次|明年|今年|附近|当地");

    static Optional<RaceWeekRequest> parse(String question, LocalDate today) {
        var before = BEFORE_NAME.matcher(question);
        var after = AFTER_NAME.matcher(question);
        String city, race, day;
        if (before.find()) {
            day = before.group(1);
            city = before.group(2);
            race = city + before.group(3);
        } else if (after.find()) {
            day = after.group(3);
            city = after.group(1);
            race = city + after.group(2);
        } else {
            return Optional.empty();
        }
        if (UNSPECIFIED.matcher(city).find()) return Optional.empty();
        try {
            LocalDate date = switch (day) {
                case "今天" -> today;
                case "明天" -> today.plusDays(1);
                case "后天" -> today.plusDays(2);
                default -> day.contains("周")
                        ? today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                            .plusDays("一二三四五六日".indexOf(day.replace('天', '日').charAt(day.length() - 1)))
                        : LocalDate.parse(day);
            };
            return date.isBefore(today) || date.isAfter(today.plusDays(6))
                    ? Optional.empty() : Optional.of(new RaceWeekRequest(race, city, date));
        } catch (DateTimeException invalid) {
            return Optional.empty();
        }
    }
}
