package cn.watsonzhu.runagent.evidence;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import cn.watsonzhu.runagent.config.RagProperties;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.EvidenceStatus;
import cn.watsonzhu.runagent.evidence.TopicEvidence.Status;
import cn.watsonzhu.runagent.observability.SiteChatMetrics;
import cn.watsonzhu.runagent.rag.KnowledgeSearchService;
import cn.watsonzhu.runagent.rag.KnowledgeSearchService.BookMatches;
import cn.watsonzhu.runagent.service.AdviceCandidate.*;
import cn.watsonzhu.runagent.service.AdvicePlan;
import cn.watsonzhu.runagent.service.AdvicePlanner;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.document.Document;

import static cn.watsonzhu.runagent.evidence.EvidenceTestSupport.book;
import static cn.watsonzhu.runagent.service.AdviceCandidate.Topic.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class TopicEvidenceTest {
    private final KnowledgeSearchService knowledge = mock(KnowledgeSearchService.class);
    private final WeatherEvidenceService weather = mock(WeatherEvidenceService.class);
    private final RagProperties properties = mock(RagProperties.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final RunningEvidenceService evidence = new RunningEvidenceService(knowledge, weather, properties, new SiteChatMetrics(meters));
    private final Document race = book("race", "半马训练", "半马赛前逐渐减量，准备比赛用品。");
    private final Document fuel = book("fuel", "途中补给", "运动饮料也含碳水，练习长跑时可尝试分次补给。");

    @BeforeEach
    void available() {
        when(knowledge.isAvailable()).thenReturn(true);
        when(properties.citationsEnabled()).thenReturn(true);
        when(properties.similarityThreshold()).thenReturn(0.45);
    }

    @AfterEach
    void close() { evidence.close(); }

    static AdvicePlan plan(Topic... topics) {
        return new AdvicePlan(Person.OTHER, "林晓深圳私密半马", List.of(topics), List.of(topics), Nutrition.AMBIGUOUS,
                AdvicePlan.Quantities.EMPTY, null, AdvicePlan.Presentation.RACE_CHECKLIST,
                AdvicePlan.Reason.NONE, Map.of(), Relation.NEW);
    }

    private BookMatches matches(Document... docs) {
        return new BookMatches(List.of(docs), List.of(docs), 0);
    }

    @Test
    void halfMarathonChapterDoesNotCoverFueling() {
        when(knowledge.retrieveBookEvidence(anyString(), anyString(), eq(0.45))).thenReturn(matches(race));
        var result = evidence.collectForChat(plan(RACE_PREP, FUELING));
        assertThat(result.coverage().get(FUELING).status()).isEqualTo(Status.MISSING);
        assertThat(result.coverage().get(RACE_PREP).ids()).containsExactly("E1");
        assertThat(result.bundle().excerpts()).containsExactly(race.getText());
        assertThat(meters.get("runagent.chat.topic.coverage").tags("topic", "fueling", "status", "missing")
                .counter().count()).isEqualTo(1);
        verify(knowledge, times(2)).retrieveBookEvidence(anyString(), anyString(), eq(0.45));
        verifyNoInteractions(weather);
    }

    @Test
    void selectsOnePerTopicBeforeFillingThreeDeduplicatedSlots() {
        var second = book("fuel2", "补给", "补给要在平时训练中反复练习。" + "甲".repeat(1500));
        var third = book("fuel3", "补给", "能量胶应按照平时习惯使用。");
        when(knowledge.retrieveBookEvidence(anyString(), anyString(), anyDouble())).thenAnswer(call ->
                call.<String>getArgument(1).contains("补给") ? matches(fuel, second, third) : matches(fuel, race));
        var result = evidence.collectForChat(plan(RACE_PREP, FUELING));
        assertThat(result.bundle().citationCandidates()).extracting("chunkId").containsExactly("fuel", "race", "fuel2");
        assertThat(result.bundle().excerpts().getLast()).hasSize(1200);
        assertThat(result.coverage().get(FUELING).status()).isEqualTo(Status.SUPPORTED);
        assertThat(result.coverage().get(FUELING).ids()).containsExactly("E1", "E3");
        assertThat(result.coverage().get(RACE_PREP).ids()).containsExactly("E2");
        assertThat(result.bundle().allowsAnswer(second.getText())).isFalse();
    }

    @Test
    void mentionAloneIsPartialAndEmptyIsMissing() {
        when(knowledge.retrieveBookEvidence(anyString(), anyString(), anyDouble()))
                .thenReturn(matches(book("mention", "目录", "下一章谈补给。")), matches());
        assertThat(evidence.collectForChat(plan(FUELING)).coverage().get(FUELING).status()).isEqualTo(Status.PARTIAL);
        var result = evidence.collectForChat(plan(RACE_PREP, FUELING));
        assertThat(result.coverage().values()).extracting("status").containsOnly(Status.MISSING);
        assertThat(result.bundle().evidence().knowledge().status()).isEqualTo(EvidenceStatus.NO_MATCH);
    }

    @Test
    void postRunRecoveryDoesNotEstablishInRaceFueling() {
        when(knowledge.retrieveBookEvidence(anyString(), anyString(), anyDouble()))
                .thenReturn(matches(book("recovery", "赛后恢复", "课后三十分钟内完成补给，碳水与蛋白质按比例搭配。")));
        assertThat(evidence.collectForChat(plan(FUELING)).coverage().get(FUELING).status()).isEqualTo(Status.PARTIAL);
    }

    @Test
    void threeKnowledgeNeedsOnlyStartTwoSpecificQueries() {
        when(knowledge.retrieveBookEvidence(anyString(), anyString(), anyDouble())).thenReturn(matches());
        var result = evidence.collectForChat(plan(RACE_PREP, PACING, FUELING));
        assertThat(result.coverage()).containsOnlyKeys(RACE_PREP, PACING, FUELING);
        verify(knowledge).retrieveBookEvidence(anyString(), contains("配速"), eq(0.45));
        verify(knowledge).retrieveBookEvidence(anyString(), contains("补给"), eq(0.45));
        verify(knowledge, times(2)).retrieveBookEvidence(anyString(), anyString(), anyDouble());
    }

    @Test
    void timeoutOfOneTopicPreservesOtherBooks() {
        when(knowledge.retrieveBookEvidence(anyString(), anyString(), anyDouble())).thenAnswer(call -> {
            if (call.<String>getArgument(1).contains("补给")) new CountDownLatch(1).await(10, TimeUnit.SECONDS);
            return matches(race);
        });
        var result = evidence.collectForChat(plan(RACE_PREP, FUELING));
        assertThat(result.coverage().get(FUELING).status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(result.bundle().evidence().knowledge().status()).isEqualTo(EvidenceStatus.READY);
        assertThat(result.bundle().excerpts()).containsExactly(race.getText());
    }

    @Test
    void creatineCorrectionClearsFueling() {
        var correction = AdvicePlanner.resolve("我指的是肌酸，跟能量胶没关系", List.of(), AdviceContext.NONE, Optional.empty());
        when(knowledge.retrieveBookEvidence(anyString(), anyString(), anyDouble())).thenReturn(matches(fuel));
        var result = evidence.collectForChat(correction);
        assertThat(result.coverage()).containsOnlyKeys(SUPPLEMENT);
        assertThat(result.bundle().excerpts()).isEmpty();
        verify(knowledge).retrieveBookEvidence(anyString(), contains("补充剂"), eq(0.45));
    }

    @ParameterizedTest
    @CsvSource({"肌酸,补铁", "补铁,肌酸", "咖啡因,盐丸", "蛋白粉,维生素"})
    void differentSupplementsDoNotShareEvidence(String requested, String other) {
        var plan = AdvicePlanner.resolve("我指的是" + requested, List.of(), AdviceContext.NONE, Optional.empty());
        var unrelated = book("other", requested, other + "有一定风险，应咨询医生。");
        var matching = book("matching", "补充剂", requested + "的安全性需要专业评估。");
        when(knowledge.retrieveBookEvidence(anyString(), anyString(), anyDouble()))
                .thenReturn(matches(unrelated), matches(unrelated, matching));
        var missing = evidence.collectForChat(plan);
        assertThat(missing.coverage().get(SUPPLEMENT).status()).isEqualTo(Status.MISSING);
        assertThat(missing.bundle().excerpts()).isEmpty();
        var supported = evidence.collectForChat(plan);
        assertThat(supported.coverage().get(SUPPLEMENT).status()).isEqualTo(Status.SUPPORTED);
        assertThat(supported.bundle().excerpts()).containsExactly(matching.getText());
        assertThat(supported.bundle().citationCandidates()).extracting("chunkId").containsExactly("matching");
        verify(knowledge, times(2)).retrieveBookEvidence(anyString(), contains(requested), eq(0.45));
    }

    @Test
    void weatherFollowUpDoesNotRepeatInheritedQueries() {
        var request = new ForecastRequest("深圳", ForecastRequest.Kind.DAY, ForecastRequest.Day.TOMORROW, null, null, null, null);
        var followUp = new AdvicePlan(Person.OTHER, null, List.of(WEATHER, FUELING), List.of(WEATHER), Nutrition.AMBIGUOUS,
                AdvicePlan.Quantities.EMPTY, request, AdvicePlan.Presentation.WEATHER_DELTA,
                AdvicePlan.Reason.NONE, Map.of(), Relation.CONTINUE);
        var window = ForecastWindow.failed(RunningEvidenceService.WeatherFailure.HOUR_MISSING);
        when(weather.read(eq(request), any())).thenReturn(window);
        var result = evidence.collectForChat(followUp);
        assertThat(result.coverage()).doesNotContainKey(FUELING);
        assertThat(result.bundle().forecastWindow()).isSameAs(window);
        verifyNoInteractions(knowledge);
    }
}
