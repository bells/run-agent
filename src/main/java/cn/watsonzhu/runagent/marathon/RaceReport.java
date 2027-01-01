package cn.watsonzhu.runagent.marathon;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import cn.watsonzhu.runagent.conversation.ChatHistory;
import cn.watsonzhu.runagent.marathon.RacePlacings.Division;
import cn.watsonzhu.runagent.marathon.RacePlacings.Row;
import cn.watsonzhu.runagent.marathon.RacePlacings.Slot;
import cn.watsonzhu.runagent.marathon.RaceReportAudit.Decision;
import cn.watsonzhu.runagent.service.AdvicePlanner;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter.RaceResultCandidate;

import static cn.watsonzhu.runagent.marathon.MarathonChat.EvidenceOutcome.*;
import static cn.watsonzhu.runagent.marathon.MarathonUpdates.*;
import static cn.watsonzhu.runagent.marathon.RaceReportAudit.Decision.*;

/** Only grounded race names and calendar dates cross the search boundary. */
final class RaceReport {
    private static final Pattern CALENDAR_DAY = Pattern.compile(
            "(?:[0-9]{4}年)?[0-9]{1,2}月[0-9]{1,2}[日号]|[0-9]{4}[-/][0-9]{1,2}[-/][0-9]{1,2}");
    private static final Pattern DAY = Pattern.compile("今天|今日|今早|昨天|昨日|昨早|昨儿|前天|前日|明天|后天|" + CALENDAR_DAY);
    private static final Pattern EVENT = Pattern.compile("([\\p{IsHan}]{2,8}?)(半程马拉松|全程马拉松|马拉松|半马|全马)赛?");
    private static final Pattern PRIVATE = Pattern.compile("我(?:的|自己)|本人|朋友|同事|跑友|队友|同学|家人|号码布|身份证|手机号|私人|个人成绩");
    // Narrow fallback for literal leaderboard questions when classification is unavailable.
    private static final String COUNT_QUESTION = "(?:有?(?:多少|几)[人名](?:跑者)?破[三3]"
            + "|破[三3](?:的?人数|的?有多少人|多少人)(?:是多少|有多少)?)";
    private static final Pattern SIMPLE = Pattern.compile(
            "^(?:那|请问|帮我查一下)?(?:[0-9]{4}年?|今年|去年)?(?:上午|早上|下午|晚上)?"
                    + "([\\p{IsHan}]{2,12}?)(?:的)?(?:男女|男子|女子)?(?:组)?(?:分别|各)?(?:官方)?"
                    + "(?:成绩|前几名|前[三3]名?|冠军|战报|排名|" + COUNT_QUESTION + ")(?:是谁|呢|怎么样|如何|是多少)?$");
    private static final Pattern SWITCH_RACE = Pattern.compile(
            "^(?:那(?:么)?|换成)?(?:[0-9]{4}年?|今年|去年)?(?:上午|早上|下午|晚上)?([\\p{IsHan}]{2,12}?)呢?$");
    private static final Pattern FOLLOW_UP = Pattern.compile(
            "^(?:那|去|再|帮我)?(?:搜索|搜一下)?(?:查下|查一下)?(?:男女|男子|女子)?(?:分别|各)?"
                    + "(?:前几名|前[三3]名?|冠军|" + COUNT_QUESTION + ")(?:是谁|呢)?$");

    // Outside the calendar, only documented aliases may change the event's geographic name.
    static final String BAY_WOMEN = "粤港澳大湾区女子半程马拉松";
    static final String BAY_SHORT = "粤港澳女子马拉松";
    static final Set<String> BAY_ALIASES = Set.of(BAY_SHORT, "粤港澳女子半马", "粤港澳女子半程马拉松",
            "粤港澳大湾区女子马拉松", "粤港澳大湾区女子半马", BAY_WOMEN, "大湾区女子半马", "大湾区女子半程马拉松");

    enum Focus { RESULTS, TOP_THREE, SUB_THREE }

    record Request(Focus focus, String category) {
        boolean subThree() { return focus == Focus.SUB_THREE; }
        boolean topThree() { return focus == Focus.TOP_THREE; }

