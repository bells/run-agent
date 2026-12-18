package cn.watsonzhu.runagent.evidence;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AdviceContextTest {
    @Test
    void separatesRangesFromCitiesAndUsesSelectedLocationOnlyAsFallback() {
        var selected = new AdviceContext("北京", java.time.LocalDateTime.parse("2026-12-18T15:00"));
        for (String question : List.of("明后天周末深圳天气怎么样", "明后天深圳天气怎么样", "深圳周末天气怎么样",
                "这周末深圳天气如何", "深圳下周末会下雨吗", "明天和后天深圳的天气怎么样", "周六周日深圳天气怎么样",
                "请问这个周末深圳天气如何", "深圳这边本周末天气如何", "我在深圳，周末适合跑步吗", "深圳周末适合跑步吗", "下周末深圳气温多少",
                "周末深圳会不会下雨", "帮我查一下本周末深圳的天气", "深圳明后天会降温吗")) {
            var parsed = selected.withChatHints(question);
            assertThat(parsed.city()).as(question).isEqualTo("深圳");
            assertThat(parsed.runningAt()).isNull();
        }
        for (String text : List.of("周末天气怎么样", "明后天周末天气怎么样", "下周末会下雨吗", "周末适合跑步吗", "周末会不会下雨", "明后天会不会下雨吗", "这周末的天气怎么样",
                "请问周末天气怎么样", "明天会不会下雨", "帮我查一下周末天气怎么样")) {
            assertThat(selected.withChatHints(text).city()).as(text).isEqualTo("北京");
            assertThat(AdviceContext.NONE.withChatHints(text).city()).as(text).isNull();
        }
    }

    @Test
    void politenessPrefixDoesNotChangeWeekendOrPlace() {
        var friday = java.time.LocalDate.parse("2026-12-18");
        for (var text : List.of("帮我查一下周末深圳天气", "查一下周末深圳天气", "请问这周末深圳天气怎么样")) {
            var parsed = AdviceContext.NONE.withChatHints(text);
            assertThat(parsed.city()).as(text).isEqualTo("深圳");
            assertThat(parsed.forecastPeriod().dates(friday).start()).as(text).isEqualTo(friday.plusDays(1));
        }
        assertThat(AdviceContext.NONE.withChatHints("帮我查一下下周末深圳天气").forecastPeriod().dates(friday).start())
                .isEqualTo(friday.plusDays(8));
    }

    @Test
    void cityAndForecastHourCanAppearOnEitherSideOfTheDay() {
        var now = java.time.LocalDateTime.parse("2026-12-13T13:00");
        for (String message : List.of("今天上海下午5点适合户外轻松跑5公里吗？", "上海今天下午 5 点适合跑步吗？",
                "今天上海下午五点天气怎么样？")) {
            var context = AdviceContext.NONE.withChatHints(message);
            assertThat(context.city()).as(message).isEqualTo("上海");
            assertThat(context.resolveTime(now)).as(message).isEqualTo(now.withHour(17));
        }
        assertThat(AdviceContext.NONE.withChatHints("今天下午5点适合跑步吗？").city()).isNull();
    }

    @Test
    void keepsTheCityNameWholeWhenWordsStandBetweenItAndTheWeatherWords() {
        // The city name is matched lazily. It used to grow over the words in between ("上海会", "上海这边"),
        // or the question named no city at all, and the forecast could not be looked up.
        for (var entry : Map.ofEntries(
                Map.entry("明天上海会下雨吗？", "上海"),
                Map.entry("明天上海会下雨吗？穿哪双跑鞋合适？", "上海"),
                Map.entry("明天上海会不会下雨？", "上海"),
                Map.entry("明天上海这边的天气怎么样？", "上海"),
                Map.entry("明天上海适不适合跑步？", "上海"),
                Map.entry("上海明天要下雨吗？", "上海"),
                Map.entry("上海明天早上会下雨吗？", "上海"),
                Map.entry("上海这边明天天气如何？", "上海"),
                Map.entry("北京明天会下雪吗？", "北京"),
                Map.entry("明天乌鲁木齐会下雪吗？", "乌鲁木齐"),
                Map.entry("明天哈尔滨会下雪吗？", "哈尔滨")).entrySet()) {
            assertThat(AdviceContext.NONE.withChatHints(entry.getKey()).city()).as(entry.getKey()).isEqualTo(entry.getValue());
        }
    }

    @Test
    void keepsTheCityAfterTheResidencePrefixWhenAnActivityOrAreaFollows() {
        for (var entry : Map.of(
                "我在上海跑步，明天天气怎么样？", "上海",
                "我在会理训练，明天天气怎么样？", "会理",
                "我现在在上海这边，明天天气怎么样？", "上海",
                "我在北京工作，明天天气怎么样？", "北京").entrySet()) {
            assertThat(AdviceContext.NONE.withChatHints(entry.getKey()).city()).as(entry.getKey()).isEqualTo(entry.getValue());
        }
    }

    @Test
    void stillReadsTheFormsThatNamedACityBefore() {
        for (var entry : Map.of(
                "明天上海天气怎么样？", "上海",
                "上海明天天气怎么样？", "上海",
                "后天北京空气质量适合户外跑吗？", "北京",
                "我在北京，明天早上 7 点适合跑步吗？", "北京",
                "结合今天上海天气，我能不能出去跑个 10 公里？", "上海",
                "明天上海可以跑步吗？", "上海",
                "上海明天能跑步吗？", "上海",
                "我在上海，今晚七点跑间歇。", "上海").entrySet()) {
            assertThat(AdviceContext.NONE.withChatHints(entry.getKey()).city()).as(entry.getKey()).isEqualTo(entry.getValue());
        }
    }

    @Test
    void namesNoCityWithoutAWeatherOrRunningCue() {
        for (String message : List.of("明天适合跑步吗？", "我喜欢上海", "明天我要去上海跑步", "明天我打算去上海跑步",
                "今天上海跑了 10 公里", "上海下雨了", "上海跑步", "明天我去上海工作", "明天上海热不热")) {
            assertThat(AdviceContext.NONE.withChatHints(message).city()).as(message).isNull();
        }
    }
}
