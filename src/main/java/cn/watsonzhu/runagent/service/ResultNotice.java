package cn.watsonzhu.runagent.service;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.conversation.ChatHistory.Entry;

/** Only the local parser sees the full notice. Keep the user's question separate from the sender's instructions. */
public final class ResultNotice {
    private ResultNotice() {}

    private static final Pattern NOTICE = Pattern.compile(
            "(?:参赛号|号码布|选手号)(?:码|是|为|[:：]|\\s|[A-Za-z0-9])|恭喜.{0,12}完赛|祝贺.{0,12}完成|成绩仅供参考|奖牌绶带|完赛短信|完赛通知|枪声成绩.{0,24}净成绩",
            Pattern.DOTALL);
    private static final Pattern FIELD = Pattern.compile(
            "【|\\[|姓名|号码|参赛号|选手号|恭喜|祝贺|完赛通知|净成绩|枪声成绩|证书|照片|组委会|感应区|仅供参考|https?://|\\d{7}|[a-zA-Z]\\d{3}");
    private static final Pattern SERVICE = Pattern.compile(
            "可查|查看|查询入口|点击|服务|短信|下载|绶带|奖牌|延迟|理解|解释权|领取|扫描|轻碰|感应|项目|号码布|电话|地址|身份证|[a-zA-Z]{2,}|@");
    private static final Pattern BOUNDARY = Pattern.compile(
            "[。!?;\\n]|(?=【)|(?<=\\d{2}:\\d{2}:\\d{2})\\s*");
    private static final Pattern PRIVATE_ID = Pattern.compile("参赛号|号码布|选手号|身份证|手机号");
    private static final Pattern SECRET = Pattern.compile("密码|凭据|验证码|密钥|令牌|坐标|轨迹|(?i:bearer|api.key|token|secret)");

    public static boolean matches(String text) {
        return NOTICE.matcher(text).find();
    }

    public static String safe(String text) {
        if (!matches(text)) return text;
        if (SECRET.matcher(text).find()) return "";
        String input = FinishResult.normalize(text);
        var facts = FinishResult.parse(input);
        StringBuilder question = new StringBuilder();
        // Never feed an unparsed notice or its recipient to a fallback classifier.
        for (String part : BOUNDARY.split(input)) {
            part = part.strip().replaceFirst("^,+", "");
            if (part.length() < 4 || part.length() > 120 || FIELD.matcher(part).find()
                    || SERVICE.matcher(part).find() || AdvicePlanner.withheld(part)) continue;
            // Keep unfamiliar phrasing outside the notification without requiring an evaluation keyword.
            if (part.matches(".*(?:马拉松|半马|全马).*") && !part.matches(".*(?:怎么|如何|水平|算|吗|呢).*")) continue;
            question.append(part).append('。');
        }
        if (PRIVATE_ID.matcher(input).find() && !facts.hasTime() && !facts.conflict()) {
            return "完赛通知（个人查分）";
        }
        return facts.summary() + (question.isEmpty() ? "" : "\n提问：" + question);
    }

    public static List<Entry> history(List<Entry> history) {
        var result = new ArrayList<Entry>(history.size());
        boolean notice = false;
        for (var entry : history) {
            if ("user".equals(entry.role())) notice = matches(entry.content());
            if (notice && "assistant".equals(entry.role())) result.add(new Entry(entry.role(), ""));
            else result.add(new Entry(entry.role(), safe(entry.content()), entry.askedAt()));
        }
        return List.copyOf(result);
    }
}
