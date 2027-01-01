package cn.watsonzhu.runagent.marathon;

import java.math.BigDecimal;
import java.net.URI;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static cn.watsonzhu.runagent.marathon.MarathonChat.EvidenceOutcome.*;

final class MarathonUpdates {
    static final List<String> PUBLIC_RUNNERS = List.of("张水华", "大正", "管油胜", "贾俄仁加", "何杰");
    static final ZoneId CHINA = ZoneId.of("Asia/Shanghai");
    static final String WORLD_ATHLETICS = "worldathletics.org";
    static final String EVENT_NAME = "[\\p{IsHan}·]{2,24}(?:马拉松|半马|全马)";
    private static final int MAX_CACHE_ENTRIES = 256;
    private static final Duration POSITIVE_TTL = Duration.ofMinutes(30);
    private static final Duration NEGATIVE_TTL = Duration.ofMinutes(5);
    private static final Pattern EDITION = Pattern.compile("(?<![0-9])(?<![0-9][.,])(?:19|20|21|22)\\d{2}(?![0-9人名个]|[.,][0-9])");
    private static final Pattern NAMED_RACE = Pattern.compile(EVENT_NAME
            + "|\\b(?!(?:The|Full|Half|Wheelchair|Women|Men)\\b)[A-Z][a-z]+(?: [A-Z][a-z]+){0,3} Marathon\\b");
    private static final Pattern GENERIC_PROJECT = Pattern.compile("(?<![\\p{IsHan}·])(?:全程|半程|竞速轮椅)马拉松");
    private static final Pattern PLAN_SENTENCE = Pattern.compile("[。；;！？!?]");
    private static final Pattern REPORT_LINE = Pattern.compile(
            "(?:^|(?<=[\\s。!?]))([0-9]{1,2})月([0-9]{1,2})日,\\s*[\\p{IsHan}]{0,12}([0-9]{4})年?\\s*("
                    + EVENT_NAME + ")(?:赛场上|赛上|比赛中|赛中)?,[^。;!?]{1,185}(?:[;。]冠军由[^。;!?]{1,65})?(?=[。;!]|$)");
    private static final Pattern NAME = Pattern.compile("[\\p{L}][\\p{L}.'’· -]{1,79}");
    private static final String COUNT_QUALIFIER = "超(?:过)?|约|近|逾|more than|over|about|around|nearly";
    private static final String COUNT_NUMERAL = "(?:[0-9]{1,3}(?:,[0-9]{3}){1,2}|[0-9]{1,9})(?:\\.[0-9]{1,4})?";
    private static final String COUNT = "(?:(?:" + COUNT_QUALIFIER + ")\\s*)?" + COUNT_NUMERAL + "\\s*万?";
    private static final Pattern COUNT_PARTS = Pattern.compile(
            "(?:(" + COUNT_QUALIFIER + ")\\s*)?(" + COUNT_NUMERAL + ")\\s*(万)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern PUBLISHED_COUNT = Pattern.compile("(?<![0-9.,])(" + COUNT + ")"
            + "\\s*(?:[人名个]|runners?\\b|applicants?\\b|entries\\b|participants?\\b|places?\\b|registrations?\\b)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CAPACITY_CHANGE = Pattern.compile(
            "((?:赛事|参赛|竞赛|项目)?规模|名额)\\s*(?:也\\s*)?(?:由|从)\\s*"
                    + "(?:(?:往届|上届|去年|[12][0-9]{3}年)的?\\s*)?" + COUNT_NUMERAL + "\\s*万?\\s*[人名个]\\s*"
                    + "(?:提升|扩大|扩容|增加|提高|调整|减少|缩减|扩|增|降)(?:至|到|为)\\s*");
    private static final Pattern FORECAST = Pattern.compile("预计|预期|预计将|有望|计划|将有|expected|will|forecast",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NO_PARTICIPATION = Pattern.compile(
            "退赛|退出|缺席|未确认|不参加|不会参赛|无缘|未参赛|无意参赛|是否(?:参赛|出战)|尚未确定"
                    + "|传闻|谣传|拟邀请|可能参赛|有望参赛|或将(?:参加|参赛|出战)|待定");
    private static final Pattern EVENT_NOTICE = Pattern.compile("组委会(?:发布|公告|提醒|宣布|决定|通知)|赛事公告|官方公告|组委会研究决定");
    private static final String CLOCK_TIME = "(?:[01]?[0-9]|2[0-3]):[0-5][0-9]";
    private static final Pattern NOTICE_TIME = Pattern.compile(CLOCK_TIME);
    private static final Pattern CHANGED_START = Pattern.compile("(?:(?:起跑|发枪|开跑)时间.{0,12}(?:由|从|原定)"
            + ".{0,6}" + CLOCK_TIME + ".{0,8}(?:调整至|提前至|更改为|改为|推迟至)" + CLOCK_TIME
            + "|原定" + CLOCK_TIME + "的(?:起跑|发枪|开跑)时间(?:调整至|提前至|更改为|改为|推迟至)" + CLOCK_TIME + ")");
    private static final Pattern LINEUP_EXCLUSION = Pattern.compile(
            "嘉宾|助阵|鸣枪嘉宾|退赛|缺阵|去年|上届|往届|guest|ambassador|withdraw|last year|previous edition|will not|won't|rumou?r",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LINEUP_SENTENCE = Pattern.compile("[。！？!?；;]|(?<=\\p{Ll})\\.(?=\\s|$)");
    private static final Pattern TERMS = Pattern.compile("[\\p{P}\\p{Z}\\s]+");
    private static final Pattern METRIC_CLAUSE = Pattern.compile("[。；;！？!?、]|,(?![0-9]{3}(?:[,人名个万\\s。；;！？!?]|$))");
    private static final Pattern MARATHON = Pattern.compile("全程|全马|full marathon", Pattern.CASE_INSENSITIVE);
    private static final Pattern HALF = Pattern.compile("半程|半马|half marathon", Pattern.CASE_INSENSITIVE);
    private static final Pattern PERCENT = Pattern.compile("(?<![0-9.])[0-9]{1,3}(?:\\.[0-9]{1,4})?\\s*%");
    private static final Pattern FINISH_TIME = Pattern.compile("[0-9]{1,2}:[0-5][0-9]:[0-5][0-9]");
    private static final Pattern RESULT_DATE = Pattern.compile(
            "(?<![0-9])(?:[0-9]{4}[-/][0-9]{1,2}[-/][0-9]{1,2}|[0-9]{1,2}\\s*月\\s*[0-9]{1,2}\\s*[日号])(?![0-9])");
    private static final Pattern UNCONFIRMED_RESULT = Pattern.compile(
            "未能|无缘|未获|没有|未夺|没能|争夺|冲击|力争|有望|目标|预计|将获|将夺|曾获|曾夺|此前|去年|上届");
    private static final String GROUP = "(?:女子|男子)(?:组)?";
    private static final String DISTANCE = "(?:(?:全程|半程)马拉松|半马|全马)";
    private static final Pattern RESULT_PROJECT = Pattern.compile(GROUP + "\\s*" + DISTANCE + "|" + DISTANCE + "\\s*" + GROUP);
    private static final Pattern SHORT_RACE_RESULT = Pattern.compile("(?:十|五|10|5)\\s*(?:公里|千米|[kK](?:[mM])?)\\s*(?:组|项目|赛|冠军|亚军|季军)");
    private static final String RANK_VERB = "(?:夺得|拿下|获得|拿到|摘得|摘下|斩获|取得|赢得|获|排名|位列|名列|排在|获评|荣膺|成为)(?:了)?";
    private static final String RANK_CATEGORY = "(?:" + RESULT_PROJECT.pattern() + "|" + GROUP + "|" + DISTANCE + ")?"
            + "\\s*(?:总榜|中国籍(?:组|分榜)?|国内(?:组|分榜)?)?\\s*";
    private static final String RESULT_TIME_TEXT = "(?:[0-9]{1,2}:[0-5][0-9]:[0-5][0-9]|[0-9]{1,2}\\s*(?:小?时)"
            + "\\s*[0-9]{1,2}\\s*分\\s*[0-9]{1,2}\\s*秒)",
            TIMING_LABEL = "(?:枪声(?:成绩|时间|计时|用时)|净(?:成绩|时间|计时|用时)|芯片(?:成绩|计时|用时)|成绩|用时)";
    private static final Logger LOG = LoggerFactory.getLogger(MarathonUpdates.class);

    private final Clock clock;
    private final int visitorLimit;
    private final int ownerLimit;
    private final Function<Query, Lookup> lookup;
    private final MarathonFactStore store;
    private final MarathonUpdatesClient reportClient;
    private final Map<Query, Cached> cache = new LinkedHashMap<>();
    private LocalDate budgetDay;
    private int visitorRequests;
    private int ownerRequests;
    private boolean inFlight;

    MarathonUpdates(Clock clock, int visitorLimit, int ownerLimit, Function<Query, Lookup> lookup) {
        this(clock, visitorLimit, ownerLimit, lookup, null);
    }

    MarathonUpdates(Clock clock, int visitorLimit, int ownerLimit, Function<Query, Lookup> lookup,
                    MarathonFactStore store) {
        this(clock, visitorLimit, ownerLimit, lookup, store, null);
    }

    MarathonUpdates(Clock clock, int visitorLimit, int ownerLimit, Function<Query, Lookup> lookup,
                    MarathonFactStore store, MarathonUpdatesClient reportClient) {
        this.reportClient = reportClient;
        if (visitorLimit < 1 || ownerLimit < 1) throw new IllegalArgumentException("Invalid marathon updates quota");
        this.clock = clock;
        this.visitorLimit = visitorLimit;
        this.ownerLimit = ownerLimit;
        this.lookup = lookup;
        this.store = store;
    }

    Clock clock() { return clock; }

    /** Share only the lookup and validated fact store. Negative results and admission stay off the chat path. */
    MarathonUpdates forDailyReports() {
        return new MarathonUpdates(clock, PUBLIC_RUNNERS.size(), 1, lookup, store);
    }

    String answer(Query query, boolean owner) {
        return answerWithEvidence(query, owner, null).content();
    }

    Answer answerWithEvidence(Query query, boolean owner, String requestId) {
        return answerWithEvidence(query, owner, requestId, false);
    }

    Answer answerWithEvidence(Query query, boolean owner, String requestId, boolean retryMiss) {
        return answerWithEvidence(query, owner, requestId, retryMiss, () -> true, System.nanoTime() + Duration.ofSeconds(20).toNanos());
    }

    Answer answerWithEvidence(Query query, boolean owner, String requestId, boolean retryMiss,
                              BooleanSupplier active, long deadline) {
        LocalDate today = LocalDate.now(clock.withZone(CHINA));
        // 持久化的是候选事实。读取后仍按当前查询重新核验来源和届次，只有缺少的事实才需要补查。
        List<Supported> local = store == null || !query.persistFacts() ? List.of() : select(query, store.read(query), today);
        Set<Fact> missing = query.missing(local);
        if (!local.isEmpty() && missing.isEmpty()) {
            if (requestId != null) LOG.info("marathon_updates kind={} status=STORED requestId={}", query.kind(), requestId);
            return new Answer(render(query, local), SOURCED);
        }

        Admission admission = admit(query, owner, requestId, retryMiss);
        if (admission != null) {
            return admission.cached() || local.isEmpty() ? admission.answer()
                    : new Answer(render(query, local) + "\n\n" + admission.answer().content(), PARTIAL);
        }

        long started = System.nanoTime();
        try {
            Query search = missing.isEmpty() ? query : query.withRequested(missing);
            var result = lookup.apply(search);
            if (query.kind() == Kind.CALENDAR || query.kind() == Kind.RACE_REPORT) {
                Answer answer = query.kind() == Kind.CALENDAR ? CalendarDiscovery.answer(query, result.sources(), today)
                        : RaceReport.answer(query, result.sources(), today, new RaceReportAudit(requestId),
                                new RaceReport.Budget(reportClient, active, deadline));
                boolean found = answer.outcome() == SOURCED;
                remember(query, answer, found ? POSITIVE_TTL : NEGATIVE_TTL);
                logOutcome(query, answer.outcome().name(), requestId, started);
                return answer;
            }
            var fetched = select(query, result, today);
            if (store != null && query.persistFacts() && !fetched.isEmpty()) store.remember(query, fetched);
            var evidence = Stream.concat(local.stream(), fetched.stream()).distinct()
                    .sorted(Comparator.comparing(Supported::official).reversed()).toList();
            String outcome = evidence.isEmpty() ? "NO_EVIDENCE" : "SOURCED";
            Answer answer = evidence.isEmpty() ? new Answer(noEvidence(query, today), NO_EVIDENCE)
                    : new Answer(render(query, evidence), query.missing(evidence).isEmpty() ? SOURCED : PARTIAL);
            remember(query, answer, evidence.isEmpty() ? NEGATIVE_TTL : POSITIVE_TTL);
            logOutcome(query, outcome, requestId, started);
            return answer;
        } catch (RuntimeException failure) {
            logOutcome(query, "UNAVAILABLE", requestId, started);
            String unavailable = query.kind() == Kind.RACE_REPORT
                    ? query.scope() + "公开赛报检索暂时不可用，暂时无法核实" + (query.report().subThree() ? "破三人数。" : "完整排名。")
                    : "赛事动态查询暂时不可用，请稍后再试。";
            return local.isEmpty() ? new Answer(unavailable, DEGRADED)
                    : new Answer(render(query, local) + "\n\n" + unavailable, PARTIAL);
        } finally {
            release();
        }
    }

    private static String noEvidence(Query query, LocalDate today) {
        if (query.kind() == Kind.ATHLETE_RESULT && !query.requested().isEmpty()) {
            return "未查到可核验的" + query.scope() + "公开"
                    + query.requested().stream().sorted().map(fact -> fact.label).collect(Collectors.joining("或")) + "。"
                    + (query.requested().contains(Fact.RANK) ? "目前无法确认是否夺冠。" : "");
        }
        return "截至 " + today + "，未查到可核对的" + query.scope() + query.kind.label + "公开资料。";
    }

    private synchronized Admission admit(Query query, boolean owner, String requestId, boolean retryMiss) {
        Instant now = clock.instant();
        cache.values().removeIf(entry -> !now.isBefore(entry.expires()));
        Cached cached = cache.get(query);
        if (cached != null && !(retryMiss && cached.answer().outcome() == NO_EVIDENCE)) {
            LOG.info("marathon_updates kind={} status=CACHE_HIT requestId={} reportFocus={}", query.kind(), requestId,
                    query.report() == null ? null : query.report().focus());
            return new Admission(cached.answer(), true);
        }

        LocalDate today = now.atZone(CHINA).toLocalDate();
        if (!today.equals(budgetDay)) {
            budgetDay = today;
            visitorRequests = 0;
            ownerRequests = 0;
        }
        if (owner ? ownerRequests >= ownerLimit : visitorRequests >= visitorLimit) {
            LOG.info("marathon_updates kind={} status=QUOTA requestId={}", query.kind(), requestId);
            return new Admission(new Answer(owner ? "今天的站主赛事动态查询额度已用完。" : "今天的赛事动态访客查询额度已用完。", DEGRADED), false);
        }
        if (inFlight) {
            LOG.info("marathon_updates kind={} status=BUSY requestId={}", query.kind(), requestId);
            return new Admission(new Answer("赛事动态正在查询，请稍后再试。", DEGRADED), false);
        }
        if (owner) ownerRequests++;
        else visitorRequests++;
        inFlight = true;
        return null;
    }

    private synchronized void remember(Query query, Answer answer, Duration ttl) {
        if (cache.size() >= MAX_CACHE_ENTRIES) cache.remove(cache.keySet().iterator().next());
        cache.put(query, new Cached(answer, clock.instant().plus(ttl)));
    }

    private synchronized void release() {
        inFlight = false;
    }

    // A model can shorten a report's quote and lose the date. Recover only explicit podium
    // statements from dated reports. They still pass the same source, scope and conflict checks.
    static List<Finding> reportedPlacings(Query query, List<Source> sources) {
        if (query.kind() != Kind.ATHLETE_RESULT || !query.requested().contains(Fact.RANK)
                || !query.from().equals(query.to())) return List.of();
        var day = query.from();
        var candidates = new ArrayList<Finding>();
        for (int i = 0; i < sources.size(); i++) {
            var source = sources.get(i);
            if (source == null) continue;
            var match = REPORT_LINE.matcher(normalize(source.text()));
            while (match.find()) {
                if (Integer.parseInt(match.group(1)) != day.getMonthValue()
                        || Integer.parseInt(match.group(2)) != day.getDayOfMonth()
                        || Integer.parseInt(match.group(3)) != day.getYear()) continue;
                String quote = match.group().strip();
                String race = match.group(4);
                String statement = quote.split(";", 2)[0];
                if (!statement.contains(query.subject()) || !RESULT_PROJECT.matcher(statement).find()
                        || project(statement) == null) continue;
                for (String rank : List.of("1", "2", "3")) {
                    if (supportsRank(query.subject(), race, statement, rank)) {
                        candidates.add(new Finding(i, Fact.RANK, rank, race, day, quote));
                    }
                }
            }
        }
        return candidates;
    }

    private static List<Supported> select(Query query, Lookup lookup, LocalDate today) {
        var accepted = new ArrayList<Supported>();
        if (query.kind() == Kind.LINEUP) {
            for (var source : lookup.sources()) {
                if (source == null || source.url() == null || MarathonUpdatesClient.sourceUrl(source.url().toASCIIString()) == null
                        || source.publishedAt() != null && source.publishedAt().isAfter(today)) continue;
                for (var entry : MarathonEntryList.read(query, source)) {
                    var finding = new Finding(0, Fact.CONFIRMED, entry.name(), null, null, entry.quote());
                    accepted.add(new Supported(finding, source, true, null, entry));
                }
            }
        }
        var findings = new ArrayList<>(lookup.findings().stream().limit(24).toList());
        findings.addAll(reportedPlacings(query, lookup.sources()));
        if (query.kind() == Kind.BRIEFING) {
            for (int i = 0; i < lookup.sources().size(); i++) {
                for (String sentence : startChanges(lookup.sources().get(i))) {
                    findings.add(new Finding(i, Fact.RACE_NOTICE, null, null, null, sentence));
                }
            }
        }
        for (Finding finding : findings) {
            if (finding == null || finding.fact() == null || finding.fact().kind != query.kind()
                    || finding.source() < 0 || finding.source() >= lookup.sources().size()) continue;
            if (query.kind() == Kind.ATHLETE_RESULT && !query.requested().isEmpty()
                    && !query.requested().contains(finding.fact())) continue;
            Source source = lookup.sources().get(finding.source());
            if (source == null || source.url() == null
                    || MarathonUpdatesClient.sourceUrl(source.url().toASCIIString()) == null
                    || source.publishedAt() != null && source.publishedAt().isAfter(today)) continue;
            String quote = normalize(finding.quote());
            if (quote.length() < 4 || quote.length() > 300 || !normalize(source.text()).contains(quote)) continue;
            String scopedEvidence = query.kind() == Kind.ATHLETE_RESULT
                    ? resultStatement(query, source, finding, quote) : supports(query, source, finding, quote) ? quote : null;
            if (scopedEvidence == null) continue;
            accepted.add(new Supported(finding, source, source.official(query.officialHosts()), project(scopedEvidence)));
        }
        if (query.kind() == Kind.ATHLETE && !accepted.isEmpty()) {
            LocalDate first = accepted.stream().map(item -> item.finding().date()).min(LocalDate::compareTo).orElseThrow();
            accepted.removeIf(item -> !first.equals(item.finding().date()));
        }
        return accepted.stream().distinct().sorted(Comparator.comparing(Supported::official).reversed()).toList();
    }

    static List<String> startChanges(Source source) {
        if (source == null || source.publishedAt() == null) return List.of();
        return PLAN_SENTENCE.splitAsStream(normalize(source.text())).map(String::strip)
                .filter(line -> line.length() <= 180 && EVENT_NOTICE.matcher(line).find() && CHANGED_START.matcher(line).find())
                .filter(line -> !line.matches(".*(?:传闻|拟将|或将|可能|如需|尚未|去年|上届).*"))
                .limit(2).toList();
    }

    private static boolean supports(Query query, Source source, Finding finding, String quote) {
        if (query.kind() == Kind.BRIEFING) {
            LocalDate published = source.publishedAt();
            if (published == null || published.isBefore(query.to().minusDays(7)) || published.isAfter(query.to())
                    || !sameEdition(source.title(), quote, query.year()) || !bindsRace(query, source.title(), quote, quote)
                    || !sourceSentence(source, quote).equals(quote.replaceFirst("[。！？!?；;.]$", ""))
                    || !source.official(query.officialHosts()) && !EVENT_NOTICE.matcher(source.title() + " " + quote).find()) return false;
            return finding.fact().marker.matcher(quote).find() && quote.length() <= 180
                    && !quote.matches(".*[<>\\[\\]#`|].*") && !quote.contains("://");
        }
        if (query.kind() == Kind.LINEUP) return supportsLineup(query, source, finding, quote);
        if (query.kind() == Kind.ATHLETE) return supportsPlan(query, source, finding, quote);
        if (query.kind() == Kind.SCHEDULE) return supportsSchedule(query, source, finding, quote);
        if (finding.fact() == Fact.LOTTERY_RATE) return supportsLottery(query, source, finding, quote);
        if (finding.fact() == Fact.COURSE_NOTE) {
            return source.official(query.officialHosts()) && source.publishedAt() != null
                    && sameEdition(source.title(), quote, query.year()) && bindsRace(query, source.title(), quote, quote)
                    && (query.project() == null || query.project().equals(project(quote)))
                    && !quote.contains("://") && !quote.contains("[") && !quote.contains("<")
                    && Fact.COURSE_NOTE.marker.matcher(quote).find();
        }
        String statement = finding.fact() == Fact.CAPACITY
                ? CAPACITY_CHANGE.matcher(quote).replaceAll("$1为") : quote;
        if (!sameEdition(source.title(), statement, query.year())) return false;
        String project = project(statement);
        if (query.project() != null && !query.project().equals(project)) return false;
        String value = normalize(finding.value());
        return METRIC_CLAUSE.splitAsStream(statement)
                .filter(clause -> bindsRace(query, source.title(), statement, clause))
                .anyMatch(clause -> supportsCount(finding.fact(), value, clause));
    }

    static boolean lineupTitleMatches(Query query, Source source) {
        if (!bindsRace(query, source.title(), "", "")) return false;
        if (hasEdition(source.title())) return sameEdition(source.title(), "", query.year());
        return lineupYearMatches(query, source);
    }

    private static boolean lineupYearMatches(Query query, Source source) {
        var pathYears = EDITION.matcher(source.url().getPath()).results().map(match -> match.group()).distinct().toList();
        if (!pathYears.isEmpty()) return pathYears.equals(List.of(Integer.toString(query.year())));
        return source.publishedAt() != null && source.publishedAt().getYear() == query.year();
    }

    private static boolean supportsLineup(Query query, Source source, Finding finding, String quote) {
        String name = normalize(finding.value());
        if (!NAME.matcher(name).matches() || LINEUP_SENTENCE.splitAsStream(quote)
                .noneMatch(sentence -> sentence.contains(name) && finding.fact().marker.matcher(sentence).find())
                || query.project() != null && !query.project().equals(project(quote))
                || !bindsRace(query, source.title(), quote, quote)) return false;
        // Check the source sentence on both sides of the extracted quote: a model can omit “去年” or “嘉宾”.
        String sentence = sourceSentence(source, quote);
        if (LINEUP_EXCLUSION.matcher(sentence).find() || NO_PARTICIPATION.matcher(sentence).find()) return false;
        if (hasEdition(source.title()) && !sameEdition(source.title(), "", query.year())) return false;
        if (sameEdition(source.title(), sentence, query.year())) return true;
        if (hasEdition(sentence) || hasEdition(source.title())) return false;
        return lineupYearMatches(query, source);
    }

    private static String sourceSentence(Source source, String quote) {
        String text = normalize(source.text());
        int start = text.indexOf(quote);
        int end = start + quote.length();
        int left = 0;
        var boundaries = LINEUP_SENTENCE.matcher(text);
        while (boundaries.find()) {
            if (boundaries.end() <= start) left = boundaries.end();
            if (boundaries.end() >= end) return text.substring(left, boundaries.start()).strip();
        }
        return text.substring(left).strip();
    }

    private static boolean supportsSchedule(Query query, Source source, Finding finding, String quote) {
        if (!source.official(query.officialHosts()) || source.publishedAt() == null
                || !sameEdition(source.title(), quote, query.year())) return false;
        String value = normalize(finding.value());
        Pattern temporal;
        try {
            if (finding.fact() == Fact.START_TIME) {
                LocalTime time = LocalTime.parse(value);
                if (time.getSecond() != 0 || time.getNano() != 0 || value.length() != 5) return false;
                temporal = Pattern.compile("(?<![0-9])0?" + time.getHour() + ":"
                        + String.format(Locale.ROOT, "%02d", time.getMinute()) + "(?![0-9])");
            } else {
                LocalDate date = LocalDate.parse(value);
                if (finding.fact() == Fact.RACE_DATE && date.getYear() != query.year()) return false;
                if (Math.abs(date.getYear() - query.year()) > 1) return false;
                temporal = Pattern.compile(Pattern.quote(date.toString()) + "|(?<![0-9])(?:"
                        + date.getYear() + "年)?0?" + date.getMonthValue() + "月0?" + date.getDayOfMonth() + "[日号]");
            }
        } catch (java.time.DateTimeException invalid) {
            return false;
        }
        return PLAN_SENTENCE.splitAsStream(quote).anyMatch(clause ->
                bindsRace(query, source.title(), quote, clause) && finding.fact().marker.matcher(clause).find()
                        && (!NO_PARTICIPATION.matcher(clause).find() || finding.fact() != Fact.START_TIME)
                        && (query.project() == null || finding.fact() != Fact.START_TIME
                            || query.project().equals(project(clause)))
                        && temporal.matcher(clause).results().count() == 1);
    }

    private static boolean supportsLottery(Query query, Source source, Finding finding, String quote) {
        String value = normalize(finding.value()).replace(" ", "");
        if (!source.official(query.officialHosts()) || source.publishedAt() == null
                || !sameEdition(source.title(), quote, query.year()) || !PERCENT.matcher(value).matches()) return false;
        if (new BigDecimal(value.substring(0, value.length() - 1)).compareTo(BigDecimal.valueOf(100)) > 0) return false;
        return METRIC_CLAUSE.splitAsStream(quote).anyMatch(clause -> {
            if (query.project() != null && !query.project().equals(project(clause))) return false;
            if (!bindsRace(query, source.title(), quote, clause) || FORECAST.matcher(clause).find()
                    || !Fact.LOTTERY_RATE.marker.matcher(clause).find()) return false;
            var percentages = PERCENT.matcher(clause).results().limit(2).toList();
            return percentages.size() == 1 && percentages.getFirst().group().replace(" ", "").equals(value);
        });
    }

    private static String resultStatement(Query query, Source source, Finding finding, String quote) {
        LocalDate resultDate = finding.date();
        String race = normalize(finding.race());
        if (resultDate == null || resultDate.isBefore(query.from()) || resultDate.isAfter(query.to())
                || source.publishedAt() != null && source.publishedAt().isBefore(resultDate)
                || !race.matches(EVENT_NAME) || !matchesRequestedRace(query, race)) return null;
        boolean datedCoverage = source.publishedAt() != null && !hasEdition(source.title()) && !hasEdition(quote)
                && source.publishedAt().getYear() == resultDate.getYear()
                && !source.publishedAt().isAfter(resultDate.plusDays(7));
        if (!datedCoverage && !sameEdition(source.title(), quote, resultDate.getYear())) return null;
        String shortDate = "(?<![0-9])0?" + resultDate.getMonthValue() + "\\s*月\\s*0?"
                + resultDate.getDayOfMonth() + "\\s*[日号]";
        var datePattern = Pattern.compile(shortDate + "|" + Pattern.quote(resultDate.toString())
                + "|" + resultDate.getYear() + "/0?" + resultDate.getMonthValue() + "/0?" + resultDate.getDayOfMonth());
        var statements = PLAN_SENTENCE.splitAsStream(quote).toList();
        if (finding.fact() == Fact.RESULT && query.requested().isEmpty()) {
            String time = normalize(finding.value());
            boolean verified = FINISH_TIME.matcher(time).matches()
                    && (query.project() == null || query.project().equals(project(quote))) && statements.stream().anyMatch(clause ->
                    clause.contains(query.subject()) && clause.contains(race) && datePattern.matcher(clause).find()
                            && Fact.RESULT.marker.matcher(clause).find() && !NO_PARTICIPATION.matcher(clause).find()
                            && FINISH_TIME.matcher(clause).results().map(match -> match.group()).distinct().toList()
                                    .equals(List.of(time)));
            return verified ? quote : null;
        }

        // A race report can establish its event and date in the opening sentence, then list individual results.
        boolean singleRaceDate = onlyRaceDate(quote, datePattern) && !hasOtherRace(quote, race)
                && statements.stream().anyMatch(clause -> clause.contains(race) && datePattern.matcher(clause).find());
        return statements.stream().filter(clause -> !NO_PARTICIPATION.matcher(clause).find()
                && !FORECAST.matcher(clause).find() && !UNCONFIRMED_RESULT.matcher(clause).find()
                && !SHORT_RACE_RESULT.matcher(clause).find()
                && (query.project() == null || query.project().equals(project(clause)))
                && (singleRaceDate || clause.contains(race) && datePattern.matcher(clause).find() && onlyRaceDate(clause, datePattern))
                && !hasOtherRace(clause, race)
                && (finding.fact() == Fact.RANK ? supportsRank(query.subject(), race, clause, normalize(finding.value()))
                        : supportsTimedResult(query.subject(), race, clause, finding))).findFirst().orElse(null);
    }

    private static boolean onlyRaceDate(String text, Pattern datePattern) {
        return RESULT_DATE.matcher(text).results().allMatch(match -> datePattern.matcher(match.group()).matches());
    }

    private static boolean hasOtherRace(String clause, String race) {
        String remaining = RESULT_PROJECT.matcher(clause.replace(race, " ")).replaceAll(" ");
        return NAMED_RACE.matcher(GENERIC_PROJECT.matcher(remaining).replaceAll(" ")).find();
    }

    private static boolean matchesRequestedRace(Query query, String race) {
        return query.race() == null || compact(race).equals(compact(query.race()))
                || query.aliases().stream().anyMatch(alias -> compact(race).equals(compact(alias)));
    }

    private static String resultLead(String athlete, String race) {
        return Pattern.quote(athlete) + "\\s*[,，]?\\s*(?:(?:在|于)\\s*(?:[0-9]{4}\\s*年?\\s*)?"
                + Pattern.quote(race) + "(?:比赛中|赛中|中)?\\s*)?";
    }

    private static boolean supportsRank(String athlete, String race, String statement, String value) {
        if (!value.matches("[1-9][0-9]{0,5}")) return false;
        String named = Pattern.quote(athlete);
        String label = switch (value) {
            case "1" -> "冠军";
            case "2" -> "亚军";
            case "3" -> "季军";
            default -> null;
        };
        String qualifier = "(?:\\((?:具体)?以官方(?:公布)?为准\\))?\\s*";
        String lead = resultLead(athlete, race) + "(?:(?:以|凭借)\\s*(?:" + TIMING_LABEL + "\\s*[:：]?\\s*)?"
                + RESULT_TIME_TEXT + "\\s*" + qualifier + "(?:的?(?:" + TIMING_LABEL + ")\\s*)?" + qualifier + ")?";
        String scope = "(?:" + Pattern.quote(race) + "\\s*)?" + RANK_CATEGORY;
        if (label != null && (Pattern.compile(lead + RANK_VERB + "\\s*" + scope + label).matcher(statement).find()
                || Pattern.compile(label + "\\s*[:：]?\\s*" + named + "(?![\\p{L}·])").matcher(statement).find()
                || value.equals("1") && Pattern.compile(lead + "(?:夺冠|折桂)").matcher(statement).find())) return true;
        String ordinal = switch (value) {
            case "1" -> "(?:1|一)";
            case "2" -> "(?:2|二)";
            case "3" -> "(?:3|三)";
            default -> Pattern.quote(value);
        };
        return Pattern.compile(lead + "(?:" + scope + "第\\s*" + ordinal + "\\s*名|" + RANK_VERB + "\\s*" + scope + "第\\s*" + ordinal
                + "(?![0-9一二三四五六七八九十百千轮场届站]))").matcher(statement).find();
    }

    private static boolean supportsTimedResult(String athlete, String race, String statement, Finding finding) {
        String time = normalize(finding.value());
        if (!FINISH_TIME.matcher(time).matches()) return false;
        String marker = switch (finding.fact()) {
            case GUN_TIME -> "枪声(?:成绩|时间|计时|用时)";
            case NET_TIME -> "(?:净(?:成绩|时间|计时|用时)|芯片(?:成绩|计时|用时))";
            default -> "(?:" + TIMING_LABEL + "|跑出)";
        };
        String[] parts = time.split(":");
        String duration = "(?:" + Pattern.quote(time) + "|0?" + Integer.parseInt(parts[0]) + "\\s*小?时\\s*0?"
                + Integer.parseInt(parts[1]) + "\\s*分\\s*0?" + Integer.parseInt(parts[2]) + "\\s*秒)";
        String prefix = finding.fact() == Fact.RESULT ? "(?:以\\s*(?:" + marker + ")?|" + marker + ")"
                : "(?:以)?\\s*" + marker;
        String gap = "\\s*[:：]?\\s*";
        String directResult = prefix + gap + duration + "(?![0-9])";
        if (finding.fact() == Fact.RESULT) return Pattern.compile(resultLead(athlete, race) + directResult).matcher(statement).find();
        String otherTiming = finding.fact() == Fact.NET_TIME ? "枪声(?:成绩|时间|计时|用时)"
                : "(?:净(?:成绩|时间|计时|用时)|芯片(?:成绩|计时|用时))";
        String continuedResult = "(?:以)?\\s*" + otherTiming + gap + RESULT_TIME_TEXT
                + "\\s*(?:完赛|完成\\s*" + RANK_CATEGORY + ")?\\s*[,，]\\s*" + marker + gap + duration + "(?![0-9])";
        return Pattern.compile(resultLead(athlete, race) + "(?:" + directResult + "|" + continuedResult + ")")
                .matcher(statement).find();
    }

    private static boolean supportsCount(Fact fact, String value, String clause) {
        if (!COUNT_PARTS.matcher(value).matches() || !fact.marker.matcher(clause).find()) return false;
        if (fact == Fact.STARTERS && FORECAST.matcher(clause).find()) return false;
        if ((fact == Fact.APPLICATIONS || fact == Fact.REGISTERED) && Fact.CAPACITY.marker.matcher(clause).find()) {
            return false;
        }
        var quantities = PUBLISHED_COUNT.matcher(clause).results().limit(2).toList();
        return quantities.size() == 1 && comparableCount(quantities.getFirst().group(1)).equals(comparableCount(value));
    }

    private static String comparableCount(String value) {
        var parts = COUNT_PARTS.matcher(value);
        if (!parts.matches()) return value;
        var number = new BigDecimal(parts.group(2).replace(",", ""));
        if (parts.group(3) != null) number = number.movePointRight(4);
        String qualifier = parts.group(1) == null ? "" : parts.group(1).toLowerCase(Locale.ROOT);
        return qualifier + ":" + number.stripTrailingZeros().toPlainString();
    }

    private static boolean supportsPlan(Query query, Source source, Finding finding, String quote) {
        LocalDate date = finding.date();
        String race = normalize(finding.race());
        if (date == null || date.isBefore(query.from()) || date.isAfter(query.to())
                || !race.matches(EVENT_NAME)) return false;
        if (!sameEdition(source.title(), quote, date.getYear())) {
            if (hasEdition(source.title()) || hasEdition(quote)) return false;
            String text = normalize(source.text());
            int start = text.indexOf(quote);
            String context = text.substring(Math.max(0, start - 350), Math.min(text.length(), start + quote.length() + 250));
            boolean dated = source.publishedAt() != null && source.publishedAt().getYear() == date.getYear();
            if (!sameEdition("", context, date.getYear()) && (hasEdition(context) || !dated)) return false;
        }
        String matchingDate = "(?<![0-9])0?" + date.getMonthValue() + "\\s*月\\s*0?"
                + date.getDayOfMonth() + "\\s*[日号]";
        Pattern dateInSentence = Pattern.compile(matchingDate + "|" + Pattern.quote(date.toString()));
        return PLAN_SENTENCE.splitAsStream(quote).anyMatch(sentence -> sentence.contains(query.subject())
                && sentence.contains(race) && dateInSentence.matcher(sentence).find()
                && Fact.PLAN.marker.matcher(sentence).results().limit(2).count() == 1
                && !NO_PARTICIPATION.matcher(sentence).find());
    }

    private static boolean bindsRace(Query query, String title, String quote, String clause) {
        if (mentionsRace(query, clause)) return !mentionsAnotherRace(query, clause);
        return mentionsRace(query, title) && !mentionsAnotherRace(query, title) && !mentionsAnotherRace(query, quote);
    }

    private static boolean mentionsRace(Query query, String reference) {
        String text = compact(reference);
        if (longNames(query).map(MarathonUpdates::compact).anyMatch(text::contains)) return true;
        return query.aliases().stream().map(MarathonUpdates::compact).filter(alias -> alias.length() == 2)
                .anyMatch(alias -> Pattern.compile("(?<![0-9])" + query.year() + "年?"
                        + Pattern.quote(alias) + "(?!拉松)").matcher(text).find());
    }

    private static boolean mentionsAnotherRace(Query query, String reference) {
        String rest = normalize(reference);
        for (String name : longNames(query).toList()) {
            rest = rest.replaceAll("(?iu)" + Pattern.quote(normalize(name)), " ");
        }
        return NAMED_RACE.matcher(GENERIC_PROJECT.matcher(rest).replaceAll(" ")).find();
    }

    private static Stream<String> longNames(Query query) {
        return Stream.concat(Stream.of(query.subject()), query.aliases().stream().filter(alias -> compact(alias).length() >= 3));
    }

    private static boolean sameEdition(String title, String quote, int year) {
        String expected = Integer.toString(year);
        var years = EDITION.matcher(quote).results().map(match -> match.group()).distinct().toList();
        if (!years.isEmpty()) return years.size() == 1 && years.getFirst().equals(expected);
        if (quote.contains("上届") || quote.contains("去年")) return false;
        var titleYears = EDITION.matcher(normalize(title)).results().map(match -> match.group()).distinct().toList();
        return titleYears.size() == 1 && titleYears.getFirst().equals(expected);
    }

    private static boolean hasEdition(String text) {
        return EDITION.matcher(normalize(text)).find();
    }

    private static String project(String quote) {
        boolean full = MARATHON.matcher(quote).find();
        boolean half = HALF.matcher(quote).find();
        return full == half ? null : full ? "全马" : "半马";
    }

    private static final Pattern WINNER = Pattern.compile("^[;。]\\s*冠军由(?:[^,。;]{1,30}?(?:选手|跑者|运动员|教师|队员))?"
            + "([\\p{IsHan}]{2,4})夺得(?=[,。;\\s]|$)");

    private static String placing(Query query, List<Supported> evidence) {
        var first = evidence.getFirst().finding();
        if (!first.value().equals(normalize(first.value())) || !first.race().equals(normalize(first.race()))) return null;
        if (evidence.stream().anyMatch(item -> !first.date().equals(item.finding().date())
                || !first.race().equals(item.finding().race()) || !first.value().equals(item.finding().value())
                || !java.util.Objects.equals(evidence.getFirst().project(), item.project()))) return null;
        var times = new java.util.LinkedHashSet<String>();
        var winners = new java.util.LinkedHashSet<String>();
        var groups = new java.util.LinkedHashSet<String>();
        var timing = Pattern.compile(resultLead(query.subject(), first.race()) + "(?:以|凭借)\\s*(" + RESULT_TIME_TEXT + ")");
        for (var item : evidence) {
            String quote = normalize(item.finding().quote());
            String statement = resultStatement(query, item.source(), item.finding(), quote);
            if (statement == null || statement.matches(".*(?:国内|中国籍|年龄组|分组).*")) return null;
            if (statement.contains("女子")) groups.add("女子");
            if (statement.contains("男子")) groups.add("男子");
            var time = timing.matcher(statement);
            if (time.find()) {
                String value = time.group(1).replaceAll("\\s+", "").replaceAll("小?时|分", ":").replace("秒", "");
                if (FINISH_TIME.matcher(value).matches()) times.add(value);
            }
            var winner = WINNER.matcher(quote.substring(quote.indexOf(statement) + statement.length()).strip());
            if (statement.endsWith("亚军") && winner.find() && !UNCONFIRMED_RESULT.matcher(winner.group()).find()
                    && !winner.group(1).equals(query.subject()) && !winner.group().matches(".*(?:男子|女子|全马|半马|去年|曾经).*")) {
                winners.add(winner.group(1));
            }
        }
        if (groups.size() > 1 || times.size() > 1 || winners.size() > 1) return null;
        String rank = switch (first.value()) {
            case "1" -> "冠军（第 1 名）";
            case "2" -> "亚军（第 2 名）";
            case "3" -> "季军（第 3 名）";
            default -> "第 " + first.value() + " 名";
        };
        String project = String.join("", groups) + java.util.Objects.toString(evidence.getFirst().project(), "");
        String sources = evidence.stream().map(item -> item.source().citation()).distinct().limit(3).collect(Collectors.joining("、"));
        String verdict = query.from().equals(query.to()) ? (first.value().equals("1") ? "夺冠了。" : "没有夺冠。") : "";
        return verdict + first.date() + "，" + query.subject()
                + "在" + first.race() + project + "获得" + rank
                + (times.size() == 1 ? "，报道用时 " + times.iterator().next() : "") + "。"
                + (winners.size() == 1 ? "冠军是" + winners.iterator().next() + "。" : "") + "\n\n来源 " + sources;
    }

    private static String render(Query query, List<Supported> evidence) {
        if (query.kind() == Kind.ATHLETE_RESULT && query.requested().equals(Set.of(Fact.RANK))) {
            var direct = placing(query, evidence);
            if (direct != null) return direct;
        }
        var lines = new LinkedHashMap<String, List<Source>>();
        Set<String> rosterNames = evidence.stream().filter(item -> item.entry() != null)
                .map(item -> item.entry().name()).collect(Collectors.toSet());
        for (Supported item : evidence) {
            if (item.entry() != null || rosterNames.contains(item.finding().value())) continue;
            var finding = item.finding();
            String label = finding.fact().label;
            if (query.kind() == Kind.BRIEFING && !item.official()) label = "媒体转述组委会";
            if (query.kind() == Kind.LINEUP && !item.official() && finding.fact() == Fact.CONFIRMED) label = "媒体报道";
            if (query.kind() == Kind.ATHLETE) label = item.official() ? "官方公布" : "媒体报道";
            String project = item.project() == null ? "" : "（" + item.project() + "）";
            String value = switch (finding.fact()) {
                case PLAN -> finding.date() + " 计划参加" + normalize(finding.race());
                case RESULT, GUN_TIME, NET_TIME -> finding.date() + " " + normalize(finding.race()) + " · " + normalize(finding.value());
                case RANK -> finding.date() + " " + normalize(finding.race()) + " · "
                        + (normalize(finding.value()).equals("1") ? "冠军（第 1 名）" : "第 " + normalize(finding.value()) + " 名");
                case COURSE_NOTE, RACE_NOTICE -> normalize(finding.quote());
                default -> normalize(finding.value());
            };
            if (finding.fact() == Fact.RACE_NOTICE) {
                var change = CHANGED_START.matcher(value);
                if (change.find()) {
                    var times = NOTICE_TIME.matcher(change.group()).results().map(match -> match.group()).toList();
                    if (times.size() == 2) value = "起跑时间由 " + times.getFirst() + " 调整至 " + times.getLast();
                }
            }
            if (query.kind() == Kind.REGISTRATION && finding.fact() != Fact.LOTTERY_RATE) value += " 人";
            String line = "- **" + label + "**" + project + " · " + value;
            lines.computeIfAbsent(line, ignored -> new ArrayList<>()).add(item.source());
        }
        String result = lines.entrySet().stream().limit(query.kind() == Kind.LINEUP ? 24 : 16)
                .map(entry -> entry.getKey() + " · " + entry.getValue().stream().map(Source::citation)
                        .distinct().limit(3).collect(Collectors.joining("、")))
                .collect(Collectors.joining("\n"));
        if (!rosterNames.isEmpty()) {
            String entries = "赛前公布的主要参赛名单\n\n" + MarathonEntryList.render(evidence);
            result = result.isEmpty() ? entries : entries + "\n\n其他公开报道\n\n" + result;
        }
        String note = "";
        if (query.kind() == Kind.REGISTRATION && query.requested().isEmpty()
                && evidence.stream().noneMatch(item -> item.finding().fact() == Fact.APPLICATIONS)) {
            note = "\n\n本次查到的资料未给出可核对的预报名人数。";
        }
        if (query.kind() == Kind.REGISTRATION && evidence.stream()
                .collect(Collectors.groupingBy(item -> List.of(item.finding().fact().label, String.valueOf(item.project()))))
                .values().stream().anyMatch(items -> items.stream()
                        .map(item -> comparableCount(normalize(item.finding().value()))).distinct().count() > 1)) {
            note += "\n\n同类数字有不同披露，可能对应不同的统计时间或口径。";
        }
        if (query.kind() == Kind.ATHLETE && evidence.stream().map(item -> item.finding().race()).distinct().count() > 1) {
            note = "\n\n公开来源指向不同赛事，暂无法确认最终安排。";
        }
        if (query.kind() == Kind.ATHLETE_RESULT && evidence.stream()
                .collect(Collectors.groupingBy(item -> List.of(item.finding().race(), item.finding().date(),
                        item.finding().fact(), String.valueOf(item.project()))))
                .values().stream().anyMatch(items -> items.stream().map(item -> item.finding().value()).distinct().count() > 1)) {
            note += "\n\n同一赛事与项目的公开披露有差异，暂无法确认唯一结果。";
        }
        var missing = query.missing(evidence);
        if (!missing.isEmpty()) {
            note += "\n\n未查到可核验的" + missing.stream().sorted().map(fact -> fact.label)
                    .collect(Collectors.joining("、")) + "。";
        }
        return "### " + query.scope() + query.kind().label + "\n\n" + result + note;
    }

    static String normalize(String text) {
        return text == null ? "" : Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("\\s+", " ").strip();
    }

    private static String compact(String text) {
        return TERMS.matcher(normalize(text).toLowerCase(Locale.ROOT)).replaceAll("");
    }

    enum Kind {
        REGISTRATION("报名与参赛数据", "预报名 报名人数 参赛规模 抽签"),
        BRIEFING("赛前公告", "组委会 最新公告 起跑时间调整 交通 检录 安全提示"),
        LINEUP("精英阵容", "精英选手 特邀 参赛阵容 名单"),
        ATHLETE("参赛计划", "马拉松 参赛 下一站"),
        RACE_REPORT("公开赛报", "男女 冠军 前三 成绩 赛报"),
        ATHLETE_RESULT("近期比赛成绩", "马拉松 最新比赛成绩 完赛 战报"),
        COURSE("赛道公开资料", "赛道 路线 爬升 竞赛规程"),
        CALENDAR("公开赛历", "马拉松 赛历 比赛日期 报名 组委会"),
        SCHEDULE("赛事时间", "比赛日期 起跑时间 报名开始 报名截止");

        final String label;
        final String searchTerms;

        Kind(String label, String searchTerms) {
            this.label = label;
            this.searchTerms = searchTerms;
        }
    }

    enum Fact {
        RACE_NOTICE(Kind.BRIEFING, "赛前通知", "起跑|发枪|检录|存包|接驳|地铁|分区|补给站|预警旗|医疗点|熔断|取消|延期"),
        APPLICATIONS(Kind.REGISTRATION, "预报名人数", "预报名|报名申请|参与抽签|pre-registration|lottery applicants"),
        REGISTERED(Kind.REGISTRATION, "报名人数", "(?<!预)报名人数|报名者|正式报名|完成报名|registrations? received|registered runners"),
        CAPACITY(Kind.REGISTRATION, "参赛名额或规模", "名额|参赛规模|赛事规模|竞赛规模|扩容|规模(?:为|达|扩至|提升至|扩大至)|限额|人数上限|capacity|places available"),
        STARTERS(Kind.REGISTRATION, "实际参赛人数", "实际参赛|实到|实际起跑|实际出发|actual starters|runners (?:took|crossed) the start"),
        CONFIRMED(Kind.LINEUP, "官方确认", "确认参赛|确认出战|确定参赛|报名参赛|正式公布|首发名单|参赛名单|confirmed entr(?:y|ies)|start list|leading entries"),
        INVITED(Kind.LINEUP, "受邀", "邀请|受邀|特邀|invited"),
        REPORTED(Kind.LINEUP, "媒体报道", "参赛|出战|领衔|阵容|出场|field|headline|will (?:compete|race|run)|leading entries|start list"),
        LOTTERY_RATE(Kind.REGISTRATION, "中签率", "中签率|lottery (?:rate|odds)"),
        RESULT(Kind.ATHLETE_RESULT, "完赛成绩", "完赛|冲线|夺冠|获第|获得|成绩"),
        RANK(Kind.ATHLETE_RESULT, "名次", "名次|冠军|排名"),
        GUN_TIME(Kind.ATHLETE_RESULT, "枪声成绩", "枪声成绩"),
        NET_TIME(Kind.ATHLETE_RESULT, "净成绩", "净成绩"),
        COURSE_NOTE(Kind.COURSE, "赛道说明", "赛道|路线|路段|爬升|坡"),
        RACE_DATE(Kind.SCHEDULE, "比赛日期", "比赛日期|比赛时间|举行|举办|开赛|开跑|起跑"),
        START_TIME(Kind.SCHEDULE, "起跑时间", "开赛|开跑|起跑|鸣枪"),
        REG_OPEN(Kind.SCHEDULE, "报名开始时间", "开启报名|开始报名|报名开启|报名开始|启动报名|起开放报名|报名通道开启"),
        REG_DEADLINE(Kind.SCHEDULE, "报名截止时间", "截止报名|报名截止|报名结束|报名时间截至|报名截至"),
        PLAN(Kind.ATHLETE, "参赛计划", "(?:将|确认|计划|会|确定)(?:去)?(?:参加|出战|参赛)|报名参赛");

        final Kind kind;
        final String label;
        final Pattern marker;

        Fact(Kind kind, String label, String marker) {
            this.kind = kind;
            this.label = label;
            this.marker = Pattern.compile(marker, Pattern.CASE_INSENSITIVE);
        }
    }

    record Query(Kind kind, String subject, int year, LocalDate from, LocalDate to, String project,
                 List<String> aliases, List<String> officialHosts, Set<Fact> requested, String race,
                 CalendarDiscovery.Filter calendar, RaceReport.Request report) {
        Query(Kind kind, String subject, int year, LocalDate from, LocalDate to, String project,
              List<String> aliases, List<String> officialHosts, Set<Fact> requested, String race,
              CalendarDiscovery.Filter calendar) {
            this(kind, subject, year, from, to, project, aliases, officialHosts, requested, race, calendar, null);
        }

        Query(Kind kind, String subject, int year, LocalDate from, LocalDate to, String project,
              List<String> aliases, List<String> officialHosts, Set<Fact> requested, String race) {
            this(kind, subject, year, from, to, project, aliases, officialHosts, requested, race, null);
        }

        Query(Kind kind, String subject, int year, LocalDate from, LocalDate to, String project,
              List<String> aliases, List<String> officialHosts) {
            this(kind, subject, year, from, to, project, aliases, officialHosts, Set.of());
        }

        Query(Kind kind, String subject, int year, LocalDate from, LocalDate to, String project,
              List<String> aliases, List<String> officialHosts, Set<Fact> requested) {
            this(kind, subject, year, from, to, project, aliases, officialHosts, requested, null);
        }

        Query {
            requested = Set.copyOf(requested);
            if (kind == Kind.RACE_REPORT && report == null) report = new RaceReport.Request(RaceReport.Focus.RESULTS, null);
        }

        static Query report(String race, int edition, LocalDate day, String project, MarathonData.Series series,
                            RaceReport.Focus focus, String category) {
            if (series == null && focus != RaceReport.Focus.SUB_THREE && !"全马".equals(project)
                    && !"Men".equals(category) && RaceReport.BAY_ALIASES.contains(race)) {
                race = RaceReport.BAY_WOMEN;
                project = "半马";
                return new Query(Kind.RACE_REPORT, race, edition, day, day, project,
                        List.of("粤港澳女子半马", "大湾区女子半马"), List.of(), Set.of(), null, null,
                        new RaceReport.Request(focus, "Women"));
            }
            return new Query(Kind.RACE_REPORT, race, edition, day, day, project,
                    series == null ? List.of() : series.aliases(), series == null ? List.of() : series.officialHosts(),
                    Set.of(), null, null, new RaceReport.Request(focus, category));
        }

        String scope() {
            if (kind == Kind.ATHLETE_RESULT && !requested.isEmpty()) {
                return (from.equals(to) ? from.toString() : from + " 至 " + to) + " " + subject
                        + (race == null ? "" : " · " + race) + (project == null ? "" : "（" + project + "）") + " ";
            }
            return kind == Kind.ATHLETE || kind == Kind.ATHLETE_RESULT ? subject + " "
                    : year + " 年" + subject + (project == null ? " " : "（" + project + "）");
        }

        boolean persistFacts() {
            // A short stored quote omits roster headings and can outlive an amended race-week notice.
            return kind != Kind.BRIEFING && kind != Kind.LINEUP && kind != Kind.CALENDAR && kind != Kind.RACE_REPORT;
        }

        String storageKey() { return storageKey(project); }

        String storageKey(String distance) {
            return kind + "|" + compact(subject) + "|" + year + "|" + (distance == null ? "" : distance);
        }

        Set<Fact> missing(List<Supported> evidence) {
            var present = evidence.stream().map(item -> item.finding().fact()).collect(Collectors.toSet());
            return requested.stream().filter(fact -> !present.contains(fact)).collect(Collectors.toUnmodifiableSet());
        }

        Query withRequested(Set<Fact> facts) {
            return new Query(kind, subject, year, from, to, project, aliases, officialHosts, facts, race, calendar, report);
        }

        String searchText() {
            if (kind == Kind.CALENDAR) {
                return CalendarDiscovery.period(from, to) + " " + subject + " "
                        + (project == null ? "" : project + " ") + kind.searchTerms;
            }
            boolean athleteQuery = kind == Kind.ATHLETE || kind == Kind.ATHLETE_RESULT;
            String dateOrEdition = athleteQuery && from.equals(to)
                    ? from.format(DateTimeFormatter.ofPattern("uuuu年M月d日")) : Integer.toString(year);
            if (athleteQuery && from.getYear() != to.getYear()) {
                dateOrEdition += " " + to.getYear();
            }
            if (kind == Kind.ATHLETE_RESULT && !from.equals(to)) dateOrEdition += " " + from + " 至 " + to;
            String terms = requested.isEmpty() ? kind.searchTerms
                    : requested.stream().sorted().map(fact -> fact.label).collect(Collectors.joining(" "));
            if (kind == Kind.ATHLETE_RESULT && !requested.isEmpty()) {
                terms = (race == null ? "马拉松" : race) + " " + terms
                        + (requested.contains(Fact.RANK) ? " 夺冠 成绩" : "");
            }
            if (kind == Kind.RACE_REPORT) terms = report.terms(false);
            if (kind == Kind.BRIEFING || kind == Kind.RACE_REPORT && from != null) dateOrEdition = to.format(DateTimeFormatter.ofPattern("uuuu年M月d日"));
            if (kind == Kind.LINEUP && worldAthleticsLineupSearch().isEmpty()) {
                terms += englishName().map(name -> " " + name + " elite field preview").orElse("");
            }
            return subject + " " + dateOrEdition + (project == null ? "" : " " + project) + " " + terms;
        }

        Optional<String> worldAthleticsLineupSearch() {
            if (kind != Kind.LINEUP || project != null || !officialHosts.contains(WORLD_ATHLETICS)) {
                return Optional.empty();
            }
            return englishName().map(name -> year + " " + name + " elite field preview leading entries");
        }

        private Optional<String> englishName() {
            return Stream.concat(aliases.stream(), Stream.of(subject))
                    .filter(name -> name.matches("[A-Za-z][A-Za-z .'-]+")).findFirst();
        }
    }

    record Source(String title, URI url, LocalDate publishedAt, String text, String channel) {
        Source(String title, URI url, LocalDate publishedAt, String text) {
            this(title, url, publishedAt, text, "OTHER");
        }
        boolean official(List<String> officialHosts) {
            String host = url.getHost().toLowerCase(Locale.ROOT);
            return host.endsWith(".gov.cn") || worldAthletics()
                    || officialHosts.stream().anyMatch(officialHost -> host.equals(officialHost) || host.endsWith("." + officialHost));
        }

        boolean worldAthletics() {
            return WORLD_ATHLETICS.equalsIgnoreCase(url.getHost()) || ("www." + WORLD_ATHLETICS).equalsIgnoreCase(url.getHost());
        }

        String citation() {
            String host = url.getHost();
            return "[" + host + "](<" + url.toASCIIString() + ">)"
                    + (publishedAt == null ? "" : " · " + publishedAt);
        }
    }

    record Finding(int source, Fact fact, String value, String race, LocalDate date, String quote) {}
    record Lookup(List<Source> sources, List<Finding> findings) {}
    record Supported(Finding finding, Source source, boolean official, String project, MarathonEntryList.Entry entry) {
        Supported(Finding finding, Source source, boolean official, String project) { this(finding, source, official, project, null); }
    }
    record Answer(String content, MarathonChat.EvidenceOutcome outcome) {}
    private record Cached(Answer answer, Instant expires) {}
    private record Admission(Answer answer, boolean cached) {}

    private static void logOutcome(Query query, String status, String requestId, long started) {
        LOG.info("marathon_updates kind={} status={} requestId={} elapsedMs={} reportFocus={}", query.kind(), status, requestId,
                Duration.ofNanos(System.nanoTime() - started).toMillis(), query.report() == null ? null : query.report().focus());
    }
}
