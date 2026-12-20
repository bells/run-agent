package cn.watsonzhu.runagent.evidence;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.function.Function;
import java.util.stream.Collectors;

import cn.watsonzhu.runagent.evidence.RunningEvidenceService.EvidenceStatus;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.Weather;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.WeatherFailure;

/** Internal only. The wire representation is always one measured hour or the existing daily card. */
public record ForecastWindow(Weather card, String summary, boolean adverse) {
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("HH", Locale.ROOT);

    record Sample(ZonedDateTime time, Weather value) {
        boolean overlap() {
            return time.getZone().getRules().getValidOffsets(time.toLocalDateTime()).size() > 1;
        }

        String label() {
            return HOUR.format(time) + (overlap() ? "（UTC" + time.getOffset() + "）" : "");
        }
    }

    static ForecastWindow failed(WeatherFailure reason) {
        String text = switch (reason) {
            case OUTSIDE_WINDOW -> "所选时段已过或超出预报范围，请选择当地今天起七天内的时间。";
            case LOCATION_NO_MATCH -> "未能唯一匹配城市，请确认城市全名。";
            case HOUR_MISSING, MEASUREMENTS_MISSING -> "所选时段预报缺测，出发前请核对当地最新天气。";
            default -> "天气预报暂不可用，出发前请核对当地最新天气。";
        };
        return new ForecastWindow(Weather.failed(reason), text, false);
    }

    static ForecastWindow clarify(ForecastRequest request) {
        String text = request.city() == null || request.city().isBlank()
                ? "请确认要查天气的城市。" : "请确认要查天气的当地日期和时段。";
        return new ForecastWindow(Weather.status(EvidenceStatus.NOT_REQUESTED), text, false);
    }

    static ForecastWindow daily(Weather card) {
        if (card.failure() != null) return failed(card.failure());
        var text = new StringBuilder("**").append(card.city()).append("逐日预报（当地时间）**\n");
        for (var day : card.dailyForecasts()) {
            var items = new ArrayList<String>();
            if (day.minTemperatureC() != null) items.add("最低 " + display(day.minTemperatureC()) + "°C");
            if (day.maxTemperatureC() != null) items.add("最高 " + display(day.maxTemperatureC()) + "°C");
            if (day.maxPrecipitationProbability() != null) items.add("最高降水概率 " + day.maxPrecipitationProbability() + "%");
            if (day.maxWindKph() != null) items.add("最大风速 " + display(day.maxWindKph()) + " km/h");
            text.append("\n- ").append(day.date()).append(" ").append(items.isEmpty() ? "缺测" : String.join("，", items));
        }
        return new ForecastWindow(card, text.toString(), false);
    }

    static ForecastWindow hourly(ForecastRequest request, String city, LocalDate date, List<Sample> samples,
                                 WeatherFailure missing) {
        var selected = samples.stream().filter(s -> s.value() != null).findFirst();
        var card = selected.map(Sample::value).orElseGet(() -> Weather.failed(missing));
        samples = samples.stream().sorted(Comparator.comparing(Sample::time)).toList();
        var valid = samples.stream().filter(s -> s.value() != null).toList();
        var text = new StringBuilder("**").append(city).append(" ").append(date).append(" 当地整点预报**\n\n");
        if (request.window() == ForecastRequest.Window.RACE_MORNING) {
            text.append("以下为比赛上午的参考时刻，实际发枪时间以组委会通知为准。\n\n");
        }
        if (request.time() != null && request.time().getMinute() != 0
                && samples.stream().anyMatch(s -> s.time().getHour() == request.time().getHour())) {
            text.append(request.time()).append(" 参考该小时的整点预报。");
        }
        // An offset distinguishes repeated hours. Never combine them into a range or borrow a field.
        if (samples.stream().anyMatch(Sample::overlap)) {
            for (var sample : valid) measurements(text, List.of(sample));
        } else {
            measurements(text, valid);
        }
        var gaps = samples.stream().filter(s -> s.value() == null).toList();
        if (!gaps.isEmpty()) {
            text.append(labels(gaps)).append(" 时缺测");
            if (gaps.stream().anyMatch(Sample::overlap)) text.append("（夏令时切换，小时偏移不确定或无数据）");
            text.append("。");
        }
        if (samples.isEmpty()) text.append("当地时间切换，所选小时不存在，预报缺测。");
        if (selected.isPresent()) {
            text.append("天气卡片显示其中的 ").append(selected.get().label()).append(" 时");
            if (card.europeanAqi() != null) text.append("，该小时欧洲 AQI 为 ").append(card.europeanAqi());
            else text.append("，空气质量暂无数据");
            text.append("。");
        }
        return new ForecastWindow(card, text.toString(), valid.stream().anyMatch(s -> s.value().hasAdverseConditions()));
    }

    private static void measurements(StringBuilder text, List<Sample> valid) {
        var groups = new LinkedHashMap<String, List<String>>();
        field(groups, valid, "气温", "°C", Weather::temperatureC);
        field(groups, valid, "体感", "°C", Weather::apparentTemperatureC);
        field(groups, valid, "降水概率", "%", Weather::precipitationProbability);
        field(groups, valid, "风速", " km/h", Weather::windKph);
        groups.forEach((times, values) -> text.append(times).append(" 时").append(String.join("，", values)).append("。"));
    }

    private static void field(Map<String, List<String>> groups, List<Sample> samples, String name, String unit,
                              Function<Weather, Number> measurement) {
        var available = samples.stream().filter(s -> measurement.apply(s.value()) != null).toList();
        if (available.isEmpty()) return;
        var range = available.stream().mapToDouble(s -> measurement.apply(s.value()).doubleValue()).summaryStatistics();
        String value = display(range.getMin());
        if (range.getMax() > range.getMin()) value += "–" + display(range.getMax());
        groups.computeIfAbsent(labels(available), ignored -> new ArrayList<>()).add(name + " " + value + unit);
    }

    private static String labels(List<Sample> samples) {
        return samples.stream().map(Sample::label).collect(Collectors.joining("、"));
    }

    private static String display(double value) {
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }
}