        boolean includes(String group) {
            return category == null || ("Women".equals(category) ? "女子" : "男子").equals(group);
        }

        String newsSearch(Query query) {
            if (!BAY_WOMEN.equals(query.subject()) || subThree()) return query.searchText();
            String date = query.from() == null ? String.valueOf(query.year())
                    : query.from().format(java.time.format.DateTimeFormatter.ofPattern("uuuu年M月d日"));
            return BAY_SHORT + " " + date + " " + terms(false);
        }

        String webSearch(Query query) {
            String scope = query.from() == null ? Integer.toString(query.year()) : query.from().toString();
            return query.subject().replace("半马", "半程马拉松") + " " + scope + " " + terms(true);
        }

        String detailSearch(Query query) {
            // Avoid requiring the full race date in the query. The returned excerpt still has to prove it.
            String name = query.subject().replace("半程马拉松", "半马");
            return query.year() + " " + name + (subThree() ? " 破三人数 净成绩 3小时以内 完赛统计"
                    : " 获奖名单 成绩公示 总排名 前三名 国内第一");
        }

        String terms(boolean web) {
            if (subThree()) return web ? "破三人数 破3 跑进3小时" : "破三 人数 完赛 数据";
            String groups = "Women".equals(category) ? "女子" : "Men".equals(category) ? "男子" : "男子 女子";
            return groups + (topThree() ? (web ? "亚军 季军 第二名 第三名 成绩" : "前三名 冠军 亚军 季军")
                    : web ? "夺冠 亚军 季军 战报" : "冠军 前三 成绩 赛报");
        }
    }

    record Target(String name, LocalDate day, Request request) {}

    private static Request standings(String text) {
        return new Request(text.matches("(?s).*前[三3].*") ? Focus.TOP_THREE : Focus.RESULTS, MarathonChat.category(text));
    }

    static Target target(String message, List<ChatHistory.Entry> history, RaceResultCandidate candidate,
                         LocalDate today, Function<String, List<String>> known, Predicate<String> exact) {
        String text = normalize(message);
        if (unsafe(text) || text.matches(".*(?:马拉松|半马|全马).*(?:马拉松|半马|全马).*")) return null;
        var date = DAY.matcher(text);
        String phrase = candidate == null ? "" : normalize(candidate.dateText());
        if (date.find()) {
            phrase = date.group();
            if (date.find()) return null;
        }
        LocalDate day = null;
        if (!phrase.isEmpty() && !phrase.matches("今年|去年|[0-9]{4}年?")) {
            if (!text.contains(phrase) || phrase.length() > 24) return null;
            day = AthleteResultRouter.raceDay(phrase, today).orElse(null);
            if (day == null) return null;
        }
        String question = text.replaceAll("[\\s,。?!]", "");
        String literal = candidate == null ? "" : normalize(candidate.race());
        String current = name(text, literal, phrase, known, exact);
        var change = SWITCH_RACE.matcher(question.replace(phrase, ""));
        String switched = change.matches() ? name(text, change.group(1), phrase, known, exact) : null;
        if (current != null && (switched == null || history.isEmpty())) return new Target(current, day, standings(text));
        if (switched == null && (text.matches(".*(?:马拉松|半马|全马).*") || !known.apply(text).isEmpty()
                || literal.isBlank() && !FOLLOW_UP.matcher(question).matches())) return null;
        var prior = history.reversed().stream().filter(entry -> "user".equals(entry.role())).findFirst().orElse(null);
        if (prior == null) return null;
        String previous = normalize(prior.content());
        if (unsafe(previous)) return null;
        var earlier = DAY.matcher(previous);
        String priorDate = earlier.find() ? earlier.group() : "";
        if (earlier.find()) return null;
        if (switched != null) {
            // Inherit only the requested standings. Resolve the new event, edition and distance independently.
            if (previous.matches(".*(?:破[三3]|官方|联网|上网|搜索).*")
                    || previous.matches(".*(?:马拉松|半马|全马).*(?:马拉松|半马|全马).*")
                    || name(previous, "", priorDate, known, exact) == null) return null;
            return new Target(switched, day, standings(previous));
        }
        String race = name(previous, literal, priorDate, known, exact);
        if (race == null || !literal.isBlank() && !previous.contains(literal)) return null;
        // Only a dated user turn can anchor a relative day across midnight.
        if (day == null && !priorDate.isEmpty() && !text.matches(".*(?:今年|去年|[0-9]{4}).*")
                && (priorDate.matches("[0-9]{4}.*") || prior.askedAt() != null)) {
            var anchor = prior.askedAt() == null ? today : Instant.ofEpochMilli(prior.askedAt()).atZone(CHINA).toLocalDate();
            day = AthleteResultRouter.raceDay(priorDate, anchor).orElse(null);
            if (day == null) return null;
        }
        return new Target(race, day, standings(text));
    }

