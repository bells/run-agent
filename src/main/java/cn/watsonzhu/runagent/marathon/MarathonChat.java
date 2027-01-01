package cn.watsonzhu.runagent.marathon;

import java.text.Normalizer;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import cn.watsonzhu.runagent.conversation.ChatHistory;
import cn.watsonzhu.runagent.service.AdvicePlan;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter.PublicRaceNeed;
import cn.watsonzhu.runagent.evidence.AdviceContext;
import cn.watsonzhu.runagent.evidence.ForecastRequest;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.Weather;

import static cn.watsonzhu.runagent.marathon.MarathonData.*;
import static cn.watsonzhu.runagent.marathon.MarathonChat.EvidenceOutcome.*;

/** Resolves site chat requests using deterministic rules and a bounded athlete-result fallback. */
public final class MarathonChat {
    private static final ZoneId CHINA = ZoneId.of("Asia/Shanghai");
    private static final String CHINESE_NUMBER = "[一二三四五六七八九十]{1,3}";
    private static final String YEAR_TEXT = "(?:19|20|21|22)\\d{2}";
    private static final Pattern YEAR = Pattern.compile("(?<!\\d)(" + YEAR_TEXT + ")(?!\\d)");
    private static final Pattern MONTH = Pattern.compile("(?:(?<!\\d)(" + YEAR_TEXT
            + ")\\s*(?:[-/]|年)\\s*)?(?<!\\d)(\\d{1,2}|" + CHINESE_NUMBER + ")\\s*月");
    private static final Pattern ISO_MONTH = Pattern.compile("(?<!\\d)(" + YEAR_TEXT + "-\\d{2})(?![-\\d])");
    private static final Pattern DATE = Pattern.compile("(?:(?<!\\d)(" + YEAR_TEXT + ")\\s*(?:[-/]|年)\\s*)?"
            + "(?<!\\d)(\\d{1,2}|" + CHINESE_NUMBER + ")\\s*(?:月\\s*(\\d{1,2})\\s*[日号]|[-/]\\s*(\\d{1,2})(?!\\d))");
    private static final Pattern DATE_TIME = Pattern.compile(
            "^\\s*(?:t\\s*|[的于]?\\s*)?(凌晨|早上|上午|中午|下午|傍晚|晚上)?\\s*"
                    + "(\\d{1,2})(?::([0-5]\\d)|点(半)?)");
    private static final Pattern RACE_WORD = Pattern.compile("马拉松|半马|全马|跑步赛事|marathon");
    private static final String EVENT_WORD = "(?:路跑|跑步)?(?:比赛|赛事|马拉松|全马|半马)";
    private static final Pattern CALENDAR_LIST = Pattern.compile(
            "(?:明年|今年|后年|20[0-9]{2}年?).{0,12}(?:赛历|(?:哪些|有什么|推荐).{0,8}" + EVENT_WORD + ")"
                    + "|" + EVENT_WORD + "(?:赛事)?(?:值得报名|值得参加|推荐哪些|有哪些(?:值得|可以|适合|能))"
                    + "|(?:有(?:哪些|什么|啥)|哪几场|有哪些热门|推荐.{0,8}|列出|查一下)\\s*" + EVENT_WORD
                    + "|(?:比赛|赛事)(?:日历|赛历)|(?:热门|重点|重量级)(?:的)?(?:比赛|赛事|马拉松|半马|全马)"
                    + "|(?:最近|接下来|近三个月|未来三个月|下个?月|本月|\\d{1,2}\\s*月).{0,18}"
                    + "(?:有|有哪些|有什么).{0,8}" + EVENT_WORD);
    private static final String RACE_DATE_QUESTION = "比赛(?:日期|时间)";
    private static final Pattern SCHEDULE = Pattern.compile("赛程|赛历|竞赛规程|开跑|开赛|起跑|开幕|举办|鸣枪|发枪|"
            + RACE_DATE_QUESTION + "|报名|截止|倒计时|什么时候|啥时候|何时|哪(?:一)?天|几月几[日号]|还[有剩]几[天周]|多久|几号");
    private static final Pattern OFFICIAL_PODIUM = Pattern.compile("官方成绩|历届成绩|上届成绩|总榜|中国籍榜|国内榜"
            + "|排名|名次|领奖台|冠军|亚军|季军|前三|战报");
    private static final Pattern OFFICIAL_SCHEDULE = Pattern.compile("赛程|赛历|竞赛规程|开跑|开赛|起跑|开幕|举办|"
            + RACE_DATE_QUESTION + "|(?:什么时候|何时|哪(?:一)?天)比赛|报名|倒计时");
    private static final Pattern PODIUM_QUESTION = Pattern.compile("官方成绩|上届成绩|历届成绩|女子组成绩|男子组成绩"
            + "|(?:冠军|亚军|季军|前三).{0,5}(?:是谁|成绩|排名|是哪些)|(?:谁|哪位|哪些人).{0,8}(?:冠军|亚军|季军|前三)");
    private static final Pattern RACE_WIDE_RESULT = Pattern.compile("(?:的)?(?:全马|半马|全程|半程)?"
            + "(?:女子|男子|中国籍|国内|选手|运动员|跑者|组|分榜|榜|的){0,5}(?:官方成绩|成绩|总榜|排名|领奖台|前三名?|冠军|亚军|季军)"
            + "(?:是谁|是谁的|是哪些人|有哪些|多少|呢|吗|出来了吗|公布了吗|如何|怎么样)?");
    private static final Pattern COUNTRY_FOLLOW_UP = Pattern.compile(
            "^(?:那(?:么)?|只看|再看)?(?:国内|中国籍|中国选手)(?:的|男子|女子|组|榜|选手|成绩|前三){0,5}(?:呢|如何|怎么样)?$");
    private static final Pattern REGISTRATION_OPEN_QUESTION = Pattern.compile(
            "开始|开启|开放|什么时候报名|几号报名|报名时间");
    private static final Pattern GUN_TIME_QUESTION = Pattern.compile("几点|起跑时间|开跑时间|发枪时间|发枪|鸣枪");
    private static final Pattern SCHEDULE_QUESTION = Pattern.compile("赛历|赛程|报名截止|" + RACE_DATE_QUESTION
            + "|(?:什么时候|何时|哪(?:一)?天).{0,5}(?:比赛|开跑|开赛|起跑|报名)");
    private static final Pattern SCHEDULE_DETAILS = Pattern.compile("几点|何时|什么时候|时间是|时间和|时间与|报名|规程|日期|哪天|赛历|赛程");
    private static final Pattern WEATHER = Pattern.compile("天气|预报(?!名)|气温|温度|下雨|降雨|风力|风速|空气质量");
    private static final Pattern ADVICE = Pattern.compile("训练|备赛|减量|补给|碳水|配速|策略|穿什么|怎么穿|建议|装备|书籍"
            + "|原则|准备|热身|怎么练|如何练|提高.{0,6}成绩|注意什么|注意事项|要注意哪些|怎么安排");
    private static final Pattern PREPARATION_FOLLOW_UP = Pattern.compile(
            "^(?:那(?:么)?|还有|至于|再问一下)?(?:赛前一天|比赛当天|比赛日|当天|赛前)?(?:的)?"
                    + "(?:(?:怎么|如何|怎样)(?:穿|补水|补给|吃|配速|热身)|(?:补水|补给|装备|早餐|热身|配速|穿着|饮食)(?:怎么安排|怎么办|怎么选|怎么吃)?)"
                    + "(?:比较好|合适|呢|啊|吗)?[？?。]?$");
    private static final Pattern PARTICIPATION = Pattern.compile("参加|参赛|准备跑|计划跑|要跑|我.{0,14}跑");
    private static final Pattern TRAINING_WEATHER = Pattern.compile(
            "(?:训练|热身|慢跑|晨跑|夜跑|间歇跑|长跑|跑步)(?:时段|期间|时|当天|前)?的?\\s*(?:天气|预报(?!名)|气温)"
                    + "|(?:天气|预报(?!名)|气温).{0,6}(?:适合|能否|可以|是否).{0,6}(?:训练|热身|慢跑|晨跑|夜跑|跑步)");
    private static final Pattern TRAINING_LOCATION = Pattern.compile(
            "(?:我(?:现在)?在|我住在|训练地点[是为]|训练在|在)([\\p{IsHan}]{2,12}?)"
                    + "(?=\\s*(?:[，,；;、。？！?!]|今天|明天|明早|后天|训练|跑步|热身|晨跑|夜跑))");
    private static final Pattern RACE_WEATHER = Pattern.compile(
            "(?:比赛|赛事|开赛|开跑|起跑|赛日)[^，,。？?！!；;\\n]{0,10}(?:天气|预报(?!名)|气温|下雨|降雨)"
                    + "|(?:天气|预报(?!名)|气温)[^，,。？?！!；;\\n]{0,10}(?:比赛|开跑|起跑)");
    private static final Pattern EXPLICIT_CITY = Pattern.compile(
            "(?:^|在|查|看|想了解)([\\p{IsHan}]{2,8}(?:省|市|自治区|特别行政区))(?=.{0,16}(?:什么|哪些|赛事|比赛|马拉松))"
                    + "|在([\\p{IsHan}]{2,8}?)(?=附近|有(?:什么|哪些)|下个?月|这个月|\\d{1,2}\\s*月)");
    private static final Pattern FEATURED = Pattern.compile("热门|重点|重量级|大满贯");
    private static final Pattern ATHLETE = Pattern.compile(
            "^(?:(?:请|帮我(?:查|看)(?:一下)?|查(?:询|一下)?|想知道|选手|运动员)\\s*)*"
                    + "([\\p{IsHan}·]{2,20}?|[a-z][a-z .'-]{1,79}?)\\s*"
                    + "(?:\\(([a-z\\p{IsHan} ]{2,30})\\)\\s*)?"
                    + "(?:在\\s*)?(?:(?:过去|最?近)(?:两|2)年|最近|近期)?\\s*(?:的)?\\s*"
                    + "(?:(?:有过|拿过|拿了|取得过|有|参加了)\\s*(?:哪[些几]\\s*)?)?"
                    + "(?:已核验的)?(?:马拉松|半马|全马)?\\s*(?:领奖台|上过领奖台|前三名?|冠军)"
                    + "(?:表现|成绩|记录|赛事)?[\\s。？?！!]*$");
    private static final Pattern COMPACT = Pattern.compile("[\\p{Z}\\p{P}\\s]+");
    private static final Pattern MEN = Pattern.compile("\\bmen\\b");
    private static final String FACT_GAP = "[^，,。！？!?；;\\n]";
    private static final String DATE_FACT = "(?:\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}|(?:\\d{4}\\s*年\\s*)?\\d{1,2}\\s*月\\s*\\d{1,2}\\s*[日号])";
    private static final String EVENT_FACT = "(?:马拉松|半马|全马|比赛日期|赛程|开跑|开赛|起跑|举办|鸣枪|报名截止)";
    private static final Pattern ADVICE_RACE_FACTS = Pattern.compile(
            EVENT_FACT + FACT_GAP + "{0,22}" + DATE_FACT + "|" + DATE_FACT + FACT_GAP + "{0,12}" + EVENT_FACT
                    + "|(?:冠军|亚军|季军)\\s*(?:是|为|叫|用时|成绩|以)"
                    + "|(?:官方|总榜|排名|完赛成绩)" + FACT_GAP + "{0,14}(?:第\\s*[一二三123]\\s*名|\\d{1,2}:\\d{2}:\\d{2})"
                    + "|(?:开跑|开赛|起跑)(?:时间)?\\s*(?:是|为|在|于|[:：])?\\s*\\d{1,2}(?::|点)"
                    + "|(?:比赛|起跑|开跑|赛日)" + FACT_GAP + "{0,14}(?:气温|体感|天气|风速|降水概率)\\s*"
                    + "(?:预计|为|是|约)\\s*[-+]?\\d");

