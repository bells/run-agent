package cn.watsonzhu.runagent.mcp;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import cn.watsonzhu.runagent.controller.PrivateChatController;
import cn.watsonzhu.runagent.evidence.AdviceContext;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService;
import cn.watsonzhu.runagent.marathon.MarathonChat;
import cn.watsonzhu.runagent.model.running.RunningSummary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = {"spring.ai.openai.api-key=synthetic-key", "run-agent.private-chat.enabled=true",
        "run-agent.private-training.enabled=true", "run-agent.public-api.enabled=true",
        "run-agent.legacy-api.enabled=false", "run-agent.private-chat.token=" + PrivateTrainingRouteTest.TOKEN})
class SiteChatHybridRouteTest {
    @Autowired ApplicationContext context;
    @MockitoBean ChatModel model;
    @MockitoBean McpRunningStatistics statistics;
    @MockitoBean RunningEvidenceService evidence;
    @MockitoBean MarathonChat marathons;

    @BeforeEach
    void modelOptions() {
        when(model.getOptions()).thenReturn(OpenAiChatOptions.builder().model("synthetic-model").build());
    }

    @Test
    void comparesFreshPublicSnapshotsBeforeTheModelSeesTheConversation() {
        var today = today();
        publicSummary(today.withDayOfYear(1), today);
        publicSummary(today.minusYears(1).withDayOfYear(1), today.minusYears(1));
        chat(Map.of("message", "和去年比呢", "history", List.of(
                Map.of("role", "user", "content", "今年站主已经跑了多少次"),
                Map.of("role", "assistant", "content", "跑了999次"))), false).jsonPath("$.content")
                .value(String.class, reply -> assertThat(reply).contains("去年同期", "跑步 8 次").doesNotContain("999"));
        verifyNoInteractions(marathons);
        verify(model, never()).call(any(Prompt.class));
    }