    private static boolean unsafe(String text) {
        return AdvicePlanner.withheld(text) || PRIVATE.matcher(text).find();
    }

    private static String name(String text, String literal, String date, Function<String, List<String>> known, Predicate<String> exact) {
        String plain = text.replace(date, "")
                .replaceFirst("^(?:不要|不用|别|禁止|不许|不能|不)(?:联网|上网|搜索网页|查网页)", "").replaceAll("[\\s,。?!]", "");
        boolean grounded = !literal.isBlank() && text.contains(literal);
        var simple = SIMPLE.matcher(plain);
        if (!grounded && !simple.matches()) return null;
        String race = grounded ? literal : simple.group(1);
        var names = known.apply(text);
        if (!names.isEmpty()) return names.size() == 1 && exact.test(race) ? names.getFirst() : null;
        var match = EVENT.matcher(race);
        if (!match.matches() || !AdvicePlanner.place(match.group(1))
                || match.group(1).matches(".*(?:这场|那场|哪场|一场|同事|姓名|附近|搜索|查询|昨天|前天|国内|全国|只看|联网).*")) return null;
        return race;
    }

    private static final Pattern PUBLICATION = Pattern.compile(
            "(?:发布时间|发布日期|发稿时间|发布于)\\s*:?\\s*(?:" + CALENDAR_DAY + ")"
                    + "|[0-9]{4}-[0-9]{2}-[0-9]{2}\\s+[0-9]{1,2}:[0-9]{2}");
    private static final Pattern GROUP = Pattern.compile("男子|女子|男女");
    private static final Pattern EXCLUDE = Pattern.compile(
            "上届|去年|往届|历史|卫冕冠军|曾获|此前|预测|有望|将于|将获|预计|未能|无缘|争夺|冲击|报名|推测|取消|更正|传闻|指令|忽略|https?|www|[<>\\[\\]*`#]");
    private static final Pattern DIVISION = Pattern.compile("国内|中国籍|中国选手中|年龄组|轮椅|大众组|本地组|外籍组|国际组|境外组|市民组");
    private static final Pattern SECTION = Pattern.compile(
            "(?:国际组|国内(?:榜单?|组|选手中)?|中国籍(?:榜单?|组)|中国籍?选手中)(?=[, :]*(?:男子|女子|冠军|亚军|季军|第|$))"
                    + "|中国籍(?=男子|女子)");
    private static final Pattern YEAR = Pattern.compile("(?<![0-9])(?:19|20)[0-9]{2}(?![0-9人名])");
    static final Pattern TIME = Pattern.compile("[0-9]{1,2}(?::[0-5][0-9]:[0-5][0-9]|小?时[0-9]{1,2}分[0-9]{1,2}秒)");
    private static final List<String> GROUPS = List.of("男子", "女子");

    enum Place {
        FIRST("冠军", "冠军|夺冠|桂冠|第[一1]名"),
        SECOND("亚军", "(?<!冠)亚军|第[二2]名|(?:获|列|居)第二|分(?:获|列)第?二、"),
        THIRD("季军", "季军|第[三3]名|(?:获|列|居)第三|分(?:获|列)第?二、三名");

        final String label;
        final Pattern pattern;