    private static final Pattern SUB_THREE = Pattern.compile("破\\s*(?:三|3)|sub[ -]?3");
    private static final Pattern SUB_THREE_STATS = Pattern.compile(
            "人数|多少人|几人|多少名|几名|有多少|排行|榜|最多|前[一二三四五六七八九十0-9]");
    private static final Pattern SUB_THREE_LIST = Pattern.compile("排行|榜|最多|前[一二三四五六七八九十0-9]|哪些|哪几场");
    private static final Pattern SUB_THREE_AREA = Pattern.compile("中国|国内|全国|年度|汇总|各赛事");
    private static final Pattern SUB_THREE_YEAR = Pattern.compile("(?<![0-9])([0-9]{2})年");
    private static final Pattern SUB_THREE_UNSUPPORTED = Pattern.compile("半马|半程|海外|国外|港澳台|全球");

    private static final Pattern REGISTRATION_DATA = Pattern.compile(
            "预?报名(?:总?人数|人次|数|有?多少人|几人|了多少人|了多少)|(?:多少|几)人(?:预)?报名"
                    + "|(?:参赛|抽签|直通|报名|竞赛)(?:总?名额|规模)|(?:赛事|全马|半马)规模"
                    + "|(?:参赛|起跑)(?:总?人数|有?多少人|几人)|(?:多少|几)人(?:参加|参赛|起跑)|中签率|抽签概率");
    private static final Pattern ELITE_LINEUP = Pattern.compile(
            "精英(?:选手|运动员|跑者|名单|阵容)|(?:国内|国际|国外)?名将|特邀(?:选手|运动员|名单|阵容)"
                    + "|参赛阵容|(?:哪些|哪几位)(?:精英|高手|选手)|谁(?:会|将)?(?:参赛|出战)");
    private static final String QUERY_PREFIX = "(?:(?:请问|帮我查(?:一下)?|查一下|想知道)\\s*)?";
    private static final Pattern NAMED_EVENT = Pattern.compile("^" + QUERY_PREFIX
            + "(?:(?:今年|去年|明年|本届|" + YEAR_TEXT + "年?)\\s*)?(" + MarathonUpdates.EVENT_NAME + ")");
    private static final Pattern UPCOMING_ATHLETE = Pattern.compile("^" + QUERY_PREFIX
            + "(?:选手|运动员|跑者)?\\s*([\\p{IsHan}·]{2,5}?)\\s*[,，、]?\\s*"
            + "(今天|明天|后天|下一[场站])"
            + "(?:会|要|将|准备|打算|计划)?(?:去)?(?:参加|参赛|出战|跑)"
            + "\\s*(?:哪[一]?[场个站]|哪里|哪儿|什么)(?:的|一场)?"
            + "(?:马拉松|半程马拉松|半马|全马|比赛|赛事)?[\\s。？！?!]*$");

    private static final String PUBLIC_RUNNER = "(" + String.join("|", MarathonUpdates.PUBLIC_RUNNERS) + ")";
    private static final Pattern PUBLIC_WIN = Pattern.compile(
            "^" + PUBLIC_RUNNER + "\\s*(今天|昨天|前天)\\s*(?:夺冠|拿冠军|拿第一)了?(?:吗|没|没有)?[?。!]*$");
    private static final Pattern RECENT_ATHLETE = Pattern.compile("^" + QUERY_PREFIX
            + "(?:跑者|选手|运动员)?" + PUBLIC_RUNNER + "\\s*(?:最近|近期|最新|近一个月|这个月|本月)"
            + "\\s*(?:的)?(?:参赛|比赛|马拉松|半马|全马)?(?:成绩|战报|战绩|完赛|动态)"
            + "(?:怎么样|如何|是什么|有哪些|呢)?[。？！?!]*$");
    private static final Pattern INTERVIEW_TOPIC = Pattern.compile("采访|访谈|引述|发布会");
    private static final Pattern COURSE_TOPIC = Pattern.compile("赛道|路线");
    private static final Pattern PODIUM_ROLE = Pattern.compile("冠军|亚军|季军");
    private static final Pattern NARRATIVE = Pattern.compile(
            "(?:赛道|路线).{0,12}(?:特点|特色|爬升|上坡|下坡|路线|平不平|怎么样|如何|体验|介绍|经过)"
                    + "|(?:介绍|了解).{0,20}(?:赛道|路线)|赛事故事|赛场故事|赛后(?:采访|访谈|引述|发布会)");

    private final MarathonService marathons;
    private final MarathonSub3 subThree;
    private final MarathonEvidenceIndex raceEvidence;
    private final MarathonUpdates updates;
    private final AthleteResultRouter athleteResults;
    private final Clock clock;

    public MarathonChat(MarathonService marathons, Clock clock) {
        this(marathons, clock, null);
    }

    public MarathonChat(MarathonService marathons, Clock clock, MarathonSub3 subThree) {
        this(marathons, clock, subThree, null);
    }

    public MarathonChat(MarathonService marathons, Clock clock, MarathonSub3 subThree,
                        MarathonEvidenceIndex raceEvidence) {
        this(marathons, clock, subThree, raceEvidence, null);
    }

    MarathonChat(MarathonService marathons, Clock clock, MarathonSub3 subThree,
                 MarathonEvidenceIndex raceEvidence, MarathonUpdates updates) {
        this(marathons, clock, subThree, raceEvidence, updates, null);
    }

    MarathonChat(MarathonService marathons, Clock clock, MarathonSub3 subThree,
                 MarathonEvidenceIndex raceEvidence, MarathonUpdates updates, AthleteResultRouter athleteResults) {
        this.marathons = marathons;
        this.clock = clock;
        this.subThree = subThree;
        this.raceEvidence = raceEvidence;
        this.updates = updates;
        this.athleteResults = athleteResults;
    }

    public Optional<Reply> query(String message, AdviceContext context, boolean owner) {
        return query(message, context, owner, RaceCountry.location(message, List.of(), null));
    }

    public Optional<Reply> query(String message, AdviceContext context, boolean owner, RaceCountry country) {
        return query(message, context, owner, country, null);
    }

    public Optional<Reply> query(String message, AdviceContext context, boolean owner, RaceCountry country,
                                 AdvicePlan plan) {
        return query(message, context, owner, country, null, Optional::empty, plan);
    }

    public Optional<Reply> query(String message, AdviceContext context, boolean owner,
                                 List<ChatHistory.Entry> history, String requestId, RaceCountry country) {
        return query(message, context, owner, country, requestId, () -> athleteResults == null || updates == null ? Optional.empty()
                : athleteResults.resolve(message, history, LocalDate.now(clock.withZone(CHINA)), requestId)
                        .map(resolution -> resolution.query() == null ? Reply.facts(resolution.clarification(), NEEDS_DETAILS)
                                : athleteResult(resolution.query(), owner, requestId)), null);
    }

