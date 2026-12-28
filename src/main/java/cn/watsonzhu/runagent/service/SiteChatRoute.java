package cn.watsonzhu.runagent.service;

import java.text.Normalizer;
import java.util.List;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.conversation.ChatHistory;

/** Host routing decisions for the versioned website chat. */
public record SiteChatRoute(Intent intent, boolean forecast, boolean books, boolean visitorHistory,
                            boolean siteFeatures, boolean urgentInjury) {
    public enum Mode { OFF, WEATHER, FULL }
    public enum Intent {
        OWNER_ACTIVITY, PERSONAL_TRAINING_DECISION, RACE_AND_ATHLETE_INFO, GEAR_AND_METRICS, INJURY_AND_SCIENCE,
        PERFORMANCE_ASSESSMENT, OUT_OF_SCOPE, UNDETERMINED
    }

    private static final Pattern OTHER_SPORT = Pattern.compile("篮球|足球|排球|乒乓球|羽毛球|(?i:NBA|CBA|世界杯)");
    private static final Pattern RUNNING = Pattern.compile("跑步|跑量|跑鞋|跑者|配速|马拉松|半马|全马|晨跑|夜跑|间歇跑|长跑");
    private static final Pattern IMPLICIT_OWNER = Pattern.compile("^(?:最近|近期)(?:都)?去哪(?:里|儿)跑(?:步)?了[啊呢吗?。]*$");
    private static final Pattern OWNER = Pattern.compile(
            "站主|博主|站长|(?:网站|站点)(?:的)?(?:作者|主人|所有者)|(?i:\\bWatson\\b(?!\\s+Running\\b))");
    private static final Pattern RUN_HISTORY = Pattern.compile(
            "跑量|跑了|跑过|跑了多少|跑多少|跑几次|跑步(?:记录|次数)|训练(?:记录|情况|量)|配速|长距离|最长|路线|城市|明细|跑得(?:怎么样|如何)|个人最佳|最好成绩|(?i:\\bPB\\b)|跑步状态|去哪(?:里|儿).{0,4}跑");
    private static final Pattern MY_HISTORY = Pattern.compile(
            "^(?:请问|帮我查(?:一下)?|查一下)?\\s*(?:我(?:自己|的)?|本人)(?:最近|过去|今年|去年|上个?月|本月|上周|这周|跑步记录|训练记录|全马|半马|个人最佳|(?i:PB))[^，。？！?!]{0,32}$");
    private static final Pattern ADVICE = Pattern.compile(
            "训练建议|怎么训练|怎么练|如何练|训练计划|备赛|准备|热身|补给|配速|减量|穿什么|怎么穿|装备|书籍|调整|注意什么|影响|原理"
                    + "|(?:适合|能否|能不能|可以|能跑).{0,10}(?:跑|训练|公里)");
    private static final Pattern WEATHER = Pattern.compile(
            "天气|预报(?!名)|气温|降温|体感温度|室外温度|下雨|降雨|降水|下雪|降雪|风力|风速|空气质量|湿度|(?i:\\bAQI\\b)"
                    + "|(?:现在|今天|今晚|明天|明早|明晚|后天|周末|周六周日).{0,16}(?:适合|能否|能不能|可以|能).{0,10}(?:跑|训练)");
    private static final Pattern FORECAST_TIME = Pattern.compile(
            "预报(?!名)|现在|当前|今天|今晚|明天|明早|明晚|后天|周末|周六周日|这周|下周|会不会|几度"
                    + "|天气(?:怎么样|如何)(?:[啊呢吗，,。？！?!]|\\s*$)");
    private static final Pattern TRAINING_PLAN = Pattern.compile(
            "备赛|训练计划|制定.{0,8}计划|准备.{0,12}(?:半马|全马|马拉松)|(?:半马|全马|马拉松).{0,12}(?:怎么|如何)准备");
    private static final Pattern TRAINING_ADVICE = Pattern.compile(
            "训练建议|(?:怎么|怎样|如何)(?:练|训练|安排|调整|提高)|给.{0,6}(?:建议|计划)"
                    + "|(?:要不要|该不该|需不需要).{0,8}(?:跑量|训练|配速|课表)");
    private static final Pattern SCIENCE = Pattern.compile(
            "疼|膝痛|脚痛|足底痛|刺痛|受伤|伤病|扭伤|拉伤|肿胀|黑指甲|髂胫束|筋膜炎|拉伸|热身|恢复|补给|碳水");
    private static final Pattern URGENT = Pattern.compile(
            "(?:持续|反复|一直|好几天|突然|剧烈|越来越|不能负重|无法负重).{0,12}(?:疼|痛|肿|受伤|扭伤|拉伤)"
                    + "|(?:疼|痛|肿).{0,12}(?:持续|了好几天|了[两三四五六七八九十0-9]+天|越来越|不能负重|无法负重)"
                    + "|疑似.{0,8}(?:骨折|扭伤|拉伤|急性)|(?:摔|扭|崴|听到.{0,4}响).{0,8}(?:肿|无法走|不能走|不能负重)"
                    + "|(?:刚|跑步时).{0,8}(?:崴脚|扭了|扭伤|拉伤)");
    private static final Pattern GEAR = Pattern.compile(
            "跑鞋|碳板|鞋款|手表|装备|心率漂移|乳酸阈值|步频|步幅|训练负荷|有氧解耦|(?i:\\b(?:ATL|CTL|TSB|VO2max)\\b)");
    private static final Pattern SITE = Pattern.compile("run\\.watsonzhu\\.cn|run[- ]?agent|watson running|这个网站|这个站点|这个助手|站点看板|跑步之旅",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern FUNCTION = Pattern.compile("功能|怎么用|如何用|哪里|在哪|怎么看|什么|可以|能做|入口|打开");
    private static final Pattern RACE = Pattern.compile(
            "赛历|中签率|破三.{0,6}(?:排名|人数|统计)|参赛阵容|(?:(?:马拉松|半马|全马|赛事).{0,15}"
            + "|(?:上马|北马|广马|厦马|杭马|汉马|成马|宁马|锡马|深马|重马)的?.{0,8})(?:报名|开跑|开赛|赛道|冠军|领奖台|战报|何时|几号)"
            + "|(?:张水华|大正|管油胜|贾俄仁加|何杰).{0,12}(?:最新|最近|近期|成绩|战报|动态|下一|夺冠|拿冠军|拿第一)");
    // A question that opens with a reference to what was said before has no topic of its own to search for.
    private static final Pattern REFERS_BACK = Pattern.compile(
            "^(?:那|那么|这|这个|这种|这样|它|其|同样|也|还有|再说|再问|另外|换成|改(?:成|为)|如果|要是|不然|否则|相比|为什么|所以"
                    + "|但是|可是|不过|还是|继续|接着|上面|前面|刚才|对应的|相应的)");
    private static final Pattern SHORT_TOPIC_QUESTION = Pattern.compile("[^，。？！?!,.]{2,20}呢[？?。]?");

    public static SiteChatRoute detect(String message) {
        String text = Normalizer.normalize(message, Normalizer.Form.NFKC).strip();
        boolean advice = ADVICE.matcher(text).find();
        // 训练原则中的天气词可能只描述场景。先区分一般性建议和具体预报，减少无关的定位请求。
        boolean forecast = WEATHER.matcher(text).find()
                && (!advice || FORECAST_TIME.matcher(text).find());
        boolean science = SCIENCE.matcher(text).find();
        boolean urgent = URGENT.matcher(text).find();
        boolean site = SITE.matcher(text).find() && FUNCTION.matcher(text).find();
        boolean visitorHistory = MY_HISTORY.matcher(text.replaceFirst("[。？！?!]$", "")).matches()
                && RUN_HISTORY.matcher(text).find() && !ADVICE.matcher(text).find();
        Intent intent;
        if (urgent) intent = Intent.INJURY_AND_SCIENCE;
        else if (OTHER_SPORT.matcher(text).find() && !RUNNING.matcher(text).find() && !forecast && !site)
            intent = Intent.OUT_OF_SCOPE;
        else if (IMPLICIT_OWNER.matcher(text).matches()) intent = Intent.OWNER_ACTIVITY;
        else if (mentionsOwner(text) && (RUN_HISTORY.matcher(text).find() || SiteTrainingChat.mentionsPlace(text))) intent = Intent.OWNER_ACTIVITY;
        else if (site) intent = Intent.GEAR_AND_METRICS;
        else if (RACE.matcher(text).find()) intent = Intent.RACE_AND_ATHLETE_INFO;
        else if (forecast || TRAINING_PLAN.matcher(text).find()) intent = Intent.PERSONAL_TRAINING_DECISION;
        else if (science) intent = Intent.INJURY_AND_SCIENCE;
        else if (GEAR.matcher(text).find()) intent = Intent.GEAR_AND_METRICS;
        else intent = Intent.UNDETERMINED;
        return new SiteChatRoute(intent, forecast && !urgent, intent != Intent.OUT_OF_SCOPE && (!forecast || advice),
                visitorHistory && intent != Intent.OWNER_ACTIVITY, site && intent == Intent.GEAR_AND_METRICS, urgent);
    }

    /** The key of the prompt section written for this intent. */
    public static String promptKey(Intent intent) {
        return intent.name().toLowerCase(java.util.Locale.ROOT);
    }

    public static boolean asksTrainingAdvice(String message) {
        return TRAINING_PLAN.matcher(message).find() || TRAINING_ADVICE.matcher(message).find();
    }

    static boolean implicitOwner(String message) { return IMPLICIT_OWNER.matcher(message).matches(); }

    static boolean mentionsOwner(String message) { return OWNER.matcher(message).find(); }

    /**
     * The book search query. A follow-up carries the previous question, because alone it has too little to match:
     * 「那碳板呢？」finds nothing, while the two questions together reach the shoe chapters.
     */
    public static String bookQuery(String message, List<ChatHistory.Entry> history) {
        String previous = previousQuestion(message, history);
        return previous.isBlank() ? message : previous.strip() + "\n" + message;
    }

    /** Whether the question continues the previous user question, which is then the only thing that names its topic. */
    public static boolean refersBack(String message, List<ChatHistory.Entry> history) {
        return !previousQuestion(message, history).isBlank();
    }

    private static String previousQuestion(String message, List<ChatHistory.Entry> history) {
        String text = Normalizer.normalize(message, Normalizer.Form.NFKC).strip();
        boolean refersBack = REFERS_BACK.matcher(text).find() || SHORT_TOPIC_QUESTION.matcher(text).matches();
        return refersBack ? history.reversed().stream().filter(entry -> "user".equals(entry.role()))
                .map(ChatHistory.Entry::content).findFirst().orElse("") : "";
    }

    public SiteChatRoute withSemanticIntent(String message, Intent resolved, boolean needsForecast) {
        if (resolved == Intent.UNDETERMINED) return this;
        if (resolved == Intent.OUT_OF_SCOPE) return new SiteChatRoute(resolved, false, false, false, false, false);
        boolean weather = forecast || resolved == Intent.PERSONAL_TRAINING_DECISION && needsForecast;
        return new SiteChatRoute(resolved, weather, !weather || ADVICE.matcher(message).find(),
                visitorHistory, siteFeatures, urgentInjury);
    }

    public boolean needsClassification(Mode mode, boolean ruleOwner, boolean hasStats, boolean asksAdvice) {
        if (urgentInjury || siteFeatures || intent == Intent.OUT_OF_SCOPE || visitorHistory && (!ruleOwner || hasStats)) {
            return false;
        }
        if (ruleOwner) return !hasStats || asksAdvice;
        return mode != Mode.OFF || intent == Intent.UNDETERMINED || intent == Intent.RACE_AND_ATHLETE_INFO;
    }

    public boolean needsAthleteResultResolution() {
        return !forecast && (intent == Intent.UNDETERMINED || intent == Intent.RACE_AND_ATHLETE_INFO);
    }
}