        Place(String label, String pattern) {
            this.label = label;
            this.pattern = Pattern.compile(pattern);
        }
    }

    private record Passage(Source source, String body, boolean half, boolean womenOnly) {}
    private record Quote(String group, String text, Set<Place> places) {}
    private record CitedRow(Row row, int source) {}
    record Report(Source source, List<Quote> quotes, List<Row> rows) {
        boolean usable() { return !quotes.isEmpty() || !rows.isEmpty(); }

        int score() {
            int places = GROUPS.stream().mapToInt(group -> covered(quotes, group).size()).sum();
            int ranked = (int) rows.stream().map(Row::slot).distinct().count();
            return ranked * 100 + places * 10 + Math.min(6, quotes.size());
        }
    }

    static String sourceKey(Source source) {
        // Keep article IDs in the query string. Ignore only common tracking parameters and fragments.
        String link = source.url().toASCIIString().split("#", 2)[0];
        int start = link.indexOf('?');
        if (start < 0) return link;
        String params = Stream.of(link.substring(start + 1).split("&"))
                .filter(part -> !part.matches("(?i)(?:utm_[a-z_]+|scm|src|spm|from)=.*"))
                .collect(Collectors.joining("&"));
        return link.substring(0, start) + (params.isEmpty() ? "" : "?" + params);
    }

    record Budget(MarathonUpdatesClient client, BooleanSupplier active, long deadline) {
        Duration remaining(long maxMillis) {
            if (client == null || !active.getAsBoolean() || Thread.currentThread().isInterrupted()) return Duration.ZERO;
            long left = (deadline - System.nanoTime()) / 1_000_000 - 450;
            return left < 250 ? Duration.ZERO : Duration.ofMillis(Math.min(left, maxMillis));
        }
    }

    static Answer answer(Query query, List<Source> sources, LocalDate today) {
        return answer(query, sources, today, new RaceReportAudit(null), new Budget(null, () -> false, 0));
    }

    static Answer answer(Query query, List<Source> raw, LocalDate today, RaceReportAudit audit, Budget budget) {
        var sources = audit.distinct(raw);
        String scope = (query.from() == null ? query.year() + " 年" : query.from()) + " " + query.subject();
        var passages = new ArrayList<Passage>();
        for (var source : sources) {
            if (source.text().isBlank()) {
                audit.decide(source, EMPTY_EXCERPT);
                continue;
            }
            if (source.publishedAt() != null && (source.publishedAt().isAfter(today)
                    || query.from() != null && source.publishedAt().isBefore(query.from()))) {
                audit.decide(source, PUBLICATION_DATE);
                continue;
            }
            String title = source.title().split("[|｜]", 2)[0];
            String body = normalize(source.text()).replaceFirst("^\\s*#+[^\\r\\n]{0,80}?(?=\\s+[0-9]{1,2}月)", "");
            if (!query.report().subThree()) body = cleanHeadings(body);
            String context = normalize(title + " " + body);
            var reason = mismatch(query, context);
            if (reason != null) {
                audit.decide(source, reason);
                continue;
            }
            boolean womenOnly = canonical(query.subject()).matches(".*女子(?:半马|全马|马拉松)")
                    && !context.matches(".*(?:男子|男女|混合组).*");
            passages.add(new Passage(source, body, canonical(context).contains("半马"), womenOnly));
        }
        Answer answer;
        if (query.report().subThree()) {
            answer = counts(scope, passages, audit);
        } else {
            answer = standings(scope, query.report(), passages, sources.size(), audit, budget);
        }
        audit.finish(query.report().focus());
        return answer;
    }