    /**
     * The site intent classifier has already extracted an athlete-result candidate in the same call as the site
     * intent, so no second model round trip is spent before the lookup validates the named runner.
     */
    public Optional<Reply> query(String message, AdviceContext context, boolean owner, List<ChatHistory.Entry> history,
                                 String requestId, Optional<SiteChatIntentRouter.AthleteResultCandidate> candidate,
                                 RaceCountry country) {
        return query(message, context, owner, history, requestId, candidate, country, null);
    }

    public Optional<Reply> query(String message, AdviceContext context, boolean owner, List<ChatHistory.Entry> history,
                                 String requestId, Optional<SiteChatIntentRouter.AthleteResultCandidate> candidate,
                                 RaceCountry country, AdvicePlan plan) {
        return query(message, context, owner, country, requestId, () -> athleteResults == null || updates == null ? Optional.empty()
                : candidate.map(extracted -> AthleteResultRouter.resolveCandidate(extracted, message, history,
                                LocalDate.now(clock.withZone(CHINA))))
                        .orElseGet(() -> athleteResults.resolve(message, history, LocalDate.now(clock.withZone(CHINA)), requestId))
                        .map(resolution -> resolution.query() == null ? Reply.facts(resolution.clarification(), NEEDS_DETAILS)
                                : athleteResult(resolution.query(), owner, requestId)), plan);
    }

    /** For a mixed request, only catalogued public fields can reach the podium service. */
    public Optional<String> standingsForFinish(String message, List<ChatHistory.Entry> history,
                                               String request, boolean owner, boolean allowFill) {
        String source = message;
        var names = mentionedRaces(source);
        if (names.isEmpty() && (message.contains("这场") || message.contains("这届"))) {
            source = history.reversed().stream().filter(e -> "user".equals(e.role())).findFirst()
                    .map(ChatHistory.Entry::content).orElse("");
            names = mentionedRaces(source);
        }
        if (names.size() != 1) return Optional.empty();
        var edition = year(source, LocalDate.now(clock.withZone(CHINA)));
        if (edition == null) return Optional.empty();
        var result = marathons.podium(names.getFirst(), edition, category(request), distance(source), allowFill && (owner || updates != null), false);
        return Optional.of(MarathonAnswerText.podium(result, null, category(request)));
    }

    public Optional<Reply> raceResults(String message, List<ChatHistory.Entry> history,
                                       SiteChatIntentRouter.RaceResultCandidate candidate, boolean owner,
                                       String requestId, boolean webAllowed, BooleanSupplier active) {
        return raceResults(message, history, candidate, owner, requestId, webAllowed, active,
                System.nanoTime() + java.time.Duration.ofSeconds(20).toNanos());
    }

    public Optional<Reply> raceResults(String message, List<ChatHistory.Entry> history,
                                       SiteChatIntentRouter.RaceResultCandidate candidate, boolean owner,
                                       String requestId, boolean webAllowed, BooleanSupplier active, long deadline) {
        boolean count = matches(SUB_THREE, message.toLowerCase(Locale.ROOT));
        if (count && (!matches(SUB_THREE_STATS, message) || matches(SUB_THREE_LIST, message)
                || matches(SUB_THREE_AREA, message) || matches(SUB_THREE_UNSUPPORTED, message))) return Optional.empty();
        if ((!count && updates == null) || matches(WEATHER, message) || matches(ADVICE, message)
                || RaceCountry.explicit(message) != null || RaceCountry.domestic(message)) return Optional.empty();
        var today = LocalDate.now(clock.withZone(CHINA));
        // 追问可以延续“查前三”的需求，但换了一场比赛就要重新绑定赛事与日期，再决定查哪一届。
        var target = RaceReport.target(message, history, candidate, today, this::mentionedRaces,
                literal -> marathons.series().stream().flatMap(item -> Stream.concat(Stream.of(item.name()), item.aliases().stream()))
                        .anyMatch(name -> name.equalsIgnoreCase(literal)));
        if (target == null) return Optional.empty();
        String race = target.name();
        var day = target.day();
        Integer edition = day == null ? year(message, today) : Integer.valueOf(day.getYear());
        if (day != null && day.isAfter(today) || edition != null && edition > today.getYear()) {
            return Optional.of(Reply.facts(race + " 尚未开赛，暂未产生正式成绩。", NO_EVIDENCE));
        }
        var series = marathons.series().stream().filter(item -> item.name().equals(race)).findFirst();
        boolean officialOnly = message.matches("(?s).*(?:只|仅)(?:看|要|查|认|用|限)(?:官方|官网).*");
        if (count) {
            return Optional.of(subThreeCount(race, series.orElse(null), edition == null ? today.getYear() : edition,
                    day, today, message, owner, requestId, webAllowed && !officialOnly, active));
        }
        var request = target.request();
        String project = project(message + " " + race);
        String verified = "";
        if (series.isPresent()) {
            var result = marathons.podium(race, edition, request.category(), distance(message + " " + race),
                    webAllowed && active.getAsBoolean(), owner && message.contains("刷新"));
            String answer = MarathonAnswerText.podium(result, null, request.category());
            var officialDay = result.podium() == null ? result.raceDate() : result.podium().raceDate();
            if (day != null && officialDay != null && !day.equals(officialDay)) {
                return Optional.of(Reply.facts(race + " 的比赛日为 " + officialDay
                        + "，与提问日期 " + day + " 不同。请确认要查哪一场。", NEEDS_DETAILS));
            }
            if (!webAllowed || officialOnly || result.status() == Status.NOT_STARTED || result.status() == Status.INVALID
                    || result.status() == Status.AMBIGUOUS || result.status() == Status.PENDING && officialDay == null) {
                return Optional.of(Reply.facts(answer, outcome(result.status())));
            }
            if (edition == null && result.unverifiedLaterYear() != null) {
                // A verified older edition is not evidence for the latest race.
                edition = result.unverifiedLaterYear();
            } else {
                if (result.podium() != null) {
                    if (result.status() == Status.READY || result.podium().groups().stream()
                            .anyMatch(group -> !group.withdrawals().isEmpty())) {
                        return Optional.of(Reply.facts(answer, outcome(result.status())));
                    }
                    verified = answer;
                }
                if (day == null) day = officialDay;
                if (edition == null) edition = result.selectedYear();
            }
        } else if (!webAllowed || officialOnly) {
            return Optional.of(Reply.facts("本地未收录" + race + "的官方成绩。", NO_EVIDENCE));
        }
        if (!active.getAsBoolean()) return Optional.of(Reply.facts(verified + "未能在时限内补查公开赛报。", DEGRADED));
        var query = MarathonUpdates.Query.report(race, edition == null ? today.getYear() : edition,
                day, project, series.orElse(null), request.focus(), request.category());
        boolean retryMiss = message.contains("搜") || message.contains("刷新");
        var report = updates.answerWithEvidence(query, owner, requestId, retryMiss, active, deadline);
        return Optional.of(verified.isEmpty() ? Reply.facts(report)
                : Reply.facts(verified + "\n\n" + report.content(), PARTIAL));
    }

    private Reply subThreeCount(String race, Series series, int year, LocalDate day, LocalDate today, String message,
                                boolean owner, String requestId, boolean webAllowed, BooleanSupplier active) {
        if ("半马".equals(project(race)) || message.matches("(?s).*(?:男子|女子|男女|年龄组).*")) {
            return Reply.facts("目前只支持全马全场破三人数统计。", NEEDS_DETAILS);
        }
        var event = series == null ? null : marathons.edition(series, year).orElse(null);
        if (event != null) {
            if (!event.distances().contains(Distance.MARATHON) || !"中国".equals(event.country())
                    || event.status() == EventStatus.CANCELLED || event.status() == EventStatus.POSTPONED) {
                return Reply.facts(race + " 本届暂无适用的全马破三统计。", NO_EVIDENCE);
            }
            if (day != null && !day.equals(event.raceDate())) {
                return Reply.facts(race + " 的比赛日为 " + event.raceDate() + "，与提问日期 " + day + " 不同，请确认届次。", NEEDS_DETAILS);
            }
            day = event.raceDate();
            if (day.isAfter(today)) return Reply.facts(race + " 尚未开赛，暂无破三人数。", NO_EVIDENCE);
        }
        String unavailable = RaceReport.noCount((day == null ? year + " 年" : day + " ") + race);
        if (subThree != null) {
            var local = subThree.answer(year, race, false, day);
            if (local.evidenceOutcome() == SOURCED || local.evidenceOutcome() == PARTIAL
                    || local.evidenceOutcome() == NEEDS_DETAILS) return local;
        }
        if (updates == null || !webAllowed) return Reply.facts(unavailable, NO_EVIDENCE);
        if (!active.getAsBoolean()) return Reply.facts(unavailable, DEGRADED);
        var query = MarathonUpdates.Query.report(race, year, day, "全马", series, RaceReport.Focus.SUB_THREE, null);
        var result = updates.answerWithEvidence(query, owner, requestId, message.contains("搜") || message.contains("刷新"));
        return Reply.facts(result);
    }

