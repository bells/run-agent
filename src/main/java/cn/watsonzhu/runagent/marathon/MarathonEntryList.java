package cn.watsonzhu.runagent.marathon;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.regex.Pattern;

import static cn.watsonzhu.runagent.marathon.MarathonUpdates.*;

/** Leading entries tables in World Athletics previews have a group, a name, a federation and a mark. */
final class MarathonEntryList {
    private static final Pattern HEADER = Pattern.compile("(?i)\\bleading entries\\b\\s*[:|]?\\s*");
    private static final Pattern GROUP = Pattern.compile("(?:\\*{1,2})?(Women|Men)(?:\\*{1,2})?\\s+",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ROW = Pattern.compile("([\\p{L}.’'\\-]+(?: [\\p{L}.’'\\-]+){1,6})"
            + " \\(([A-Z]{3})\\) (\\d:[0-5]\\d:[0-5]\\d|debut)\\b");

    private MarathonEntryList() {}

    record Entry(String group, String name, String federation, String mark, String quote) {}

    static String section(String text) {
        var heading = HEADER.matcher(text);
        return heading.find() ? text.substring(heading.start()) : "";
    }

    static String render(List<Supported> evidence) {
        return List.of("女子", "男子").stream().map(group -> {
            var rows = evidence.stream().filter(item -> item.entry() != null && item.entry().group().equals(group)).toList();
            String names = rows.stream().map(Supported::entry).distinct().limit(24)
                    .map(entry -> "- " + entry.name() + "（" + entry.federation() + "，"
                            + (entry.mark().equals("debut") ? "首马" : "名单成绩 " + entry.mark()) + "）")
                    .collect(Collectors.joining("\n"));
            String sources = rows.stream().map(item -> item.source().citation()).distinct().limit(3)
                    .collect(Collectors.joining("、"));
            return rows.isEmpty() ? "" : "**" + group + "参赛名单**\n\n" + names + "\n\n来源：" + sources;
        }).filter(section -> !section.isEmpty()).collect(Collectors.joining("\n\n"));
    }

    static List<Entry> read(Query query, Source source) {
        if (query.kind() != Kind.LINEUP || query.project() != null
                || !source.official(query.officialHosts()) || !MarathonUpdates.lineupTitleMatches(query, source)) return List.of();
        String text = normalize(source.text());
        var heading = HEADER.matcher(text);
        if (!heading.find()) return List.of();
        int offset = heading.end();
        String group = null;
        var entries = new ArrayList<Entry>();
        while (offset < text.length() && entries.size() < 24) {
            var section = GROUP.matcher(text).region(offset, text.length());
            if (section.lookingAt()) {
                group = section.group(1).equalsIgnoreCase("Women") ? "女子" : "男子";
                offset = section.end();
            }
            var row = ROW.matcher(text).region(offset, text.length());
            if (group == null || !row.lookingAt()) break;
            entries.add(new Entry(group, row.group(1), row.group(2), row.group(3), row.group()));
            offset = row.end();
            while (offset < text.length() && Character.isWhitespace(text.charAt(offset))) offset++;
        }
        return entries;
    }
}