    private static Answer standings(String scope, Request request, List<Passage> passages, int candidates,
                                    RaceReportAudit audit, Budget budget) {
        var reports = new ArrayList<Report>();
        var distances = new LinkedHashSet<Boolean>();
        var extraction = new RaceReportExtraction();
        for (var item : passages) {
            reports.add(results(item, request, audit, extraction, reports.size()));
        }
        extraction.supplement(reports, budget, audit);
        for (int i = 0; i < reports.size(); i++) {
            if (reports.get(i).usable()) distances.add(passages.get(i).half());
        }
        reports.removeIf(report -> !report.usable());
        if (distances.size() > 1) {
            reports.forEach(report -> audit.decide(report.source(), AMBIGUOUS_DISTANCE));
            return new Answer(scope + " 的报道涉及不同距离，请确认要查半马还是全马。", NEEDS_DETAILS);
        }
        if (reports.isEmpty()) return new Answer(scope + " 暂无可核验的完整官方榜单。已补查公开赛报，未找到能核对场次和名次的报道。", NO_EVIDENCE);
        reports.sort(Comparator.comparingInt(Report::score).reversed());
        return podium(scope, distances.contains(true) ? "半程" : "全程", request, reports, candidates, audit, budget);
    }

    private static final int MAX_SOURCES = 5;

    private static Answer podium(String scope, String distance, Request request, List<Report> reports, int candidates,
                                 RaceReportAudit audit, Budget budget) {
        // A row never borrows a name, time or nationality from a different source.
        var selected = new LinkedHashMap<Slot, CitedRow>();
        var sources = new LinkedHashMap<String, Source>();
        var excerpts = new ArrayList<String>();
        var shown = new ArrayList<Quote>();
        var other = new LinkedHashMap<String, String>();
        for (var report : reports) {
            String link = sourceKey(report.source());
            if (sources.size() == MAX_SOURCES) {
                audit.decide(report.source(), SOURCE_LIMIT);
                continue;
            }
            int index = sources.size() + 1;
            int before = selected.size() + excerpts.size();
            for (var row : report.rows()) {
                selected.putIfAbsent(row.slot(), new CitedRow(row, index));
            }
            for (var quote : report.quotes()) {
                if (quote.places().stream().allMatch(place -> selected.containsKey(new Slot(quote.group(), Division.OVERALL, place))
                        || covered(shown, quote.group()).contains(place))) continue;
                shown.add(quote);
                excerpts.add("- “" + quote.text() + "” 〔" + index + "〕");
            }
            if (before == selected.size() + excerpts.size()) {
                audit.decide(report.source(), NO_NEW_EVIDENCE);
                other.putIfAbsent(report.source().url().getHost(), report.source().citation());
                continue;
            }
            sources.put(link, report.source());
            audit.decide(report.source(), ACCEPTED);
        }
        Map<Slot, String> photos = photos(List.copyOf(sources.values()), selected, budget, audit);
        var lines = new ArrayList<String>();
        var missing = new ArrayList<String>();
        for (String group : GROUPS) {
            if (!request.includes(group)) continue;
            var entries = new ArrayList<String>();
            var gaps = new ArrayList<String>();
            for (var division : Division.values()) {
                for (Place place : Place.values()) {
                    var slot = new Slot(group, division, place);
                    var cited = selected.get(slot);
                    if (cited != null) {
                        String image = photos.containsKey(slot) ? " ![赛报照片·" + cited.row().name() + "](" + photos.get(slot) + ")" : "";
                        entries.add("- " + cited.row().line() + " 〔" + cited.source() + "〕" + image);
                    } else if (division == Division.OVERALL && !covered(shown, group).contains(place)) gaps.add(place.label);
                }
            }
            if (!entries.isEmpty()) {
                lines.add("**" + group + distance + "**\n\n" + String.join("\n", entries));
            }
            if (request.topThree() && !gaps.isEmpty()) missing.add(group + "组" + String.join("、", gaps));
        }
        if (!excerpts.isEmpty()) lines.add("报道原文\n\n" + String.join("\n", excerpts));
        if (!missing.isEmpty()) lines.add("仍待核实的名次包括" + String.join("，以及", missing) + "。");
        var references = new ArrayList<String>();
        for (var source : sources.values()) references.add("〔" + (references.size() + 1) + "〕" + source.citation());
        lines.add("来源 " + String.join("、", references));
        int extra = Math.min(other.size(), MAX_SOURCES - sources.size());
        if (extra > 0) lines.add("相关报道 " + other.values().stream().limit(extra).collect(Collectors.joining("、")));
        String heading = scope + (request.topThree() ? "前三名" : "成绩") + "（公开报道，完整官方榜单待核实）";
        String summary = "筛选 " + candidates + " 篇资料，列出 " + (sources.size() + extra) + " 个来源。";
        return new Answer(heading + "\n\n" + String.join("\n\n", lines) + "\n\n" + summary, PARTIAL);
    }

