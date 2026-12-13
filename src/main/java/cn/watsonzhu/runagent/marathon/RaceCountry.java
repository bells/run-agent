package cn.watsonzhu.runagent.marathon;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import cn.watsonzhu.runagent.conversation.ChatHistory;

/** A geographic hint for interpreting 国内, never an identity or an authorization decision. */
public record RaceCountry(String code, String name, String iso3, String english) {
    private static final Map<String, RaceCountry> COUNTRIES = Arrays.stream(Locale.getISOCountries())
            .map(code -> Locale.of("", code))
            .map(locale -> new RaceCountry(locale.getCountry(), locale.getDisplayCountry(Locale.CHINA),
                    locale.getISO3Country(), locale.getDisplayCountry(Locale.ENGLISH)))
            .collect(Collectors.toUnmodifiableMap(RaceCountry::code, country -> country));
    static final RaceCountry CHINA = COUNTRIES.get("CN");
    private static final Pattern LOCATION = Pattern.compile("我(?:现在|目前|当前|住)?在\\s*([\\p{IsHan}]{2,12})");
    private static final Pattern DOMESTIC = Pattern.compile("国内(?!外|地)");
    private static final Pattern COUNTRY_REPLY = Pattern.compile("^(?:我(?:目前|现在|住)?在|指的是|是指|指|是)?([\\p{IsHan}]{2,12}?)籍?[。？?]?$");
    private static final Set<String> CHINA_REGIONS = Set.of("中国大陆", "中国香港", "中国澳门", "中国台湾");

    static boolean domestic(String text) {
        return DOMESTIC.matcher(text).find();
    }

    public static RaceCountry location(String message, List<ChatHistory.Entry> history, String header) {
        if (!domestic(message)) return null;
        var stated = statedLocation(message);
        if (stated != null) return stated;
        var previous = history.reversed().stream().filter(item -> "user".equals(item.role()))
                .findFirst().map(item -> statedLocation(item.content()));
        return previous.orElseGet(() -> header != null && header.matches("[A-Za-z]{2}")
                ? COUNTRIES.get(header.toUpperCase(Locale.ROOT)) : null);
    }

    private static RaceCountry statedLocation(String text) {
        var match = LOCATION.matcher(text);
        return match.find() ? namedPrefix(match.group(1)) : null;
    }

    private static RaceCountry namedPrefix(String value) {
        return COUNTRIES.values().stream().filter(country -> value.startsWith(country.name()))
                .max(java.util.Comparator.comparingInt(country -> country.name().length())).orElse(null);
    }

    static RaceCountry clarification(String text) {
        var reply = COUNTRY_REPLY.matcher(text.strip());
        if (!reply.matches()) return null;
        return COUNTRIES.values().stream().filter(country -> reply.group(1).equals(country.name())).findFirst().orElse(null);
    }

    static RaceCountry explicit(String text) {
        if (text.contains("中国籍") || text.contains("中国选手") || text.contains("中国运动员")
                || text.contains("中国跑者") || text.contains("中国内地") || text.contains("中国境内") || text.contains("中国大陆")) return CHINA;
        if (!text.contains("籍") && !text.contains("境内")) return null;
        return COUNTRIES.values().stream().filter(country -> text.contains(country.name() + "籍")
                || text.contains(country.name() + "境内")).findFirst().orElse(null);
    }

    boolean matches(String value) {
        return value != null && (code.equalsIgnoreCase(value) || iso3.equalsIgnoreCase(value)
                || name.equals(value) || english.equalsIgnoreCase(value));
    }

    boolean includesEvent(String country) {
        return matches(country) || equals(CHINA) && CHINA_REGIONS.contains(country);
    }
}