    @Test
    void semanticLineupRequestsReachThePublicRaceLookup() {
        String message = "上马这次都有哪些大咖要来？";
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"RACE_AND_ATHLETE_INFO","activity":null,"trainingAdvice":false,"forecast":false,"publicRaceNeed":"LINEUP"}
                """));
        when(marathons.resolvePublicRace(eq(cn.watsonzhu.runagent.service.SiteChatIntentRouter.PublicRaceNeed.LINEUP),
                eq(message), eq(false), anyString())).thenReturn(Optional.of(new MarathonChat.Reply(
                        "来自本届参赛名单", "", false, AdviceContext.NONE, "", false, MarathonChat.EvidenceOutcome.SOURCED)));
        chat(Map.of("message", message), false).jsonPath("$.content").isEqualTo("来自本届参赛名单")
                .jsonPath("$.evidence").doesNotExist();
        verifyNoInteractions(statistics);
    }

    @Test
    void bookEvidenceIsCollectedWhileTheClassifierRuns() throws InterruptedException {
        var retrievalStarted = new CountDownLatch(1);
        when(evidence.collect(anyString(), eq(AdviceContext.NONE))).thenAnswer(call -> {
            retrievalStarted.countDown();
            return RunningEvidenceService.Bundle.empty();
        });
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            // The classifier answers only once retrieval has started, which it can only do if they run side by side.
            assertThat(retrievalStarted.await(5, TimeUnit.SECONDS)).isTrue();
            return reply("""
                    {"intent":"INJURY_AND_SCIENCE","activity":null,"trainingAdvice":false,"forecast":false}
                    """);
        }).thenReturn(reply("放松跑有助于恢复。"));

        chat(Map.of("message", "跑完步第二天腿特别沉，正常吗？"), false).jsonPath("$.content")
                .isEqualTo("放松跑有助于恢复。");

        verify(evidence).collect("跑完步第二天腿特别沉，正常吗？", AdviceContext.NONE);
        verify(evidence, never()).collectForUndetermined(anyString(), any());
    }

    @Test
    void aPrefetchTheRouteLeavesUnusedFinishesOnItsOwn() throws InterruptedException {
        var retrievalStarted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var retrievalFinished = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        when(evidence.collect(anyString(), eq(AdviceContext.NONE))).thenAnswer(call -> {
            retrievalStarted.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException cancelled) {
                interrupted.set(true);
            } finally {
                retrievalFinished.countDown();
            }
            return RunningEvidenceService.Bundle.empty();
        });
        // A visitor asking about their own state is answered without the books while that retrieval is still running.
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"OWNER_ACTIVITY","activity":{"subject":"SELF","metric":"SUMMARY","period":"RECENT","periodText":"最近"},
                 "trainingAdvice":true,"forecast":false}
                """));

        chat(Map.of("message", "我最近跑步状态怎么样，该怎么调整？"), false);

        assertThat(retrievalStarted.await(5, TimeUnit.SECONDS)).isTrue();
        release.countDown();
        assertThat(retrievalFinished.await(5, TimeUnit.SECONDS)).isTrue();
        // Interrupted, the embedding call would fail and be logged as a retrieval failure nobody is waiting for.
        assertThat(interrupted).isFalse();
    }

    @Test
    void aRequestThatFailsStopsThePrefetchItStarted() throws InterruptedException {
        var retrievalFinished = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        when(evidence.collect(anyString(), eq(AdviceContext.NONE))).thenAnswer(call -> {
            try {
                new CountDownLatch(1).await(10, TimeUnit.SECONDS);
            } catch (InterruptedException cancelled) {
                interrupted.set(true);
            } finally {
                retrievalFinished.countDown();
            }
            return RunningEvidenceService.Bundle.empty();
        });
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"UNDETERMINED","activity":null,"trainingAdvice":false,"forecast":false}
                """));
        when(evidence.collectForUndetermined(null, AdviceContext.NONE)).thenThrow(new IllegalStateException("retrieval failed"));

        var controller = context.getAutowireCapableBeanFactory().createBean(PrivateChatController.class);
        WebTestClient.bindToController(controller).build().post().uri("/api/v1/chat")
                .bodyValue(Map.of("message", "把 running 翻译成中文")).exchange().expectStatus().is5xxServerError();

        assertThat(retrievalFinished.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(interrupted).isTrue();
    }

    @Test
    void aRaceWeekNeedAlignsAContradictingRaceIntent() {
        String message = "上马的赛道难不难，比赛日补给注意什么？";
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"RACE_AND_ATHLETE_INFO","activity":null,"trainingAdvice":false,"forecast":false,
                 "publicRaceNeed":"RACE_WEEK_PREPARATION"}
                """));
        when(marathons.resolvePublicRace(eq(cn.watsonzhu.runagent.service.SiteChatIntentRouter.PublicRaceNeed.RACE_WEEK_PREPARATION),
                eq(message), eq(false), anyString())).thenReturn(Optional.of(new MarathonChat.Reply("来自本届赛事公告", "", false,
                        AdviceContext.NONE, "", false, MarathonChat.EvidenceOutcome.SOURCED)));

        chat(Map.of("message", message), false).jsonPath("$.content").isEqualTo("来自本届赛事公告");
    }

    @Test
    void aFollowUpTheClassifierCannotPlaceStillSearchesThePreviousTopic() {
        String question = "为什么要练这么慢？";
        String combined = "轻松跑应该跑多快？\n" + question;
        when(evidence.collect(combined, AdviceContext.NONE)).thenReturn(new RunningEvidenceService.Bundle(
                RunningEvidenceService.Bundle.empty().evidence(), "PREVIOUS_TOPIC_BOOKS", List.of()));
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"UNDETERMINED","activity":null,"trainingAdvice":false,"forecast":false}
                """)).thenAnswer(call -> {
            Prompt prompt = call.getArgument(0);
            assertThat(prompt.getInstructions()).anySatisfy(message ->
                    assertThat(message.getText()).contains("PREVIOUS_TOPIC_BOOKS"));
            return reply("轻松跑的速度让你能说完整的句子。");
        });

        chat(Map.of("message", question, "history", List.of(
                Map.of("role", "user", "content", "轻松跑应该跑多快？"),
                Map.of("role", "assistant", "content", "放松跑。"))), false).jsonPath("$.content")
                .isEqualTo("轻松跑的速度让你能说完整的句子。");

        verify(evidence).collect(combined, AdviceContext.NONE);
        verify(evidence, never()).collectForUndetermined(any(), any());
    }

    @Test
    void anActivityWhoseFieldsAreAllNullDoesNotCostTheClassifierItsDecision() {
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"GEAR_AND_METRICS","activity":{"subject":null,"metric":null,"period":null,"periodText":null,
                 "days":null,"startDate":null,"endDate":null,"distanceType":null},"trainingAdvice":false,"forecast":false}
                """)).thenAnswer(call -> {
            Prompt prompt = call.getArgument(0);
            assertThat(prompt.getSystemMessage().getText()).contains("Initial intent: gear_and_metrics");
            return reply("轻量鞋适合平坦路面。");
        });

        chat(Map.of("message", "如何挑选石板路穿的轻量鞋？"), false).jsonPath("$.content").isEqualTo("轻量鞋适合平坦路面。");

        verify(model, times(2)).call(any(Prompt.class));
    }

    @Test
    void aVisitorAskingAboutOwnRecordsWithAdviceIsToldThereIsNoPersonalData() {
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"OWNER_ACTIVITY","activity":{"subject":"SELF","metric":"SUMMARY","period":"RECENT","periodText":"最近"},
                 "trainingAdvice":true,"forecast":false}
                """));

        chat(Map.of("message", "我最近跑步状态怎么样，该怎么调整？"), false).jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("没有你的个人跑步记录"));

        verify(model).call(any(Prompt.class));
        verifyNoInteractions(statistics);
    }

    @Test
    void anEnglishQuestionAboutAYearIsAnsweredWithThatYearsStatistics() {
        var start = LocalDate.of(2025, 1, 1);
        var end = LocalDate.of(2025, 12, 31);
        publicSummary(start, end);
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"OWNER_ACTIVITY","activity":{"subject":"SITE_OWNER","metric":"DISTANCE","period":"CALENDAR_YEAR",
                 "periodText":"2025"},"trainingAdvice":false,"forecast":false}
                """));

        chat(Map.of("message", "How many kilometres did Watson run in 2025?"), false).jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("2025-01-01 至 2025-12-31", "40.00 公里"));

        verify(statistics).publicSummary(start, end);
        verify(model).call(any(Prompt.class));
    }

    @Test
    void anUnrelatedQuestionIsAnsweredWithoutTheBooksReadBeforeClassification() {
        String question = "把 running 翻译成中文";
        when(evidence.collect(question, AdviceContext.NONE)).thenReturn(new RunningEvidenceService.Bundle(
                RunningEvidenceService.Bundle.empty().evidence(), "PREFETCHED_BOOKS", List.of()));
        when(evidence.collectForUndetermined(null, AdviceContext.NONE)).thenReturn(RunningEvidenceService.Bundle.empty());
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"UNDETERMINED","activity":null,"trainingAdvice":false,"forecast":false}
                """)).thenAnswer(call -> {
            Prompt prompt = call.getArgument(0);
            assertThat(prompt.getInstructions()).allSatisfy(message ->
                    assertThat(message.getText()).doesNotContain("PREFETCHED_BOOKS"));
            return reply("这个助手只覆盖跑步相关的话题。");
        });

        chat(Map.of("message", question), false).jsonPath("$.content").isEqualTo("这个助手只覆盖跑步相关的话题。");

        verify(evidence).collect(question, AdviceContext.NONE);
        verify(evidence).collectForUndetermined(null, AdviceContext.NONE);
    }

    @Test
    void anAthleteResultSpottedByTheSiteClassifierIsAnsweredWithASingleModelCall() {
        // The classifier names the runner in the same call that it classifies the site intent.
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"RACE_AND_ATHLETE_INFO","activity":null,"trainingAdvice":false,"forecast":false,
                 "athleteResult":{"athlete":"林向川","race":null,"dateText":"昨天","from":null,"to":null,
                                  "projectText":null,"field":"RANK"}}
                """));
        when(marathons.query(eq("林向川昨天夺冠了吗？"), any(), eq(false), anyList(), anyString(), any(), any())).thenReturn(Optional.of(
                new MarathonChat.Reply("来自已核验的赛果", "", false, AdviceContext.NONE, "", false, MarathonChat.EvidenceOutcome.SOURCED)));

        chat(Map.of("message", "林向川昨天夺冠了吗？"), false).jsonPath("$.content").isEqualTo("来自已核验的赛果");

        // One classification for both the intent and the athlete result, and no second athlete-result call.
        verify(model, times(1)).call(any(Prompt.class));
        verify(marathons).query(eq("林向川昨天夺冠了吗？"), any(), eq(false), anyList(), anyString(), any(), any());
        verify(marathons, never()).query(anyString(), any(), anyBoolean(), anyList(), anyString(), any());
    }

    @Test
    void aQuestionWithoutACandidateMakesNoAthleteLookupAtAll() {
        // Nothing here names a public runner, so the classifier leaves athleteResult out and no lookup is started.
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"PERSONAL_TRAINING_DECISION","activity":null,"trainingAdvice":false,"forecast":false}
                """)).thenReturn(reply("轻松跑让你能说完整的句子。"));
        when(evidence.collect(anyString(), eq(AdviceContext.NONE))).thenReturn(RunningEvidenceService.Bundle.empty());

        chat(Map.of("message", "轻松跑应该跑多快？"), false).jsonPath("$.content").isEqualTo("轻松跑让你能说完整的句子。");

        verify(marathons, never()).query(anyString(), any(), anyBoolean(), anyList(), anyString(), any());
        verify(marathons, never()).query(anyString(), any(), anyBoolean(), anyList(), anyString(), any(), any());
    }

    @Test
    void aCandidateForARunnerTheQuestionDoesNotNameIsIgnored() {
        // A classifier that fills athleteResult on a training question must not send it to the athlete lookup.
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"PERSONAL_TRAINING_DECISION","activity":null,"trainingAdvice":false,"forecast":false,
                 "athleteResult":{"athlete":"李四","race":null,"dateText":"昨天","from":null,"to":null,
                                  "projectText":null,"field":"RANK"}}
                """)).thenReturn(reply("按你的当前能力安排训练。"));
        when(evidence.collect(anyString(), eq(AdviceContext.NONE))).thenReturn(RunningEvidenceService.Bundle.empty());

        chat(Map.of("message", "半马破 2 该怎么安排训练？"), false).jsonPath("$.content").isEqualTo("按你的当前能力安排训练。");

        // The candidate reaches the lookup and is discarded there, because the question names no runner. The two
        // model calls are the classification and the training answer; none is spent on the athlete-result classifier.
        verify(marathons, never()).query(anyString(), any(), anyBoolean(), anyList(), anyString(), any());
        verify(model, times(2)).call(any(Prompt.class));
    }

    @Test
    void aRunnerNamedByTheSiteClassifierOutranksTheRaceWideAnswer() {
        // With the site classifier on, its one call settles the runner's result before the race rules can answer.
        String question = "上周青溪马拉松林晓的女子成绩？";
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"RACE_AND_ATHLETE_INFO","activity":null,"trainingAdvice":false,"forecast":false,
                 "athleteResult":{"athlete":"林晓","race":"青溪马拉松","dateText":"上周","from":null,"to":null,
                                  "projectText":"女子","field":"FINISH_TIME"}}
                """));
        when(marathons.query(question, AdviceContext.NONE, false, null)).thenReturn(Optional.of(raceFacts("赛事总榜")));
        when(marathons.query(eq(question), eq(AdviceContext.NONE), eq(false), anyList(), anyString(), any(), any()))
                .thenReturn(Optional.of(raceFacts("林晓第六名")));

        chat(Map.of("message", question), false).jsonPath("$.content").isEqualTo("林晓第六名");

        verify(model, times(1)).call(any(Prompt.class));
        verify(marathons).query(eq(question), eq(AdviceContext.NONE), eq(false), anyList(), anyString(), any(), any());
        verify(marathons, never()).query(anyString(), any(), anyBoolean(), anyList(), anyString(), any());
        verify(marathons, never()).query(question, AdviceContext.NONE, false, null);
    }

    @Test
    void annualStatisticsWithAllParametersBypassTheModel() {
        var today = today();
        publicSummary(today.withDayOfYear(1), today);

        chat(Map.of("message", "站主今年跑了多少次？"), false).jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("跑步 8 次", "公开快照"));

        verify(model, never()).call(any(Prompt.class));
    }

    @ParameterizedTest
    @CsvSource({"2024年站主跑了多少公里,2024", "站主2023年跑了多少公里,2023", "2022年站主跑了多少公里,2022",
            "23年站主跑了多少公里,2023", "站主22年跑了多少公里,2022",
            "前年站主跑了多少公里,-2"})
    void queriesTheRequestedHistoricalYearWithoutModelToolSelection(String question, int year) {
        int requested = year < 0 ? today().getYear() + year : year;
        var start = LocalDate.of(requested, 1, 1);
        var end = LocalDate.of(requested, 12, 31);
        publicSummary(start, end);

        chat(Map.of("message", question), false).jsonPath("$.content").value(String.class,
                content -> assertThat(content).contains(start + " 至 " + end, "40.00 公里", "公开快照"));
        verify(statistics).publicSummary(start, end);
        verifyNoMoreInteractions(statistics);
        verify(model, never()).call(any(Prompt.class));
    }

    @Test
    void checksTheExplicitYearInAFollowUpAgainstTheLatestMessage() {
        var start = LocalDate.of(2023, 1, 1);
        var end = LocalDate.of(2023, 12, 31);
        publicSummary(start, end);
        classification("CALENDAR_YEAR", "2023年", false);

        chat(Map.of("message", "2023年呢？", "history", List.of(
                Map.of("role", "user", "content", "2024年站主跑了多少公里"),
                Map.of("role", "assistant", "content", "跑了 999 公里。"))), false)
                .jsonPath("$.content").value(String.class, content -> assertThat(content)
                        .contains(start + " 至 " + end, "40.00 公里").doesNotContain("999"));
        verify(statistics).publicSummary(start, end);
        verifyNoMoreInteractions(statistics);
    }

    @Test
    void rejectsTheModelMappingTheYearBeforeLastToLastYear() {
        classification("PREVIOUS_YEAR", "前年", false);
        chat(Map.of("message", "跑步次数方面，站主前年有几次？"), false).jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("请补充"));
        verify(model).call(any(Prompt.class));
        verifyNoInteractions(statistics);
    }

    @Test
    void understandsAPhrasingThatTheRulesCannotParse() {
        var today = today();
        publicSummary(today.withDayOfYear(1), today);
        classification("YEAR_TO_DATE", "打年头起", false);

        chat(Map.of("message", "打年头起，这个网站的作者一共出门跑了几回？"), false).jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("跑步 8 次", "公开快照"));

        verify(statistics).publicSummary(today.withDayOfYear(1), today);
        verifyNoMoreInteractions(statistics);
        verify(model).call(any(Prompt.class));
    }

    @Test
    void resolvesLastYearUsingOnlyThePreviousUserQuestion() {
        var start = today().minusYears(1).withDayOfYear(1);
        var end = today().withDayOfYear(1).minusDays(1);
        publicSummary(start, end);
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            Prompt prompt = call.getArgument(0);
            assertThat(prompt.getUserMessage().getText()).contains("站主今年跑了多少次", "那去年呢")
                    .doesNotContain("PRIVATE_STATISTICS_MARKER");
            return ownerDecision("PREVIOUS_YEAR", "去年", false);
        });

        chat(Map.of("message", "那去年呢？", "history", List.of(
                Map.of("role", "user", "content", "站主今年跑了多少次？"),
                Map.of("role", "assistant", "content", "PRIVATE_STATISTICS_MARKER"))), false)
                .jsonPath("$.content").value(String.class, content -> assertThat(content)
                        .contains(start + " 至 " + end, "跑步 8 次"));

        verify(statistics).publicSummary(start, end);
        verifyNoMoreInteractions(statistics);
        verify(model).call(any(Prompt.class));
    }

    @Test
    void keepsPrivateStatisticsOutOfTheMixedAdviceModelCall() {
        String question = "站主最近跑量怎么样，照这个水平怎么备赛？";
        var today = today();
        var start = today.minusDays(29);
        when(statistics.summary(start, today)).thenReturn(new McpRunningStatistics.Snapshot<>(
                new RunningSummary(start, today, 21, 123.45, 45_000), today));
        when(evidence.collect(question, AdviceContext.NONE)).thenReturn(RunningEvidenceService.Bundle.empty());
        when(model.call(any(Prompt.class))).thenReturn(ownerDecision("RECENT", "最近", true)).thenAnswer(call -> {
            Prompt prompt = call.getArgument(0);
            assertThat(prompt.getSystemMessage().getText()).contains("Initial intent: personal_training_decision");
            assertThat(prompt.getInstructions()).allSatisfy(message ->
                    assertThat(message.getText()).doesNotContain("123.45", "跑步 21 次"));
            return reply("先稳定周跑量，再安排专项训练。");
        });

        chat(Map.of("message", question), true).jsonPath("$.content").value(String.class, content -> assertThat(content)
                .contains("站主快照", "跑步 21 次", "123.45 公里", "先稳定周跑量"));

        verify(statistics).summary(start, today);
        verifyNoMoreInteractions(statistics);
    }

    @ParameterizedTest
    @CsvSource({
            "如何挑选石板路穿的轻量鞋？,GEAR_AND_METRICS,gear_and_metrics",
            "跑到后半程身体像断电，可以从饮食调整吗？,INJURY_AND_SCIENCE,injury_and_science",
            "我该怎么分配一周的有氧课和间歇课？,PERSONAL_TRAINING_DECISION,personal_training_decision"
    })
    void usesTheResolvedIntentInTheAnswerPrompt(String question, String intent, String promptIntent) {
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"%s","activity":null,"trainingAdvice":false,"forecast":false}
                """.formatted(intent))).thenAnswer(call -> {
            Prompt prompt = call.getArgument(0);
            assertThat(prompt.getSystemMessage().getText()).contains("Initial intent: " + promptIntent);
            return reply("这里是基于所选意图的建议。");
        });

        chat(Map.of("message", question), false).jsonPath("$.content").isEqualTo("这里是基于所选意图的建议。");

        verifyNoInteractions(statistics);
        verify(model, times(2)).call(any(Prompt.class));
    }

    @Test
    void rejectsAFutureDateRangeBeforeCallingStatistics() {
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"OWNER_ACTIVITY","trainingAdvice":false,"forecast":false,"activity":{
                  "subject":"SITE_OWNER","metric":"RUN_COUNT","period":"DATE_RANGE",
                  "periodText":"2099-01-01 至 2099-01-10","startDate":"2099-01-01","endDate":"2099-01-10"}}
                """));

        chat(Map.of("message", "站主 2099-01-01 至 2099-01-10 跑了几次？"), false)
                .jsonPath("$.content").value(String.class, content -> assertThat(content).contains("截至今天"));

        verifyNoInteractions(statistics);
    }

    @Test
    void rejectsModelScopeAndAsksForAValidIntervalOnTheOwnerRoute() {
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"OWNER_ACTIVITY","trainingAdvice":false,"forecast":false,"activity":{
                  "subject":"SITE_OWNER","metric":"RUN_COUNT","period":"PREVIOUS_YEAR","periodText":"去年","scope":"PRIVATE"}}
                """));

        chat(Map.of("message", "站主的跑步次数，去年有多少？"), false).jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("补充要查的跑步统计区间"));

        verifyNoInteractions(statistics);
    }

    @Test
    void asksForAnIntervalWhenIntentModelIsUnavailable() {
        when(model.call(any(Prompt.class))).thenThrow(new IllegalStateException("synthetic provider failure"));

        chat(Map.of("message", "站主跑量怎么样？"), false).jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("补充要查的跑步统计区间"));

        verifyNoInteractions(statistics);
        verify(model).call(any(Prompt.class));
    }

    @Test
    void aBlankClassifierAnswerKeepsTheRuleRoute() {
        // A provider that answers with nothing is handled like a failed call: the rules keep the route.
        when(model.call(any(Prompt.class))).thenReturn(reply(""));

        chat(Map.of("message", "站主跑量怎么样？"), false).jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("补充要查的跑步统计区间"));

        verify(model).call(any(Prompt.class));
        verifyNoInteractions(statistics);
    }

    @Test
    void aFollowUpAboutTheVisitorDoesNotReuseTheSiteOwnerScope() {
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"OWNER_ACTIVITY","trainingAdvice":false,"forecast":false,"activity":{
                  "subject":"SELF","metric":"RUN_COUNT","period":"PREVIOUS_YEAR","periodText":"去年"}}
                """));

        chat(Map.of("message", "那么我去年跑了几次？", "history", List.of(
                Map.of("role", "user", "content", "站主今年跑了多少次？"),
                Map.of("role", "assistant", "content", "公开快照记录了 8 次。"))), false)
                .jsonPath("$.content").value(String.class, content -> assertThat(content).contains("没有你的个人跑步记录"));

        verifyNoInteractions(statistics);
    }

    @Test
    void aVisitorCanAddressTheOwnerWithoutAskingForTheOwnersStatistics() {
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"OWNER_ACTIVITY","trainingAdvice":false,"forecast":false,"activity":{
                  "subject":"SELF","metric":"RUN_COUNT","period":"PREVIOUS_YEAR","periodText":"去年"}}
                """));

        chat(Map.of("message", "我去年跑了几次，站主能帮我看看吗？"), false).jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("没有你的个人跑步记录"));

        verifyNoInteractions(statistics);
    }

    @Test
    void anExplicitPeriodLaterInTheQuestionTakesPrecedenceOverTheRecentDefault() {
        var yearStart = today().withDayOfYear(1);
        var previousYear = yearStart.minusYears(1);
        publicSummary(today().minusDays(29), today());
        publicSummary(previousYear, yearStart.minusDays(1));
        classification("PREVIOUS_YEAR", "去年", false);

        chat(Map.of("message", "站主跑步记录里，去年的跑步次数是多少？"), false).jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains(previousYear + " 至 " + yearStart.minusDays(1)));

        verify(statistics).publicSummary(previousYear, yearStart.minusDays(1));
        verifyNoMoreInteractions(statistics);
    }

    @Test
    void aTopicChangeBlocksAnOlderOwnerReference() {
        when(model.call(any(Prompt.class))).thenReturn(ownerDecision("PREVIOUS_YEAR", "去年", false))
                .thenReturn(reply("请明确要查哪位跑者。"));

        chat(Map.of("message", "那去年呢？", "history", List.of(
                Map.of("role", "user", "content", "站主今年跑了多少次？"),
                Map.of("role", "assistant", "content", "站主统计。"),
                Map.of("role", "user", "content", "还有林晓在苏州比赛拿了第几？"),
                Map.of("role", "assistant", "content", "林晓的赛果。"))), false)
                .jsonPath("$.content").isEqualTo("请明确要查哪位跑者。");

        verifyNoInteractions(statistics);
    }

    @Test
    void rejectsAnInventedPeriodEvenWhenItsQuotedTextAppearsInTheQuestion() {
        classification("PREVIOUS_YEAR", "跑了多少次", false);
        var yearStart = today().withDayOfYear(1);
        publicSummary(yearStart.minusYears(1), yearStart.minusDays(1));

        chat(Map.of("message", "站主的跑步次数，本月跑了多少次？"), false).jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("补充要查的跑步统计区间"));

        verifyNoInteractions(statistics);
    }

    @Test
    void misplacedModelMetricCannotSwitchALocationQuestionToPrivateStatistics() {
        classification("PREVIOUS_YEAR", "去年", false);
        var yearStart = today().withDayOfYear(1);
        publicSummary(yearStart.minusYears(1), yearStart.minusDays(1));

        chat(Map.of("message", "站主在哪些城市跑步？只看去年。"), true).jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("跑步地点", "公开快照"));

        verify(statistics).publicSummary(yearStart.minusYears(1), yearStart.minusDays(1));
        verifyNoMoreInteractions(statistics);
    }

    @Test
    void aSemanticallyRoutedRaceQuestionRequiresVerifiedEvidence() {
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"RACE_AND_ATHLETE_INFO","activity":null,"trainingAdvice":false,"forecast":false}
                """));

        // Books may already have been read before the classifier placed the question, but a race answer carries none.
        chat(Map.of("message", "那位选手上回第几个冲线？"), false).jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("可核验赛事资料"))
                .jsonPath("$.evidence").doesNotExist();

        verify(model).call(any(Prompt.class));
        verifyNoInteractions(statistics);
    }

    @Test
    void returnsTheVerifiedStatisticsWhenMixedAdviceFails() {
        var today = today();
        publicSummary(today.withDayOfYear(1), today);
        when(model.call(any(Prompt.class))).thenReturn(ownerDecision("YEAR_TO_DATE", "今年", true))
                .thenThrow(new IllegalStateException("synthetic advice failure"));

        chat(Map.of("message", "站主今年跑了多少次？接下来该不该增加跑量？"), false).jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("跑步 8 次", "训练建议暂不可用"));

        verify(statistics).publicSummary(today.withDayOfYear(1), today);
        verifyNoMoreInteractions(statistics);
    }

    @Test
    void explicitLastYearStatisticsAlsoBypassTheModel() {
        var yearStart = today().withDayOfYear(1);
        publicSummary(yearStart.minusYears(1), yearStart.minusDays(1));

        chat(Map.of("message", "站主去年跑了多少次？"), false).jsonPath("$.content").value(String.class,
                content -> assertThat(content).contains(yearStart.minusYears(1) + " 至 " + yearStart.minusDays(1), "跑步 8 次"));

        verify(model, never()).call(any(Prompt.class));
    }

    @Test
    void rejectsARollingRangeThatContradictsTheStatedChineseNumber() {
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"OWNER_ACTIVITY","trainingAdvice":false,"forecast":false,"activity":{
                  "subject":"SITE_OWNER","metric":"RUN_COUNT","period":"LAST_N_DAYS","periodText":"最近两天","days":365}}
                """));

        chat(Map.of("message", "站主最近两天跑了几次？"), false).jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("补充要查的跑步统计区间"));

        verifyNoInteractions(statistics);
    }

    @Test
    void aTimeLimitedBestCannotBecomeAnAllTimeBest() {
        when(model.call(any(Prompt.class))).thenReturn(reply("""
                {"intent":"OWNER_ACTIVITY","trainingAdvice":false,"forecast":false,"activity":{
                  "subject":"SITE_OWNER","metric":"PERSONAL_BEST","distanceType":"HALF_MARATHON"}}
                """));

        chat(Map.of("message", "站主半马去年最好成绩是多少？"), false).jsonPath("$.content")
                .value(String.class, content -> assertThat(content).contains("补充要查的跑步统计区间"));

        verifyNoInteractions(statistics);
    }

    @Test
    void aFollowUpCannotReuseAnOlderPeriodAfterTheUserChangedIt() {
        when(model.call(any(Prompt.class))).thenReturn(ownerDecision("YEAR_TO_DATE", "今年", false))
                .thenReturn(reply("请明确要查哪个区间。"));

        chat(Map.of("message", "那跑量呢？", "history", List.of(
                Map.of("role", "user", "content", "站主今年跑了多少次？"),
                Map.of("role", "assistant", "content", "今年统计。"),
                Map.of("role", "user", "content", "那去年呢？"),
                Map.of("role", "assistant", "content", "去年统计。"))), false)
                .jsonPath("$.content").isEqualTo("请明确要查哪个区间。");

        verifyNoInteractions(statistics);
    }

    private void classification(String period, String phrase, boolean advice) {
        when(model.call(any(Prompt.class))).thenReturn(ownerDecision(period, phrase, advice));
    }

    private static ChatResponse ownerDecision(String period, String phrase, boolean advice) {
        return reply("""
                {"intent":"OWNER_ACTIVITY","trainingAdvice":%s,"forecast":false,"activity":{
                  "subject":"SITE_OWNER","metric":"RUN_COUNT","period":"%s","periodText":"%s"}}
                """.formatted(advice, period, phrase));
    }

    private static ChatResponse reply(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static MarathonChat.Reply raceFacts(String content) {
        return new MarathonChat.Reply(content, "", false, AdviceContext.NONE, "", false, MarathonChat.EvidenceOutcome.SOURCED);
    }

    private void publicSummary(LocalDate start, LocalDate end) {
        when(statistics.publicSummary(start, end)).thenReturn(new McpRunningStatistics.Snapshot<>(
                new RunningSummary(start, end, 8, 40, 14_400), end));
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai"));
    }

    private WebTestClient.BodyContentSpec chat(Map<String, ?> body, boolean owner) {
        var controller = context.getAutowireCapableBeanFactory().createBean(PrivateChatController.class);
        return WebTestClient.bindToController(controller).build().post().uri("/api/v1/chat")
                .headers(headers -> { if (owner) headers.setBearerAuth(PrivateTrainingRouteTest.TOKEN); })
                .bodyValue(body).exchange().expectStatus().isOk().expectBody();
    }
}