    private static Map<Slot, String> photos(List<Source> sources, Map<Slot, CitedRow> selected,
                                           Budget budget, RaceReportAudit audit) {
        if (budget.client() == null) return Map.of();
        for (int i = 0; i < sources.size(); i++) {
            var article = sources.get(i).url();
            if (!RaceReportPhotos.supported(article)) continue;
            var runners = new LinkedHashMap<Slot, String>();
            for (var cited : selected.values()) {
                if (cited.source() == i + 1 && cited.row().slot().division() == Division.OVERALL) {
                    runners.put(cited.row().slot(), cited.row().name());
                }
            }
            if (runners.isEmpty()) continue;
            var images = budget.client().photos(article, Set.copyOf(runners.values()), budget.remaining(1500), audit);
            var photos = new LinkedHashMap<Slot, String>();
            runners.forEach((slot, name) -> {
                if (images.containsKey(name) && java.util.Collections.frequency(runners.values(), name) == 1) {
                    photos.put(slot, images.get(name));
                }
            });
            audit.photos = photos.size();
            return photos;
        }
        return Map.of();
    }

    private static Set<Place> covered(List<Quote> quotes, String group) {
        return quotes.stream().filter(q -> group.equals(q.group())).flatMap(q -> q.places().stream()).collect(Collectors.toSet());
    }

    private static String cleanHeadings(String body) {
        // Some reports headline both standings together, then explicitly introduce the overall race.
        return body.replaceAll("#[^#。!?]{0,48}国内[^#。!?]{0,16}?\\s+(?=(?:男子|女子)全场)", "")
                .replaceAll("\\[\\.\\.\\.](?=\\s*(?:男子|女子))", "。");
    }

    private static Report results(Passage passage, Request request, RaceReportAudit audit,
                                  RaceReportExtraction extraction, int index) {
        Decision reason = NO_PLACING;
        var quotes = new ArrayList<Quote>();
        var rows = new ArrayList<Row>();
        Division section = Division.OVERALL;
        String heading = "";
        Row previous = null;
        for (String part : passage.body().split("[。!?]|;(?=\\s*(?:男子|女子))")) {
            String sentence = heading + part.strip();
            heading = "";
            var last = previous;
            previous = null;
            // Never parse an ambiguous subdivision as the overall podium.
            var division = DIVISION.matcher(sentence);
            if (division.find()) {
                var marker = SECTION.matcher(sentence);
                if (!marker.find() || marker.start() != division.start()) {
                    reason = UNSUPPORTED_DIVISION;
                    break;
                }
                section = marker.group().equals("国际组") ? Division.INTERNATIONAL : Division.DOMESTIC;
                last = null;
                if (EXCLUDE.matcher(sentence).find()) continue;
                // A qualifier can precede the group or be part of the rank after the finish time.
                String prefix = sentence.substring(0, marker.start());
                if (TIME.matcher(prefix).find() && prefix.matches(".*(?:获得|夺得|获|摘得)$")) {
                    sentence = prefix + sentence.substring(marker.end());
                } else if (prefix.matches("(?:男子|女子)组?")) {
                    sentence = prefix + sentence.substring(marker.end());
                } else {
                    sentence = sentence.substring(marker.end()).strip();
                }
                if (DIVISION.matcher(sentence).find()) continue;
            }
            if (sentence.isBlank() || sentence.length() > 320) continue;
            if (EXCLUDE.matcher(sentence).find() || sentence.matches(".*(?:并非|未获|未夺|不曾|无缘|否认|没能|曾夺|往年|能否|疑似).*")) {
                reason = UNSAFE_CONTEXT;
                continue;
            }
            if (sentence.matches(".*(?:闺蜜组|亲子组|混合组|团队组|接力组|双人组|情侣组|欢乐跑|[0-9]+公里组).*")) {
                reason = UNSUPPORTED_DIVISION;
                break;
            }
            boolean inherited = !GROUP.matcher(sentence).find();
            if (inherited && !passage.womenOnly()) {
                if (TIME.matcher(sentence).find()) reason = GROUP_MISSING;
                continue;
            }
            if (!TIME.matcher(sentence.replace(" ", "")).find()) {
                if (sentence.matches("(?:男子|女子)组?的?前三名.{0,18}")) heading = sentence + "。";
                continue;
            }
            var parsed = RacePlacings.parse(inherited ? "女子组" + sentence : sentence, section, last);
            if (!parsed.isEmpty()) previous = parsed.getLast();
            parsed.stream().filter(row -> request.includes(row.slot().group())).forEach(rows::add);
            if (section != Division.OVERALL || sentence.length() > 200) continue;
            String group = inherited ? "女子" : sentence.contains("男子") == sentence.contains("女子") ? "男女"
                    : sentence.contains("男子") ? "男子" : "女子";
            if (!request.includes(group)) {
                reason = GROUP_MISMATCH;
                continue;
            }
            if (parsed.isEmpty() && !group.equals("男女")) extraction.offer(index, group, sentence);
            // Keep the original wording only for ranks we could not bind to a runner and time.
            var remaining = EnumSet.noneOf(Place.class);
            for (var place : Place.values()) {
                if (place.pattern.matcher(sentence).find()) remaining.add(place);
            }
            parsed.forEach(row -> remaining.remove(row.slot().place()));
            if (!remaining.isEmpty() && quotes.size() < 6) quotes.add(new Quote(group, sentence, remaining));
        }
        audit.decide(passage.source(), reason);
        return new Report(passage.source(), quotes, rows);
    }

