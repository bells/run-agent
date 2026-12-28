package cn.watsonzhu.runagent.rag;

import java.util.List;
import cn.watsonzhu.runagent.observability.RunAgentObservation;
import java.util.UUID;
import cn.watsonzhu.runagent.config.RagProperties;
import cn.watsonzhu.runagent.exception.KnowledgeBaseUnavailableException;
import cn.watsonzhu.runagent.model.KnowledgeSearchResponse;
import cn.watsonzhu.runagent.model.KnowledgeSearchMatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

@Service
public class KnowledgeSearchService {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeSearchService.class);
    private static final int BOOK_CANDIDATE_K = 12;
    private static final int BOOK_EVIDENCE_K = 3;
    private static final int BOOK_QUERY_LIMIT = 600;
    // The reranker compares terms over a fixed head of each chunk; changing it changes the ranking it was tuned for.
    private static final int BOOK_EXCERPT_LIMIT = 650;
    // A whole chunk fits within the configured chunk sizes. The bound only guards against a malformed source.
    private static final int BOOK_EVIDENCE_LIMIT = 1200;
    private final RunAgentObservation observations;
    private final RagProperties properties;
    private final ObjectProvider<KnowledgeIndexService> index;

    public KnowledgeSearchService(RagProperties properties, ObjectProvider<KnowledgeIndexService> index, RunAgentObservation observations) {
        this.observations = observations;
        this.properties = properties;
        this.index = index;
    }

    public SearchRequest request() {
        return SearchRequest.builder().topK(properties.topK()).similarityThreshold(properties.similarityThreshold()).build();
    }

    public boolean isAvailable() {
        KnowledgeIndexService service = index.getIfAvailable();
        return properties.enabled() && service != null && service.isAvailable();
    }

    public KnowledgeSearchResponse search(String query) {
        String queryId = UUID.randomUUID().toString();
        List<Document> documents = retrieveDocuments(queryId, query);
        var results = new java.util.ArrayList<KnowledgeSearchMatch>();
        for (Document document : documents) {
            results.add(new KnowledgeSearchMatch(results.size() + 1, document.getScore(), document.getId(),
                    metadata(document, "sourceTitle"), metadata(document, "pageNumber"), metadata(document, "chapter"),
                    preview(document.getText())));
        }
        return new KnowledgeSearchResponse(queryId, List.copyOf(results));
    }

    public List<Document> retrieveDocuments(String queryId, String query) {
        return List.copyOf(retrieve(queryId, SearchRequest.from(request()).query(query).build()));
    }

    public BookMatches retrieveBookEvidence(String queryId, String query) {
        return retrieveBookEvidence(queryId, query, properties.similarityThreshold());
    }

    public BookMatches retrieveBookEvidence(String queryId, String query, double threshold) {
        // 候选池可以为重排扩大，但交给回答模型的片段仍受独立上限约束。
        int finalK = Math.min(BOOK_EVIDENCE_K, properties.topK());
        int queryLength = Math.min(BOOK_QUERY_LIMIT, query.codePointCount(0, query.length()));
        String boundedQuery = query.substring(0, query.offsetByCodePoints(0, queryLength));
        var request = SearchRequest.from(request()).query(boundedQuery).similarityThreshold(threshold)
                .topK(properties.rerankEnabled() ? BOOK_CANDIDATE_K : properties.topK()).build();
        var candidates = List.copyOf(retrieve(queryId, request));
        List<Document> ranked = candidates;
        long rerankNanos = 0;
        if (properties.rerankEnabled() && candidates.size() > 1) {
            long started = System.nanoTime();
            String outcome = "ranked";
            try {
                ranked = BookEvidenceReranker.rank(boundedQuery, candidates);
                if (ranked == candidates) outcome = "no_signal";
            } catch (RuntimeException exception) {
                outcome = "vector_fallback";
            }
            rerankNanos = System.nanoTime() - started;
            log.info("rag queryId={} phase=BOOK_RERANK outcome={} candidates={} latencyMs={}",
                    queryId, outcome, candidates.size(), rerankNanos / 1_000_000);
        }
        return new BookMatches(candidates, ranked.stream().limit(finalK).toList(), rerankNanos);
    }

    public record BookMatches(List<Document> candidates, List<Document> selected, long rerankNanos) { }

    /** The passage the answer model reads and the excerpt guard compares against. */
    public static String bookEvidence(String text) {
        return bounded(text, BOOK_EVIDENCE_LIMIT);
    }

    public static String bookExcerpt(String text) {
        return bounded(text, BOOK_EXCERPT_LIMIT);
    }

    private static String bounded(String text, int limit) {
        int length = Math.min(limit, text.codePointCount(0, text.length()));
        return text.substring(0, text.offsetByCodePoints(0, length));
    }

    private List<Document> retrieve(String queryId, SearchRequest request) {
        if (!properties.enabled()) {
            observations.ragOutcome("unavailable");
            throw new KnowledgeBaseUnavailableException("Knowledge base is not enabled.");
        }
        var service = index.getIfAvailable();
        if (service == null) {
            observations.ragOutcome("unavailable");
            throw new KnowledgeBaseUnavailableException("Knowledge index is not available.");
        }
        long started = System.nanoTime();
        try {
            List<Document> matches = service.store().similaritySearch(request);
            log.info("rag queryId={} phase=RETRIEVED topK={} matches={} latencyMs={}",
                    queryId, request.getTopK(), matches.size(), KnowledgeIndexService.elapsed(started));
            for (int i = 0; i < matches.size(); i++) {
                var doc = matches.get(i);
                log.debug("rag queryId={} rank={} score={} chunkId={}", queryId, i + 1, doc.getScore(), doc.getId());
            }
            observations.ragMatches(matches.size());
            return matches;
        } catch (RuntimeException exception) {
            observations.ragOutcome(exception instanceof KnowledgeBaseUnavailableException ? "unavailable" : "error");
            log.warn("rag queryId={} phase=RETRIEVAL_FAILED latencyMs={}", queryId, KnowledgeIndexService.elapsed(started));
            throw new KnowledgeBaseUnavailableException("Knowledge retrieval is temporarily unavailable.");
        }
    }

    public VectorStore advisorStore(String queryId) {
        // A per-request read-only adapter gives the advisor the same observable retrieval path as /search.
        return new VectorStore() {
            public List<Document> similaritySearch(SearchRequest request) {
                var matches = retrieve(queryId, request);
                if (matches.isEmpty()) throw new NoKnowledgeContextException();
                return matches.stream().map(doc -> doc.mutate()
                        .text("来源：" + metadata(doc, "sourceTitle") + "\n" + doc.getText()).build()).toList();
            }
            public void add(List<Document> documents) { throw new UnsupportedOperationException(); }
            public void delete(List<String> ids) { throw new UnsupportedOperationException(); }
            public void delete(Filter.Expression expression) { throw new UnsupportedOperationException(); }
        };
    }

    static String metadata(Document document, String key) {
        Object value = document.getMetadata().get(key);
        return value == null ? null : value.toString();
    }

    static String preview(String text) {
        if (text == null) return "";
        int end = text.offsetByCodePoints(0, Math.min(200, text.codePointCount(0, text.length())));
        return text.substring(0, end);
    }

    static class NoKnowledgeContextException extends RuntimeException { }
}