    public Optional<Reply> countryFollowUp(String message, List<ChatHistory.Entry> history, boolean owner, RaceCountry location) {
        boolean narrow = COUNTRY_FOLLOW_UP.matcher(compact(message)).matches();
        var answer = narrow ? null : RaceCountry.clarification(message);
        if (!narrow && answer == null) return Optional.empty();
        var recent = history.reversed().stream().filter(entry -> entry.role().equals("user"))
                .limit(2).map(ChatHistory.Entry::content).toList();
        if (recent.isEmpty()) return Optional.empty();
        String previous = recent.getFirst();
        if (answer != null && !RaceCountry.domestic(previous)) return Optional.empty();
        String qualifier = message;
        if (answer != null && recent.size() == 2 && COUNTRY_FOLLOW_UP.matcher(compact(previous)).matches()) {
            qualifier = previous;
            previous = recent.getLast();
        }
        if (answer != null && matches(CALENDAR_LIST, previous) && mentionedRaces(previous).isEmpty()) {
            return query(previous, AdviceContext.NONE, owner, answer);
        }
        var names = mentionedRaces(previous);
        if (names.size() != 1 || !raceWideResult(previous, names.getFirst())) return Optional.empty();
        var country = narrow ? RaceCountry.explicit(message) : answer;
        if (country == null) country = location;
        if (country == null) return Optional.of(Reply.facts("你说的“国内”是指哪个国家或地区？", NEEDS_DETAILS));
        String sex = category(qualifier) == null ? category(previous) : category(qualifier);
        Integer edition = year(previous, LocalDate.now(clock.withZone(CHINA)));
        var result = marathons.podium(names.getFirst(), edition, sex, distance(previous), owner || updates != null,
                false, country);
        return Optional.of(Reply.facts(MarathonAnswerText.podium(result, country, sex), outcome(result.status())));
    }

    public Optional<Reply> preparationFollowUp(String question, List<ChatHistory.Entry> history) {
        if (!PREPARATION_FOLLOW_UP.matcher(question.strip()).matches()) return Optional.empty();
        String previous = history.reversed().stream().filter(item -> "user".equals(item.role()))
                .findFirst().map(ChatHistory.Entry::content).orElse("");
        if (!matches(ADVICE, previous) && !matches(PARTICIPATION, previous)) return Optional.empty();
        LocalDate today = LocalDate.now(clock.withZone(CHINA));
        var stated = RaceWeekRequest.parse(previous, today);
        var names = mentionedRaces(previous);
        if (names.size() > 1) return Optional.empty();
        if (names.size() == 1) {
            // Re-read the published edition. History carries a subject, never race or weather evidence.
            return resolvePublicRace(PublicRaceNeed.RACE_WEEK_PREPARATION, previous, false, null);
        }
        if (stated.isEmpty()) return Optional.empty();
        var race = stated.orElseThrow();
        // Visitor history has no turn timestamps. “后天” in an older turn cannot be re-anchored to today.
        if (!previous.contains(race.date().toString())) {
            return Optional.of(Reply.facts("你问的是" + race.race() + "吗？请补充具体比赛日期，以便核对预报和赛前通知。", NEEDS_DETAILS));
        }
        return Optional.of(new RacePreparation(race.race(), race.date()).reply(
                "按你提供的日期 " + race.date() + " 准备" + race.race() + "。", race.city()));
    }