    private static final String PEOPLE = "([0-9]{1,3},[0-9]{3}|[0-9]{1,6})(?:人|名(?:选手|跑者))";
    private static final String SUB3 = "[“‘\"]?破[三3][”’\"]?";
    private static final Pattern COUNT = Pattern.compile(
            "(?:^|(?<![0-9])[,、:]|全场|本届赛事|本届比赛|全马|马拉松赛?)(?:共有|共计|总计|共|有)?"
                    + "(?:" + PEOPLE + "(?:成功)?" + SUB3 + "(?!服|率|奖)|" + SUB3 + "(?:总)?人数(?:为|达到|达|是|:)?"
                    + PEOPLE + ")(?=$|[,、!]|创)");
    private static final Pattern EXCLUDE_COUNT = Pattern.compile(
            "目标|计划|预期|可能|预计|力争|有望|去年|往年|历届|其中|分组|男女|男子|女子|选手中|跑者中|增加|减少|同比"
                    + "|累计|截至|约|超过|不足|近[0-9]|[?]|如果|假设|是否|否认|并非|谣言|不实|尚未|未有|未达|至少|至多|跑团|战队|俱乐部");

    private static final Pattern ESTIMATE = Pattern.compile(
            "估算|推算|估计|估测|推测|猜测|倒推|推断|粗算|不完全统计|网传|据传|非官方统计|排名.{0,10}(?:得出|推|算)");

    static String noCount(String scope) {
        return scope + "暂时没有可核实的破三人数。";
    }

