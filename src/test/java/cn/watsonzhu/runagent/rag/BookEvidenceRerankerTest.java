package cn.watsonzhu.runagent.rag;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import cn.watsonzhu.runagent.config.RagProperties;
import cn.watsonzhu.runagent.observability.ObservationTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BookEvidenceRerankerTest {
    @Test void ranksExactTermsWithinVectorCandidatesAndKeepsVectorOrderWithoutSignal() {
        var first = new Document("合成内容：慢跑可以用来恢复。");
        var second = new Document("合成内容：以测试成绩确定训练强度。", Map.of("chapter", "VDOT 阈值跑"));
        var third = new Document("合成内容：跑前热身。");
        var properties = new RagProperties(true, "", "unused.json", false, 800, 350, 10, 100,
                5, 0.5, Duration.ofSeconds(5), RagProperties.ChunkMode.SECTION, true, false);
        var index = mock(KnowledgeIndexService.class);
        var provider = new StaticListableBeanFactory(Map.of("knowledgeIndex", index)).getBeanProvider(KnowledgeIndexService.class);
        var store = mock(VectorStore.class);
        when(index.store()).thenReturn(store);
        when(store.similaritySearch(any(SearchRequest.class))).thenAnswer(invocation -> {
            SearchRequest request = invocation.getArgument(0);
            assertThat(request.getTopK()).isEqualTo(12);
            assertThat(request.getSimilarityThreshold()).isEqualTo(0.5);
            return List.of(first, second, third);
        });
        var search = new KnowledgeSearchService(properties, provider, ObservationTestSupport.noop());

        assertThat(search.retrieveBookEvidence("test", "ＶＤＯＴ 阈值跑").selected())
                .containsExactly(second, first, third);
        assertThat(search.retrieveBookEvidence("test", "自行车车架").selected())
                .containsExactly(first, second, third);
    }
}
