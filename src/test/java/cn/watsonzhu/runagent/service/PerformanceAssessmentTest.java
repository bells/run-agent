package cn.watsonzhu.runagent.service;

import java.util.List;
import cn.watsonzhu.runagent.conversation.ChatHistory.Entry;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter.Decision;
import cn.watsonzhu.runagent.service.SiteChatRoute.Intent;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PerformanceAssessmentTest {
    private static final String NOTICE = "【赛事通知】测试甲，祝贺你完成2026示例半程马拉松，项目：半程马拉松，参赛号是：A88888，"
            + "枪声成绩：01:54:23，净成绩：01:54:00，此成绩仅供参考。可查成绩、证书和照片。https://example.org/test";
    private static final Decision ASSESS = new Decision(Intent.PERFORMANCE_ASSESSMENT, null, false, false, null, null);

    private static PerformanceAssessment.Plan plan(String input, String... history) {
        var entries = java.util.Arrays.stream(history).map(q -> new Entry("user", q)).toList();
        return PerformanceAssessment.resolve(ResultNotice.safe(input), ResultNotice.history(entries), ASSESS).orElseThrow();
    }

    @Test void redactsNoticeInEitherOrderAndNeverReusesAnAssistantGuess() {
        for (String question : List.of("对普通人来说怎么样？\n" + NOTICE, NOTICE + "\n对普通人来说怎么样？")) {
            assertThat(ResultNotice.safe(question)).contains("普通人", "净成绩 01:54:00", "枪声成绩 01:54:23")
                    .doesNotContain("测试甲", "A88888", "示例", "https", "证书");
            assertThat(plan(question).answer()).contains("大众", "5分24秒", "快6分");
        }
        var history = ResultNotice.history(List.of(new Entry("user", NOTICE, 42L), new Entry("assistant", "测试甲 00:10:00")));
        assertThat(history.getFirst().askedAt()).isEqualTo(42L);
        assertThat(history.getLast().content()).isEmpty();
        assertThat(PerformanceAssessment.resolve("那我什么水平", history, ASSESS).orElseThrow().answer()).contains("01:54:00");
        assertThat(ResultNotice.safe(NOTICE + "验证码123456")).isBlank();
    }

    @Test void usesCorrectClockAndNeverConfusesTargetsOrPaces() {
        assertThat(plan("半马枪声成绩01:55:12，如何").answer()).contains("枪声成绩", "01:55:12");
        assertThat(plan("半马净成绩01:54:00，枪声成绩01:54:23，按枪声算呢").answer()).contains("01:54:23");
        assertThat(plan("半马2小时整，算慢吗").answer()).contains("刚好达到两小时").doesNotContain("跑进");
        assertThat(plan("手表记录10公里，跑了52分钟，怎么样").answer()).contains("5分12秒");
        assertThat(plan("半马114分钟，什么水平").answer()).contains("01:54:00");
        assertThat(plan("半马刚破二，咋样").answer()).contains("恭喜").doesNotContain("/公里");
        for (String text : List.of("半马净成绩1:98:02", "半马枪声成绩01:50:00，净成绩01:54:00",
                "半马1:40:00，朋友1:35:00", "半马08:00发枪", "今天配速5:30/km，半马",
                "半马和全马，用时02:03:00", "净成绩01:45:00，什么水平")) {
            assertThat(plan(text).clarify()).as(text).isTrue();
        }
        for (String text : List.of("半马想跑到1小时54分，怎么练", "半马破二怎么练", "帮我查一下半马个人最佳",
                "2026重庆半马女子前三是谁", "半马目标1:50，怎么安排训练")) {
            assertThat(PerformanceAssessment.resolve(text, List.of(), null)).as(text).isEmpty();
        }
    }

    @Test void followsCorrectionsGoalsAndComparisonsButNotDifferentPeopleOrEvents() {
        assertThat(plan("同场能排第几", NOTICE).answer()).contains("同场", "分布", "01:54:00").doesNotContain("%");
        assertThat(plan("更正，净计时是1小时53分", NOTICE).answer()).contains("01:53:00", "5分21秒");
        var goal = plan("离1小时50分还差多少，接下来怎么练？", NOTICE, "更正，净计时是1小时53分");
        assertThat(goal.answer()).contains("还差3分", "5分13秒");
        assertThat(goal.training()).isTrue();
        assertThat(plan("离150还有多远", NOTICE).answer()).contains("还差4分");
        assertThat(plan("换成我朋友呢", NOTICE).clarify()).isTrue();
        assertThat(plan("那全马呢", NOTICE).clarify()).isTrue();
        assertThat(plan("那这成绩咋样", NOTICE, "聊聊跑鞋").clarify()).isTrue();
    }

    @Test void unsupportedRankingOrTruncatedProseNeverLeavesTheHost() {
        var plan = plan("半马1小时54分，业余跑者里怎么样");
        for (String claim : List.of("超过了90%的人。", "你排在前列。", "配速五分。", "看上去还")) {
            assertThat(PerformanceAssessment.supplement(plan, claim)).isEmpty();
        }
        assertThat(PerformanceAssessment.supplement(plan, "这体现了持续运动的能力。")).isNotEmpty();
    }
}