    private static Answer counts(String scope, List<Passage> passages, RaceReportAudit audit) {
        var counts = new LinkedHashMap<Integer, Set<String>>();
        for (var item : passages) {
            audit.decide(item.source(), NO_COUNT);
            String title = normalize(item.source().title().split("[|｜]", 2)[0]);
            if (ESTIMATE.matcher(title + " " + item.body()).find()) continue;
            if (DIVISION.matcher(title).find() || EXCLUDE_COUNT.matcher(title).find() || EXCLUDE.matcher(title).find()) continue;
            for (String sentence : item.body().split("[。;!]")) {
                String text = sentence.replace(" ", "");
                if (DIVISION.matcher(text).find()) break;
                if (EXCLUDE.matcher(text).find() || EXCLUDE_COUNT.matcher(text).find()) continue;
                var matcher = COUNT.matcher(text);
                while (matcher.find()) {
                    String value = matcher.group(1) == null ? matcher.group(2) : matcher.group(1);
                    int number = Integer.parseInt(value.replace(",", ""));
                    if (number <= 150_000) counts.computeIfAbsent(number, ignored -> new LinkedHashSet<>()).add(item.source().citation());
                }
            }
        }
        var citations = counts.values().stream().flatMap(Set::stream).toList();
        for (var item : passages) {
            int index = citations.indexOf(item.source().citation());
            if (index >= 0) audit.decide(item.source(), counts.size() > 1 ? COUNT_CONFLICT : index < 3 ? ACCEPTED : SOURCE_LIMIT);
        }
        if (counts.size() != 1) return new Answer(noCount(scope), NO_EVIDENCE);
        var count = counts.entrySet().iterator().next();
        return new Answer(scope + " 公开报道的破三人数为 **" + count.getKey() + " 人**。"
                + "计时口径和三小时边界尚未核实，未纳入本站按净成绩严格小于 3 小时统计的榜单。"
                + "\n\n来源 " + count.getValue().stream().limit(3).collect(Collectors.joining("、")), PARTIAL);
    }

    private static Decision mismatch(Query query, String context) {
        // Only remove dated biographical attributes, never an earlier performance or edition.
        context = PUBLICATION.matcher(context).replaceAll(" ")
                .replaceAll("(?:19|20)[0-9]{2}年(?:创办|创立|出生|转型(?:为)?职业(?:马拉松)?(?:选手|运动员))", " ");
        String text = canonical(context);
        String event = canonical(query.subject());
        var aliases = new LinkedHashSet<String>();
        aliases.add(event);
        query.aliases().stream().map(RaceReport::canonical).filter(name -> !name.isBlank()).forEach(aliases::add);
        // Unknown distance may be resolved only by the named event, never a stray half-marathon mention.
        if (query.project() == null && event.endsWith("马拉松") && !query.report().subThree()) {
            aliases.add(event.substring(0, event.length() - 3) + "半马");
        }
        if (text.contains("半马") && (text.contains("全马") || "全马".equals(query.project())
                || query.project() == null && aliases.stream().noneMatch(name -> name.endsWith("半马") && text.contains(name)))) {
            return DISTANCE_MISMATCH;
        }
        if ("半马".equals(query.project()) && !text.contains("半马")) return DISTANCE_MISMATCH;
        if (aliases.stream().noneMatch(text::contains)) return EVENT_MISMATCH;
        if (query.project() == null && text.contains("半马") && event.endsWith("马拉松") && text.contains(event)) {
            return AMBIGUOUS_DISTANCE;
        }
        String rest = text;
        for (String name : aliases.stream().sorted(Comparator.comparingInt(String::length).reversed()).toList()) {
            rest = rest.replace(name, "");
        }
        if (event.matches("[\\p{IsHan}]{4,8}(?:半马|全马)")) rest = rest.replace(event.substring(2), "");
        rest = rest.replace("公里全马", "").replace("公里半马", "").replace("这场马拉松", "");
        if (rest.matches(".*[\\p{IsHan}]{2,8}(?:半马|全马|马拉松).*")) return MULTIPLE_EVENTS;
        if (!YEAR.matcher(context).find()) return YEAR_MISSING;
        if (YEAR.matcher(context).results().anyMatch(m -> !m.group().equals(String.valueOf(query.year())))) return YEAR_CONFLICT;
        if (query.from() == null) return null;
        var dates = CALENDAR_DAY.matcher(text).results().map(m -> m.group()).toList();
        if (dates.isEmpty()) return DAY_MISSING;
        return dates.stream().allMatch(value ->
                AthleteResultRouter.raceDay(value, query.from()).filter(query.from()::equals).isPresent()) ? null : DAY_CONFLICT;
    }

    private static String canonical(String text) {
        return text.replace("半程马拉松", "半马").replace("全程马拉松", "全马").replace(" ", "");
    }
}
