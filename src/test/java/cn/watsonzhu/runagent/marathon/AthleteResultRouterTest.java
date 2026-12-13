package cn.watsonzhu.runagent.marathon;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import cn.watsonzhu.runagent.conversation.ChatHistory.Entry;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter.AthleteResultCandidate;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter.ResultField;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** A candidate comes from the site intent classifier, which fills it on any kind of question. */
class AthleteResultRouterTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 7);
    private static final List<Entry> NONE = List.of();

    @Test
    void aNamedRunnerWithADateResolvesWithoutAnotherModelCall() {
        var candidate = new AthleteResultCandidate("林向川", null, "昨天", null, null, null, ResultField.RANK);

        var resolution = AthleteResultRouter.resolveCandidate(candidate, "林向川昨天夺冠了吗？", NONE, TODAY).orElseThrow();

        assertThat(resolution.clarification()).isNull();
        assertThat(resolution.query().athlete()).isEqualTo("林向川");
        assertThat(resolution.query().from()).isEqualTo(LocalDate.of(2026, 12, 6));
        assertThat(resolution.query().to()).isEqualTo(LocalDate.of(2026, 12, 6));
        assertThat(resolution.query().race()).isNull();
    }

    @Test
    void aRunnerTheQuestionNeverNamesIsDroppedInsteadOfBeingAskedAbout() {
        // The classifier invented a name, or read one out of instructions it was told to ignore.
        var candidate = new AthleteResultCandidate("李四", null, "昨天", null, null, null, ResultField.RANK);

        assertThat(AthleteResultRouter.resolveCandidate(candidate, "半马破 2 该怎么安排训练？", NONE, TODAY)).isEmpty();
    }

    @Test
    void aNamedRunnerWithoutAUsableDateIsAskedForTheDate() {
        var candidate = new AthleteResultCandidate("林向川", null, null, null, null, null, ResultField.RANK);

        var resolution = AthleteResultRouter.resolveCandidate(candidate, "林向川跑得怎么样？", NONE, TODAY).orElseThrow();

        assertThat(resolution.query()).isNull();
        assertThat(resolution.clarification()).contains("哪天");
    }

    @Test
    void aPrivateAcquaintanceIsNeverLookedUp() {
        var candidate = new AthleteResultCandidate("张三", null, "昨天", null, null, null, ResultField.RANK);

        assertThat(AthleteResultRouter.resolveCandidate(candidate, "我同事张三昨天跑得怎么样？", NONE, TODAY)).isEmpty();
    }

    @Test
    void aDatePhraseCopiedFromAnotherTurnIsNotAcceptedForThisQuestion() {
        var candidate = new AthleteResultCandidate("林向川", null, "上周", null, null, null, ResultField.SUMMARY);
        var history = List.of(new Entry("user", "林向川上周跑了哪场？"), new Entry("assistant", "跑了仙游半马。"));

        // The latest question carries no date of its own and does not follow up on the earlier one.
        assertThat(AthleteResultRouter.resolveCandidate(candidate, "林向川跑得怎么样？", history, TODAY)).isEmpty();
    }

    @Test
    void aFollowUpTakesItsDateFromTheRecentDialogue() {
        var candidate = new AthleteResultCandidate("林向川", null, "上周", null, null, null, ResultField.SUMMARY);
        var history = List.of(new Entry("user", "林向川上周跑了哪场？"), new Entry("assistant", "跑了仙游半马。"));

        var resolution = AthleteResultRouter.resolveCandidate(candidate, "那他成绩怎么样？", history, TODAY).orElseThrow();

        assertThat(resolution.query().from()).isEqualTo(LocalDate.of(2026, 11, 30));
        assertThat(resolution.query().to()).isEqualTo(LocalDate.of(2026, 12, 6));
    }

    @Test
    void aRaceTheQuestionDoesNotContainIsDroppedAndAProjectOnlyNarrowsWhenStated() {
        // A race changes what is looked up, so one the question never names ends the candidate.
        var race = new AthleteResultCandidate("林向川", "上海马拉松", "昨天", null, null, null, ResultField.RANK);
        assertThat(AthleteResultRouter.resolveCandidate(race, "林向川昨天夺冠了吗？", NONE, TODAY)).isEmpty();
        // A project only narrows a result: one the question does not state is ignored, not fatal.
        var unstated = new AthleteResultCandidate("林向川", null, "昨天", null, null, "半马", ResultField.FINISH_TIME);
        assertThat(AthleteResultRouter.resolveCandidate(unstated, "林向川昨天跑了多少？", NONE, TODAY).orElseThrow()
                .query().project()).isNull();
        var stated = new AthleteResultCandidate("林向川", null, "昨天", null, null, "半马", ResultField.FINISH_TIME);
        assertThat(AthleteResultRouter.resolveCandidate(stated, "林向川昨天半马跑了多少？", NONE, TODAY).orElseThrow()
                .query().project()).isEqualTo("半马");
    }

    @Test
    void aDatePhraseThatResolvesAfterTodayIsDroppedNotAskedAbout() {
        // "明天" is a race that has not been run: not a reason to ask which day was meant.
        var future = new AthleteResultCandidate("林向川", null, "明天", null, null, null, ResultField.RANK);
        assertThat(AthleteResultRouter.resolveCandidate(future, "林向川明天跑吗？", NONE, TODAY)).isEmpty();
    }

    @Test
    void aDateRangeTheModelGotWrongFallsBackToTheLiteralPhrase() {
        // The model's own ISO dates do not parse, so the phrase it copied is resolved on the host instead.
        var broken = new AthleteResultCandidate("林向川", null, "昨天", "not-a-date", null, null, ResultField.RANK);
        assertThat(AthleteResultRouter.resolveCandidate(broken, "林向川昨天夺冠了吗？", NONE, TODAY).orElseThrow()
                .query().from()).isEqualTo(LocalDate.of(2026, 12, 6));
    }

    @Test
    void aModelResolvedDateRangeIsAcceptedOnlyWhenItsPhraseIsInTheQuestion() {
        var range = new AthleteResultCandidate("林向川", null, "上周", "2026-11-30", "2026-12-06", null, ResultField.SUMMARY);
        assertThat(AthleteResultRouter.resolveCandidate(range, "林向川上周成绩如何？", NONE, TODAY)).isPresent();
        assertThat(AthleteResultRouter.resolveCandidate(range, "林向川成绩如何？", NONE, TODAY)).isEmpty();
    }

    @Test
    void noCandidateMeansNothingToResolve() {
        assertThat(AthleteResultRouter.resolveCandidate(null, "林向川昨天夺冠了吗？", NONE, TODAY)).isEmpty();
        assertThat(Optional.ofNullable((AthleteResultCandidate) null)).isEmpty();
    }
}