    private Optional<Reply> query(String message, AdviceContext context, boolean owner, RaceCountry location,
                                  String requestId, Supplier<Optional<Reply>> unresolved, AdvicePlan plan) {
        String text = Normalizer.normalize(message, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        if (subThree != null && matches(SUB_THREE, text) && matches(SUB_THREE_STATS, text)) {
            if (matches(SUB_THREE_UNSUPPORTED, text)) {
                return Optional.of(Reply.facts("当前破三统计覆盖中国大陆田协 A/B 类全程马拉松。", NEEDS_DETAILS));
            }
            LocalDate current = LocalDate.now(clock.withZone(CHINA));
            Integer requestedYear = year(text, current);
            if (requestedYear == null) {
                var shortYear = SUB_THREE_YEAR.matcher(text);
                if (shortYear.find()) requestedYear = 2000 + Integer.parseInt(shortYear.group(1));
            }
            int rankingYear = requestedYear == null ? current.getYear() : requestedYear;
            boolean leaderboard = matches(SUB_THREE_LIST, text) || matches(SUB_THREE_AREA, text);
            return Optional.of(subThree.answer(rankingYear, text, leaderboard));
        }
        if (updates != null) {
            var update = update(text, owner, requestId);
            if (update.isPresent()) return update;
        }
        boolean weather = matches(WEATHER, text);
        boolean advice = matches(ADVICE, text);
        boolean officialPodium = matches(OFFICIAL_PODIUM, text) && (!advice || matches(PODIUM_QUESTION, text));
        boolean podium = officialPodium || !advice && text.contains("成绩")
                && mentionedRaces(text).stream().anyMatch(name -> raceWideResult(text, name));
        boolean schedule = matches(SCHEDULE, text);
        boolean list = matches(CALENDAR_LIST, text);
        boolean participation = matches(PARTICIPATION, text);
        boolean podiumQuestion = officialPodium && (!matches(INTERVIEW_TOPIC, text) || matches(PODIUM_QUESTION, text));
        if (!weather && !podiumQuestion && !matches(SCHEDULE_QUESTION, text) && matches(NARRATIVE, text)) {
            var narrative = narrative(text, advice, owner);
            if (narrative.isPresent()) return narrative;
        }
        if (!(podium || weather || advice || schedule || list || participation)) return unresolved.get();

        var names = mentionedRaces(text);
        if (names.size() > 1) {
            return Optional.of(Reply.facts("请指定一个赛事。候选赛事有：" + String.join("、", names) + "。", NEEDS_DETAILS));
        }
        String race = names.isEmpty() ? null : names.getFirst();
        LocalDate today = LocalDate.now(clock.withZone(CHINA));
        var statedRace = advice && !podium && !list && !matches(TRAINING_WEATHER, text)
                ? RaceWeekRequest.parse(text, today).orElse(null) : null;
        if (statedRace != null && race == null) {
            return Optional.of(new RacePreparation(statedRace.race(), statedRace.date())
                    .reply("按你提供的参赛日期 " + statedRace.date() + " 准备" + statedRace.race() + "。", statedRace.city()));
        }
        if (statedRace != null && !mentionedRaces(statedRace.race()).contains(race)) {
            return Optional.of(Reply.facts("请确认要准备的是哪一场比赛。", NEEDS_DETAILS));
        }
        if (race == null && podium) {
            var athlete = ATHLETE.matcher(text.strip());
            if (athlete.matches() && !matches(RACE_WORD, athlete.group(1)) && !athlete.group(1).contains("谁")) {
                var results = marathons.athlete(athlete.group(1));
                if (athlete.group(2) != null) {
                    String nationality = athlete.group(2).strip();
                    results = results.stream().filter(row -> nationality.equalsIgnoreCase(row.result().nationality())).toList();
                }
                if (results.isEmpty()) {
                    var resolved = unresolved.get();
                    if (resolved.isPresent()) return resolved;
                }
                return Optional.of(Reply.facts(MarathonAnswerText.athlete(results), results.isEmpty() ? NO_EVIDENCE : SOURCED));
            }
        }
        if (race == null && !list) {
            var resolved = unresolved.get();
            if (resolved.isPresent()) return resolved;
            boolean officialSchedule = matches(OFFICIAL_SCHEDULE, text) && (!advice || matches(SCHEDULE_QUESTION, text));
            return matches(RACE_WORD, text) && (officialPodium || officialSchedule)
                    ? Optional.of(Reply.facts("请补充赛事正式名称或简称，以及要查询的届次或项目。", NEEDS_DETAILS))
                    : Optional.empty();
        }

        RaceCountry country = RaceCountry.explicit(text);
        if (country == null && RaceCountry.domestic(text) && (podium || list || schedule)) {
            if (location == null) return Optional.of(Reply.facts("你说的“国内”是指哪个国家或地区？", NEEDS_DETAILS));
            country = location;
        }
        if (race == null) return Optional.of(calendarList(text, owner, requestId, today, country, context));
        if (podium && !weather && !advice && !raceWideResult(text, race)) {
            var resolved = unresolved.get();
            if (resolved.isPresent()) return resolved;
        }

        String distance = distance(text);
        Integer year = year(text, today);
        // A visitor asking without a year means the newest finished edition. Its lookup may start too: the first
        // question after a race rarely names the year. The search budget and the failure cooldown still apply.
        boolean fillOfficialResults = podium && (owner || updates != null);
        boolean refresh = owner && text.contains("刷新");
        var podiumResult = !podium ? null : country == null
                ? marathons.podium(race, year, category(text), distance, fillOfficialResults, refresh)
                : marathons.podium(race, year, category(text), distance, fillOfficialResults, refresh, country);
        String podiumText = podiumResult == null ? "" : MarathonAnswerText.podium(podiumResult, country, category(text));
        var podiumOutcome = podiumResult == null ? NOT_REQUESTED : outcome(podiumResult.status());
        if (!podiumText.isEmpty() && !(advice || weather || schedule)) {
            return Optional.of(Reply.facts(podiumText, podiumOutcome));
        }

        var providedDate = DATE.matcher(text);
        boolean hasDate = providedDate.find();
        String selectedMonth = hasDate ? null : month(text, today);
        CalendarResult calendar = country == null
                ? marathons.calendar(null, selectedMonth, distance, null, race, false, false)
                : marathons.calendar(null, selectedMonth, distance, null, race, false, country);
        var entries = calendar.events().stream()
                .filter(entry -> year == null || hasDate || podium || entry.event().year() == year)
                .toList();
        String content = podiumText.isEmpty() ? "" : podiumText + "\n\n";
        content += MarathonAnswerText.calendar(calendar, entries, distance, clock.instant());
        var calendarOutcome = outcome(calendar.status());
        var outcome = podiumResult == null
                ? (entries.isEmpty() && calendarOutcome == SOURCED ? NO_EVIDENCE : calendarOutcome) : podiumOutcome;
        if (updates != null && schedule && !podium && needsScheduleLookup(text, plan)) {
            var fallback = scheduleFallback(text, race, year, distance, entries, owner);
            if (fallback != null) {
                content += "\n\n" + fallback.content();
                outcome = outcome == SOURCED && fallback.outcome() != SOURCED ? PARTIAL : fallback.outcome();
            }
        }

        AdviceContext planned = context.withChatHints(message);
        CalendarEntry raceEntry = entries.size() == 1 ? entries.getFirst() : null;
        if (statedRace != null && raceEntry == null) {
            return Optional.of(new RacePreparation(race, statedRace.date())
                    .reply(content + "\n按你提供的日期准备比赛。", statedRace.city()));
        }
        if (statedRace != null && !statedRace.date().equals(raceEntry.event().raceDate())) {
            content += "\n\n你提供的参赛日期 " + statedRace.date() + " 与赛历不一致，请核对届次和项目。";
            return Optional.of(new Reply(content, "", true, AdviceContext.NONE, "", false, NEEDS_DETAILS));
        }
        if (raceEntry != null && advice && !podium && !matches(TRAINING_WEATHER, text)
                && (statedRace != null || !weather && !hasDate && !schedule)
                && raceEntry.daysUntilRace() >= 0 && raceEntry.daysUntilRace() <= 6) {
            return Optional.of(new RacePreparation(race, raceEntry.event().raceDate()).reply(content, raceEntry.event().city())
                    .forRace(raceEntry.event(), distance, clock));
        }
        var weatherPlan = weatherPlan(text, weather, distance, planned, raceEntry);
        if (raceEntry == null) {
            return Optional.of(new Reply(content, "", advice, weatherPlan.context(), weatherPlan.note(), false, outcome));
        }

        var event = raceEntry.event();
        LocalDate stated = hasDate ? parseDate(providedDate, event.raceDate().getYear()) : null;
        if (stated == null && !weatherPlan.training() && context.runningAt() != null && participation) {
            stated = context.runningAt().toLocalDate();
        }
        if (stated != null && !stated.equals(event.raceDate())) {
            content += "\n\n你提供的参赛日期 " + stated + " 与赛历日期 " + event.raceDate() + " 不一致，请核对届次与项目。";
        }
        String modelContext = "Race edition: " + raceEntry.name() + "; calendar date: " + event.raceDate()
                + "; schedule status: " + event.status() + "; days until event: " + raceEntry.daysUntilRace()
                + "; distances: " + event.distances() + ".";
        var reply = new Reply(content, modelContext, advice, weatherPlan.context(), weatherPlan.note(), false, outcome);
        return Optional.of(weatherPlan.training() ? reply : reply.forRace(event, distance, clock));
    }

    private Reply calendarList(String text, boolean owner, String requestId, LocalDate today,
                               RaceCountry country, AdviceContext context) {
        String month = month(text, today);
        Integer year = year(text, today);
        String distance = distance(text);
        boolean featured = matches(FEATURED, text);
        // The UI sends its weather city on every turn, even for a worldwide calendar question.
        boolean nearby = text.contains("附近") || text.contains("本地") || text.contains("同城") || text.contains("周边");
        String place = locality(text);
        String locality = place == null && nearby && country == null ? context.city() : place;
        if (nearby && locality == null) return Reply.facts("想查哪个城市附近的比赛？", NEEDS_DETAILS);
        if ("invalid".equals(month)) return Reply.facts("请提供有效的比赛月份。", NEEDS_DETAILS);
        LocalDate from = today;
        LocalDate to = today.plusMonths(3).minusDays(1);
        if (month != null) {
            var selected = YearMonth.parse(month);
            from = selected.atDay(1);
            to = selected.atEndOfMonth();
        } else if (year != null) {
            from = LocalDate.of(year, 1, 1);
            to = LocalDate.of(year, 12, 31);
        }
        if (to.isBefore(today)) return Reply.facts("该时段已经结束，请指定未来的比赛月份或年份。", NEEDS_DETAILS);
        if (from.isBefore(today)) from = today;
        var window = new MarathonCalendar.Window(from, to);
        var calendar = marathons.calendarList(locality, distance, featured, country, window);
        var entries = calendar.events();
        var now = clock.instant();
        boolean recommend = text.contains("值得") || text.contains("推荐") || text.contains("报名");
        boolean gap = entries.isEmpty() || calendar.status() == Status.PARTIAL || MarathonAnswerText.stale(calendar, now)
                || recommend && entries.stream().noneMatch(entry -> entry.daysUntilRegistrationDeadline() != null
                        && entry.daysUntilRegistrationDeadline() >= 0);
        var outcome = outcome(calendar.status());
        MarathonUpdates.Answer supplement = null;
        if (gap && updates != null && outcome != NEEDS_DETAILS) {
            // A weather/profile location or free-form address must never become an external query.
            if (locality == null || locality.equals(place) && marathons.locations().contains(place)) {
                var query = CalendarDiscovery.query(window, place, country, featured, project(text), entries, recommend);
                supplement = updates.answerWithEvidence(query, owner, requestId);
                outcome = entries.isEmpty() ? supplement.outcome() : PARTIAL;
            }
        }
        String content = MarathonAnswerText.calendarList(window, calendar, distance, country, now, recommend, supplement);
        var plan = weatherPlan(text, matches(WEATHER, text), distance, context.withChatHints(text), null);
        return new Reply(content, "", matches(ADVICE, text), plan.context(), plan.note(), false, outcome);
    }

    private static EvidenceOutcome outcome(Status status) {
        return switch (status) {
            case READY -> SOURCED;
            case PARTIAL -> PARTIAL;
            case AMBIGUOUS, INVALID -> NEEDS_DETAILS;
            case UNAVAILABLE -> DEGRADED;
            default -> NO_EVIDENCE;
        };
    }

    private Optional<Reply> narrative(String text, boolean advice, boolean owner) {
        var raceIds = raceEvidence == null ? java.util.Set.<String>of() : raceEvidence.raceIdsInQuestion(text);
        if (raceIds.isEmpty() && matches(COURSE_TOPIC, text)) {
            var races = mentionedRaces(text);
            if (races.size() == 1) {
                return marathons.series().stream().filter(item -> item.name().equals(races.getFirst())).findFirst()
                        .flatMap(series -> courseFallback(text, series, owner));
            }
        }
        if (raceEvidence == null) return Optional.empty();
        if (raceIds.isEmpty()) {
            return !advice && matches(RACE_WORD, text)
                    ? Optional.of(Reply.facts("目前没有匹配这场赛事的已核对公开资料。", NO_EVIDENCE))
                    : Optional.empty();
        }
        if (raceIds.size() > 1) return Optional.of(Reply.facts("请指定一场赛事查询赛道或采访资料。", NEEDS_DETAILS));
        Integer requestedYear = year(text, LocalDate.now(clock.withZone(CHINA)));
        String raceId = raceIds.iterator().next();
        MarathonEvidenceIndex.Kind kind = matches(INTERVIEW_TOPIC, text)
                ? MarathonEvidenceIndex.Kind.INTERVIEW
                : matches(COURSE_TOPIC, text) ? MarathonEvidenceIndex.Kind.COURSE_GUIDE
                : MarathonEvidenceIndex.Kind.RACE_REPORT;
        String requestedDistance = distance(text);
        var sources = raceEvidence.search(text, raceId, requestedYear, kind,
                requestedDistance == null ? null : Distance.valueOf(requestedDistance));
        if (kind == MarathonEvidenceIndex.Kind.INTERVIEW) {
            var role = PODIUM_ROLE.matcher(text);
            if (role.find()) {
                String requested = role.group();
                sources = sources.stream().filter(match -> match.text().contains(requested)).toList();
            }
        }
        if (sources.isEmpty()) {
            if (kind == MarathonEvidenceIndex.Kind.COURSE_GUIDE) {
                var series = marathons.series().stream().filter(item -> item.seriesId().equals(raceId)).findFirst();
                if (series.isPresent()) return courseFallback(text, series.orElseThrow(), owner);
            }
            return Optional.of(Reply.facts("目前没有匹配该届次和主题的已核对公开资料。", NO_EVIDENCE));
        }
        String passages = sources.stream().map(match -> {
            var citation = match.citation();
            return "- " + citation.year() + " 届 · " + match.text() + "\n  出处 " + citation.publisher()
                    + "《" + citation.title() + "》 · " + citation.publishedAt() + " · " + citation.url();
        }).collect(java.util.stream.Collectors.joining("\n\n"));
        return Optional.of(new Reply("已核对的公开赛事资料\n\n" + passages, passages,
                false, AdviceContext.NONE, "", true, SOURCED));
    }

    private MarathonUpdates.Answer scheduleFallback(String text, String race, Integer year, String distance,
                                    List<CalendarEntry> entries, boolean owner) {
        var fields = EnumSet.noneOf(MarathonUpdates.Fact.class);
        Event event = entries.size() == 1 ? entries.getFirst().event() : null;
        if (text.contains("报名") && matches(REGISTRATION_OPEN_QUESTION, text)) {
            fields.add(MarathonUpdates.Fact.REG_OPEN);
        }
        if (text.contains("报名") && text.contains("截止") && (event == null || event.regDeadline() == null)) {
            fields.add(MarathonUpdates.Fact.REG_DEADLINE);
        }
        if (matches(GUN_TIME_QUESTION, text)
                && (event == null || distance == null && event.startTimes().isEmpty()
                    || distance != null && !event.startTimes().containsKey(Distance.valueOf(distance)))) {
            fields.add(MarathonUpdates.Fact.START_TIME);
        }
        if (event == null && !text.contains("报名") && matches(OFFICIAL_SCHEDULE, text)) {
            fields.add(MarathonUpdates.Fact.RACE_DATE);
        }
        if (fields.isEmpty()) return null;
        var series = marathons.series().stream().filter(item -> item.name().equals(race)).findFirst().orElse(null);
        if (series == null || series.officialHosts().isEmpty()) return null;
        int edition = year != null ? year : event != null ? event.year() : LocalDate.now(clock.withZone(CHINA)).getYear();
        var query = new MarathonUpdates.Query(MarathonUpdates.Kind.SCHEDULE, race, edition, null, null,
                project(text), series.aliases(), series.officialHosts(), fields);
        return updates.answerWithEvidence(query, owner, null);
    }

    private Optional<Reply> courseFallback(String text, Series series, boolean owner) {
        if (updates == null || series.officialHosts().isEmpty()) return Optional.empty();
        LocalDate today = LocalDate.now(clock.withZone(CHINA));
        Integer requestedYear = year(text, today);
        var query = new MarathonUpdates.Query(MarathonUpdates.Kind.COURSE, series.name(),
                requestedYear == null ? today.getYear() : requestedYear, null, null, project(text),
                series.aliases(), series.officialHosts(), EnumSet.of(MarathonUpdates.Fact.COURSE_NOTE));
        return Optional.of(Reply.facts(updates.answerWithEvidence(query, owner, null)));
    }

    public Optional<Reply> resolvePublicRace(PublicRaceNeed need, String message, boolean owner, String requestId) {
        String text = Normalizer.normalize(message, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        var races = mentionedRaces(text);
        if (races.size() != 1) return Optional.empty();
        LocalDate today = LocalDate.now(clock.withZone(CHINA));
        if (need == PublicRaceNeed.LINEUP) {
            return updates == null ? Optional.empty() : raceUpdate(text, owner, requestId, today, MarathonUpdates.Kind.LINEUP, races);
        }
        String name = races.getFirst();
        String distance = distance(text);
        var calendar = marathons.calendar(null, null, distance, null, name, false, false);
        Integer edition = year(text, today);
        var entries = calendar.events().stream().filter(entry -> entry.daysUntilRace() >= 0 && entry.daysUntilRace() <= 6)
                .filter(entry -> edition == null || entry.event().year() == edition).toList();
        if (entries.size() != 1) return Optional.empty();
        var event = entries.getFirst().event();
        var stated = DATE.matcher(text);
        if (stated.find() && !event.raceDate().equals(parseDate(stated, event.year()))) return Optional.empty();
        return Optional.of(new RacePreparation(name, event.raceDate())
                .reply(MarathonAnswerText.calendar(calendar, entries, distance, clock.instant()), event.city()).forRace(event, distance, clock));
    }

    private Optional<Reply> update(String text, boolean owner, String requestId) {
        LocalDate today = LocalDate.now(clock.withZone(CHINA));
        // Exact public names and relative days are resolved on the host even when the classifier times out.
        var win = PUBLIC_WIN.matcher(text.strip());
        if (win.matches()) {
            int days = switch (win.group(2)) { case "今天" -> 0; case "昨天" -> 1; default -> 2; };
            var date = today.minusDays(days);
            return Optional.of(athleteResult(new AthleteResultRouter.Request(win.group(1), date, date, null, null,
                    AthleteResultRouter.Field.RANK), owner, requestId));
        }
        var recent = RECENT_ATHLETE.matcher(text.strip());
        if (recent.matches()) {
            String name = recent.group(1);
            LocalDate from = text.contains("本月") || text.contains("这个月") ? today.withDayOfMonth(1) : today.minusDays(29);
            String project = project(text);
            var local = marathons.athlete(name).stream().filter(row -> !row.raceDate().isBefore(from))
                    .filter(row -> project == null || project.equals(project(row.distance()))).toList();
            if (!local.isEmpty()) return Optional.of(Reply.facts(MarathonAnswerText.athlete(local, from + " 至 " + today), SOURCED));
            return Optional.of(Reply.facts(updates.answerWithEvidence(new MarathonUpdates.Query(MarathonUpdates.Kind.ATHLETE_RESULT,
                    name, today.getYear(), from, today, project, List.of(), List.of()), owner, requestId)));
        }
        var athlete = UPCOMING_ATHLETE.matcher(text.strip());
        if (athlete.matches()) {
            String name = athlete.group(1);
            if (name.matches(".*(?:[我你他她它们谁]|同事|同学|朋友|队友|跑友|家人|孩子|姓名|名字).*")) return Optional.empty();
            String when = athlete.group(2);
            LocalDate first = switch (when) {
                case "明天" -> today.plusDays(1);
                case "后天" -> today.plusDays(2);
                default -> today;
            };
            LocalDate last = when.startsWith("下一") ? first.plusDays(30) : first;
            return Optional.of(Reply.facts(updates.answerWithEvidence(new MarathonUpdates.Query(MarathonUpdates.Kind.ATHLETE,
                    name, first.getYear(), first, last, null, List.of(), List.of()), owner, requestId)));
        }

        if (matches(WEATHER, text) || matches(ADVICE, text)) return Optional.empty();
        MarathonUpdates.Kind kind;
        if (matches(ELITE_LINEUP, text)) {
            if (matches(PODIUM_QUESTION, text) || text.contains("成绩") || text.contains("获奖")) return Optional.empty();
            kind = MarathonUpdates.Kind.LINEUP;
        } else if (matches(REGISTRATION_DATA, text)) {
            kind = MarathonUpdates.Kind.REGISTRATION;
        } else {
            return Optional.empty();
        }

        return raceUpdate(text, owner, requestId, today, kind, mentionedRaces(text));
    }

    private Optional<Reply> raceUpdate(String text, boolean owner, String requestId, LocalDate today,
                                       MarathonUpdates.Kind kind, List<String> races) {
        if (races.size() > 1) {
            return Optional.of(Reply.facts("请指定一个赛事。候选赛事有：" + String.join("、", races) + "。", NEEDS_DETAILS));
        }
        var namedEvent = NAMED_EVENT.matcher(text.strip());
        String race = races.isEmpty() ? (namedEvent.find() ? namedEvent.group(1) : null) : races.getFirst();
        if (race == null || races.isEmpty()
                && race.matches(".*(?:[我你他她它]|这些|哪些|热门|那场|这场|那届|所有|几场|国内|全国|同事|朋友|姓名|查|想了解).*")) {
            return Optional.of(Reply.facts("请提供要查的马拉松赛事名称和届次。", NEEDS_DETAILS));
        }
        var series = races.isEmpty() ? null : marathons.series().stream()
                .filter(candidate -> candidate.name().equals(race)).findFirst().orElse(null);
        Integer edition = year(text, today);
        String distance = distance(text);
        if (edition == null && kind == MarathonUpdates.Kind.LINEUP && text.contains("今天")) {
            edition = today.getYear();
        }
        if (edition == null && series != null) {
            edition = marathons.calendar(null, null, distance, 1, race, false, false).events().stream()
                    .findFirst().map(entry -> entry.event().year()).orElse(today.getYear());
        }
        var fields = EnumSet.noneOf(MarathonUpdates.Fact.class);
        if (kind == MarathonUpdates.Kind.REGISTRATION) {
            if (text.contains("中签率") || text.contains("抽签概率")) fields.add(MarathonUpdates.Fact.LOTTERY_RATE);
            if (text.contains("预报名") || text.contains("多少人报名") || text.contains("报名人数") || text.contains("报名多少")) {
                fields.add(MarathonUpdates.Fact.APPLICATIONS);
            }
            if (text.contains("名额") || text.contains("规模")) fields.add(MarathonUpdates.Fact.CAPACITY);
            if (text.contains("实际参赛") || text.contains("实际起跑")) fields.add(MarathonUpdates.Fact.STARTERS);
        }
        var query = new MarathonUpdates.Query(kind, race, edition == null ? today.getYear() : edition,
                null, null, project(text), series == null ? List.of() : series.aliases(),
                series == null ? List.of() : series.officialHosts(), fields);
        return Optional.of(Reply.facts(updates.answerWithEvidence(query, owner, requestId)));
    }

    private Reply athleteResult(AthleteResultRouter.Request request, boolean owner, String requestId) {
        var series = request.race() == null ? null : marathons.series().stream()
                .filter(item -> Stream.concat(Stream.of(item.name()), item.aliases().stream())
                        .anyMatch(name -> raceText(name).equals(raceText(request.race())))).findFirst().orElse(null);
        String race = series == null ? request.race() : series.name();
        var fields = switch (request.field()) {
            case RANK -> Set.of(MarathonUpdates.Fact.RANK);
            case FINISH_TIME -> Set.of(MarathonUpdates.Fact.RESULT);
            case GUN_TIME -> Set.of(MarathonUpdates.Fact.GUN_TIME);
            case NET_TIME -> Set.of(MarathonUpdates.Fact.NET_TIME);
            case SUMMARY -> Set.of(MarathonUpdates.Fact.RANK, MarathonUpdates.Fact.RESULT);
        };
        if (request.field() != AthleteResultRouter.Field.GUN_TIME && request.field() != AthleteResultRouter.Field.NET_TIME) {
            var local = marathons.athlete(request.athlete()).stream()
                    .filter(row -> !row.raceDate().isBefore(request.from()) && !row.raceDate().isAfter(request.to()))
                    .filter(row -> request.project() == null || request.project().equals(project(row.distance())))
                    .filter(row -> race == null || raceText(race).equals(raceText(row.eventName())))
                    .toList();
            if (!local.isEmpty()) {
                String verdict = "";
                if (request.field() == AthleteResultRouter.Field.RANK && local.size() == 1 && request.from().equals(request.to())) {
                    verdict = local.getFirst().result().rank() == 1 ? "在该组别夺冠了。" : "在该组别没有夺冠。";
                }
                return Reply.facts(verdict + MarathonAnswerText.athlete(local, request.from().equals(request.to()) ? request.from().toString()
                        : request.from() + " 至 " + request.to()), SOURCED);
            }
        }
        return Reply.facts(updates.answerWithEvidence(new MarathonUpdates.Query(MarathonUpdates.Kind.ATHLETE_RESULT, request.athlete(),
                request.from().getYear(), request.from(), request.to(), request.project(),
                series == null ? List.of() : series.aliases(), series == null ? List.of() : series.officialHosts(),
                fields, race), owner, requestId));
    }

    static String project(String text) {
        String distance = distance(text.toLowerCase(Locale.ROOT));
        return distance == null ? null : project(Distance.valueOf(distance));
    }

    private static String project(Distance distance) {
        return distance == Distance.HALF_MARATHON ? "半马" : "全马";
    }

    private boolean raceWideResult(String text, String race) {
        String question = compact(text).replaceFirst("^(?:请问|帮我查一下|帮我查|查一下|查询|查|谁是)?"
                + "(?:昨天|上周末|上周|今年|去年|本届|上届|" + YEAR_TEXT + "年?)?", "");
        return marathons.series().stream().filter(series -> series.name().equals(race))
                .flatMap(series -> Stream.concat(Stream.of(series.name()), series.aliases().stream()))
                .map(MarathonChat::compact).filter(alias -> !alias.isEmpty() && question.startsWith(alias))
                .anyMatch(alias -> RACE_WIDE_RESULT.matcher(question.substring(alias.length())).matches());
    }

    private List<String> mentionedRaces(String text) {
        String compact = raceText(text);
        var namesByAlias = new LinkedHashMap<String, List<String>>();
        for (var race : marathons.series()) {
            Stream.concat(Stream.of(race.name()), race.aliases().stream()).map(MarathonChat::raceText).distinct()
                    .filter(alias -> alias.length() >= 2)
                    .forEach(alias -> namesByAlias.computeIfAbsent(alias, ignored -> new ArrayList<>()).add(race.name()));
        }
        var hits = new ArrayList<Mention>();
        namesByAlias.forEach((alias, names) -> {
            int start = compact.indexOf(alias);
            while (start >= 0) {
                hits.add(new Mention(names, start, start + alias.length()));
                start = compact.indexOf(alias, start + alias.length());
            }
        });
        hits.sort(Comparator.comparingInt(Mention::start).thenComparing(Comparator.comparingInt(Mention::end).reversed()));
        var names = new LinkedHashSet<String>();
        int longestStart = -1;
        int longestEnd = -1;
        for (var hit : hits) {
            if (hit.end() < longestEnd || hit.end() == longestEnd && hit.start() > longestStart) continue;
            longestStart = hit.start();
            longestEnd = hit.end();
            names.addAll(hit.names());
            if (names.size() >= 8) break;
        }
        return names.stream().limit(8).toList();
    }

    private String locality(String text) {
        String compact = compact(text);
        var known = marathons.locations().stream().filter(value -> {
            String alias = compact(value).replaceFirst("(省|市|自治区|特别行政区)$", "");
            return alias.length() >= 2 && compact.contains(alias);
        }).max(Comparator.comparingInt(String::length));
        if (known.isPresent()) return known.get();
        var explicit = EXPLICIT_CITY.matcher(text);
        if (explicit.find()) return explicit.group(1) == null ? explicit.group(2) : explicit.group(1);
        return null;
    }

    private static WeatherPlan weatherPlan(String text, boolean requested, String distance, AdviceContext planned,
                                           CalendarEntry race) {
        if (!requested) return new WeatherPlan(AdviceContext.NONE, "", false);
        if (matches(TRAINING_WEATHER, text) && !matches(RACE_WEATHER, text)) {
            var location = TRAINING_LOCATION.matcher(text);
            String city = location.find() ? location.group(1) : planned.city();
            return city == null
                    ? new WeatherPlan(AdviceContext.NONE, "请补充训练地点，以查询对应天气。", true)
                    : new WeatherPlan(new AdviceContext(city, planned.runningAt(), planned.goal(), planned.relativeTime()), "", true);
        }
        if (race == null) {
            return new WeatherPlan(AdviceContext.NONE, "请先确认比赛届次、地点和开跑时间，以查询比赛时段天气。", false);
        }
        var event = race.event();
        Distance project = distance == null
                ? event.distances().size() == 1 ? event.distances().getFirst() : null
                : Distance.valueOf(distance);
        LocalTime start = project == null ? null : event.startTimes().get(project);
        if (start != null && event.status() == EventStatus.CONFIRMED) {
            return new WeatherPlan(new AdviceContext(event.city(), event.raceDate().atTime(start)), "", false);
        }
        LocalDateTime userTime = planned.runningAt() == null ? explicitDateTime(text, event.raceDate().getYear())
                : planned.runningAt();
        if (userTime != null && userTime.toLocalDate().equals(event.raceDate())) {
            return new WeatherPlan(new AdviceContext(event.city(), userTime),
                    "天气查询采用你提供的时间 " + userTime + "。", false);
        }
        return new WeatherPlan(AdviceContext.NONE, "赛事开跑时间尚未确认，请补充具体项目或时间，以查询比赛时段天气。", false);
    }

    private static LocalDateTime explicitDateTime(String text, int defaultYear) {
        var dateMatch = DATE.matcher(text);
        if (!dateMatch.find()) return null;
        var date = parseDate(dateMatch, defaultYear);
        var time = DATE_TIME.matcher(text.substring(dateMatch.end()));
        if (date == null || !time.find()) return null;
        int hour = Integer.parseInt(time.group(2));
        String period = time.group(1);
        if (hour < 12 && period != null && List.of("下午", "傍晚", "晚上").contains(period)) hour += 12;
        int minute = time.group(3) == null ? time.group(4) == null ? 0 : 30 : Integer.parseInt(time.group(3));
        return hour < 24 ? date.atTime(hour, minute) : null;
    }

    private static LocalDate parseDate(Matcher date, int defaultYear) {
        try {
            String day = date.group(3) == null ? date.group(4) : date.group(3);
            return LocalDate.of(date.group(1) == null ? defaultYear : Integer.parseInt(date.group(1)),
                    monthNumber(date.group(2)), Integer.parseInt(day));
        } catch (DateTimeException exception) {
            return null;
        }
    }

    private static Integer year(String text, LocalDate today) {
        var matcher = YEAR.matcher(text);
        if (matcher.find()) return Integer.valueOf(matcher.group(1));
        if (text.contains("去年")) return today.getYear() - 1;
        if (text.contains("今年")) return today.getYear();
        if (text.contains("后年")) return today.getYear() + 2;
        return text.contains("明年") ? today.getYear() + 1 : null;
    }

    private static String month(String text, LocalDate today) {
        var iso = ISO_MONTH.matcher(text);
        if (iso.find()) return iso.group(1);
        var match = MONTH.matcher(text);
        if (match.find()) {
            int number = monthNumber(match.group(2));
            if (number < 1 || number > 12) return "invalid";
            Integer year = match.group(1) == null ? year(text, today) : Integer.valueOf(match.group(1));
            int inferredYear = number < today.getMonthValue() ? today.getYear() + 1 : today.getYear();
            return YearMonth.of(year == null ? inferredYear : year, number).toString();
        }
        if (text.contains("下个月") || text.contains("下月")) return YearMonth.from(today).plusMonths(1).toString();
        return text.contains("本月") || text.contains("这个月") ? YearMonth.from(today).toString() : null;
    }

    private static int monthNumber(String value) {
        if (Character.isDigit(value.charAt(0))) return Integer.parseInt(value);
        int tens = value.indexOf('十');
        String digits = "零一二三四五六七八九";
        if (tens == -1) return value.length() == 1 ? digits.indexOf(value.charAt(0)) : -1;
        if (tens > 1 || value.length() > tens + 2) return -1;
        int prefix = tens == 0 ? 1 : digits.indexOf(value.charAt(0));
        int suffix = value.length() == tens + 1 ? 0 : digits.indexOf(value.charAt(tens + 1));
        return prefix >= 0 && suffix >= 0 ? prefix * 10 + suffix : -1;
    }

    private static String distance(String text) {
        boolean half = text.contains("半马") || text.contains("半程") || text.contains("half marathon");
        boolean full = text.contains("全马") || text.contains("全程") || text.contains("full marathon");
        if (half == full) return null;
        return (half ? Distance.HALF_MARATHON : Distance.MARATHON).name();
    }

    static String category(String text) {
        boolean women = text.contains("女") || text.contains("women");
        boolean men = text.contains("男") || matches(MEN, text);
        return women == men ? null : women ? "Women" : "Men";
    }

    private static String compact(String value) {
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return COMPACT.matcher(normalized).replaceAll("");
    }

    private static String raceText(String text) {
        return compact(text).replace("的马拉松", "马拉松").replace("的半马", "半马").replace("的全马", "全马");
    }

    private static boolean matches(Pattern pattern, String text) {
        return pattern.matcher(text).find();
    }

    private static boolean needsScheduleLookup(String text, AdvicePlan plan) {
        boolean forecast = plan == null ? matches(WEATHER, text) : plan.forecastRequested();
        return !forecast || matches(SCHEDULE_DETAILS, text);
    }

    private record Mention(List<String> names, int start, int end) {}
    private record WeatherPlan(AdviceContext context, String note, boolean training) {}

    public enum EvidenceOutcome { SOURCED, PARTIAL, NO_EVIDENCE, DEGRADED, NEEDS_DETAILS, NOT_REQUESTED }

    public record RacePreparation(String race, LocalDate date) {
        private static final Pattern SPECIFIC_TRAINING_TOPIC = Pattern.compile(
                "补水|补给|饮食|早餐|吃|配速|热身|跑鞋|装备|减量|睡眠|休息|恢复|穿|碳水|能量胶|电解质|书里|书中");

        public boolean asksForNotice(String question, AdvicePlan plan) {
            return (matches(OFFICIAL_SCHEDULE, question) && needsScheduleLookup(question, plan))
                    || question.contains("通知") || question.contains("公告")
                    || question.contains("领物") || question.contains("检录") || question.contains("交通");
        }

        public String bookQuery(String question) {
            if (SPECIFIC_TRAINING_TOPIC.matcher(question).find()) return "马拉松赛前与比赛日 " + question;
            return "马拉松赛前一天减量、饮食、休息与装备，比赛日补水、能量补给与配速策略";
        }

        public String fallbackAdvice(Weather forecast) {
            StringBuilder advice = new StringBuilder("""
                    赛前一天：以休息或熟悉的轻量活动为主。备好号码布、穿惯的鞋袜和练习过的补给。根据最新公告倒推起床、交通和检录时间。

                    比赛日：早餐选长跑前能耐受的食物，前段按体感控制强度。""");
            if (forecast != null) {
                forecast.dailyForecasts().stream().filter(day -> date.equals(day.date())).findFirst().ifPresent(day -> {
                    if (day.maxTemperatureC() != null && day.maxTemperatureC() >= 28) {
                        advice.append("当天最高气温提示后程可能偏热。起跑时复核现场气温和预警，感觉吃力就提前降速，在补给站按口渴程度补水。");
                    }
                    if (day.maxPrecipitationProbability() != null && day.maxPrecipitationProbability() >= 50) {
                        advice.append("当天有降雨可能，备好候场防雨用品，经过湿滑弯道和补给站时放慢。");
                    }
                });
            }
            return advice.append("出现胸痛、头晕或意识异常时停跑，向现场医疗人员求助。").toString();
        }

        Reply reply(String facts, String city) {
            return new Reply(facts, "Race preparation for " + race + " on " + date
                    + ". Give practical steps separately for the day before and race day.",
                    true, AdviceContext.forRacePreparation(city, date), "", false, NOT_REQUESTED, this);
        }
    }

    public Reply preparationNotice(RacePreparation plan, boolean owner, String requestId) {
        if (updates == null) return Reply.facts("赛事动态查询未启用，请以组委会最新通知为准。", NOT_REQUESTED);
        var series = marathons.series().stream().filter(item -> item.name().equals(plan.race())).findFirst();
        var query = new MarathonUpdates.Query(MarathonUpdates.Kind.BRIEFING, plan.race(), plan.date().getYear(),
                plan.date().minusDays(7), plan.date(), null, series.map(Series::aliases).orElse(List.of()),
                series.map(Series::officialHosts).orElse(List.of()), Set.of());
        return Reply.facts(updates.answerWithEvidence(query, owner, requestId));
    }

    public record VerifiedRace(String city, LocalDate date, LocalTime start, LocalDate today) {
        ForecastRequest complete(AdvicePlan plan) {
            var request = plan.forecast();
            if (request == null || plan.reason() == AdvicePlan.Reason.CITY_REJECTED
                    || plan.reason() == AdvicePlan.Reason.AMBIGUOUS_CITY) return request;
            var source = plan.sources().get(AdvicePlan.Field.CITY);
            String location = source == AdvicePlan.Source.CURRENT ? request.city() : city;
            if (!location.replaceFirst("市$", "").equalsIgnoreCase(city.replaceFirst("市$", ""))) return request;
            boolean hasDay = plan.sources().get(AdvicePlan.Field.DAY) != null
                    && plan.sources().get(AdvicePlan.Field.DAY) != AdvicePlan.Source.UI;
            boolean hasTime = plan.sources().get(AdvicePlan.Field.TIME) != null
                    && plan.sources().get(AdvicePlan.Field.TIME) != AdvicePlan.Source.UI;
            var window = request.window() == ForecastRequest.Window.MORNING
                    ? ForecastRequest.Window.RACE_MORNING : request.window();
            var day = request.day() == ForecastRequest.Day.UNRESOLVED || hasDay
                    ? request.day() : ForecastRequest.Day.ABSOLUTE;
            var target = hasDay ? request.date() : date;
            boolean wantsStart = request.scope() == ForecastRequest.Scope.RACE_START && request.time() == null;
            boolean defaultStart = request.scope() == ForecastRequest.Scope.DEFAULT && !hasDay && !hasTime && start != null;
            if (wantsStart || defaultStart) {
                boolean sameDate = day != ForecastRequest.Day.UNRESOLVED && (!hasDay || date.equals(request.resolveDate(today)));
                boolean matchesStart = sameDate && start != null && (window == null || window.matchesStart(start));
                return new ForecastRequest(location, ForecastRequest.Kind.HOUR,
                        matchesStart ? ForecastRequest.Day.ABSOLUTE : ForecastRequest.Day.UNRESOLVED,
                        date, matchesStart ? start : null, null, null);
            }
            return new ForecastRequest(location, !hasDay && !hasTime ? ForecastRequest.Kind.DAY : request.kind(),
                    day, target, hasTime ? request.time() : null, window, request.period());
        }
    }

    public record Reply(String content, String modelContext, boolean adviceRequested, AdviceContext weatherContext,
                        String weatherNote, boolean narrativeRequested, EvidenceOutcome evidenceOutcome, RacePreparation preparation,
                        VerifiedRace verifiedRace) {
        public Reply(String content, String modelContext, boolean adviceRequested, AdviceContext weatherContext,
                     String weatherNote, boolean narrativeRequested, EvidenceOutcome outcome, RacePreparation preparation) {
            this(content, modelContext, adviceRequested, weatherContext, weatherNote, narrativeRequested, outcome, preparation, null);
        }

        private Reply forRace(Event event, String distance, Clock clock) {
            if (event.status() != EventStatus.CONFIRMED) return this;
            Distance project = distance == null
                    ? event.distances().size() == 1 ? event.distances().getFirst() : null
                    : Distance.valueOf(distance);
            var start = project == null ? null : event.startTimes().get(project);
            return new Reply(content, modelContext, adviceRequested, weatherContext, weatherNote, narrativeRequested,
                    evidenceOutcome, preparation, new VerifiedRace(event.city(), event.raceDate(), start,
                            LocalDate.now(clock.withZone(ZoneId.of(event.timezone())))));
        }

        public ForecastRequest forecast(AdvicePlan plan) {
            if (plan == null) return null;
            return verifiedRace == null ? plan.forecast() : verifiedRace.complete(plan);
        }

        public Reply(String content, String modelContext, boolean adviceRequested, AdviceContext weatherContext,
                     String weatherNote, boolean narrativeRequested, EvidenceOutcome outcome) {
            this(content, modelContext, adviceRequested, weatherContext, weatherNote, narrativeRequested, outcome, null);
        }

        public Reply(String content, String modelContext, boolean adviceRequested, AdviceContext weatherContext,
                     String weatherNote) {
            this(content, modelContext, adviceRequested, weatherContext, weatherNote, false, NOT_REQUESTED);
        }

        public boolean allowsAdvice(String advice) {
            return !matches(ADVICE_RACE_FACTS, Normalizer.normalize(advice, Normalizer.Form.NFKC));
        }

        public String weatherSummary(Weather forecast) {
            if (weatherContext.city() == null) return weatherNote;
            return weatherNote.isBlank() ? MarathonAnswerText.weather(forecast)
                    : weatherNote + "\n" + MarathonAnswerText.weather(forecast);
        }

        static Reply facts(String content, EvidenceOutcome outcome) {
            return new Reply(content, "", false, AdviceContext.NONE, "", false, outcome);
        }

        private static Reply facts(MarathonUpdates.Answer answer) {
            return facts(answer.content(), answer.outcome());
        }
    }
}
