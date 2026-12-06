package cn.watsonzhu.runagent.evaluation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import cn.watsonzhu.runagent.config.RagProperties;
import cn.watsonzhu.runagent.observability.ObservationTestSupport;
import cn.watsonzhu.runagent.rag.KnowledgeDocumentLoader;
import cn.watsonzhu.runagent.rag.KnowledgeIndexService;
import cn.watsonzhu.runagent.rag.KnowledgeSearchService;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.document.Document;
import org.springframework.ai.ollama.OllamaEmbeddingModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaEmbeddingOptions;
import org.springframework.ai.ollama.management.ModelManagementOptions;
import org.springframework.ai.ollama.management.PullModelStrategy;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import static cn.watsonzhu.runagent.evaluation.EvaluationModels.*;

public final class LocalRagEvaluation {
    private LocalRagEvaluation() { }

    public static void main(String[] args) throws Exception {
        var environment = new HashMap<>(System.getenv());
        environment.put("RAG_BOOK_EVIDENCE_EVALUATION", "true");
        var golden = Path.of(environment.getOrDefault("RAG_BOOK_GOLDEN_PATH", ".run-agent/evaluation/rag-golden.json"));
        if (!Files.isRegularFile(golden)) throw new IllegalArgumentException("Local book evaluation requires human labels");
        var cases = runIfPresent(golden, environment);
        var datasets = cases.stream().anyMatch(result -> result.reasonCode() == Reason.INVALID_LABELS)
                ? Map.<String, DatasetIdentity>of() : Map.of("local-book-golden", identity(golden));
        var report = EvaluationReportWriter.report(args[1], "OFFLINE", datasets, Map.of(), cases);
        String mode = environment.getOrDefault("RAG_CHUNK_MODE", "FLAT").equalsIgnoreCase("SECTION") ? "section" : "flat";
        String ranking = Boolean.parseBoolean(environment.get("RAG_RERANK_ENABLED")) ? "reranked" : "vector";
        EvaluationReportWriter.write(Path.of(args[0], mode, ranking), report, null);
        System.out.println("Local book evaluation: passed=" + report.passedCases() + " failed=" + report.failedCases());
        if (cases.stream().anyMatch(result -> result.reasonCode() == Reason.INVALID_LABELS
                || result.reasonCode() == Reason.LOCAL_RETRIEVAL_UNAVAILABLE)) {
            throw new IllegalStateException("Local book evaluation could not run");
        }
    }

    public record GoldenCase(String id, String question, Set<String> relevantDocumentIds, String expectedSourceTitle,
                             String expectedChapter, String expectedPage, int k, Boolean expectedNoContext) {
        public GoldenCase {
            safeId(id);
            relevantDocumentIds = relevantDocumentIds == null ? Set.of() : Set.copyOf(relevantDocumentIds);
            expectedNoContext = Boolean.TRUE.equals(expectedNoContext);
            if (question == null || question.isBlank() || question.length() > 4000 || k < 1 || k > 100
                || !expectedNoContext && relevantDocumentIds.isEmpty() && (expectedSourceTitle == null || expectedSourceTitle.isBlank())
                || expectedNoContext && (!relevantDocumentIds.isEmpty() || expectedSourceTitle != null
                    || expectedChapter != null || expectedPage != null))
                throw new IllegalArgumentException("Invalid human labels");
        }

        public GoldenCase(String id, String question, Set<String> relevantDocumentIds, String expectedSourceTitle,
                          String expectedChapter, String expectedPage, int k) {
            this(id, question, relevantDocumentIds, expectedSourceTitle, expectedChapter, expectedPage, k, false);
        }
    }
    public static List<CaseResult> runIfPresent(Path golden, Map<String, String> environment) throws Exception {
        if (golden == null || !Files.isRegularFile(golden)) return List.of();
        var cases = new ArrayList<GoldenCase>();
        try {
            var root = EvaluationFixtures.JSON.readTree(golden.toFile());
            safeId(root.path("datasetVersion").asText());
            var ids = new java.util.HashSet<String>();
            for (var entry : root.path("cases")) {
                var item = EvaluationFixtures.JSON.treeToValue(entry, GoldenCase.class);
                if (!ids.add(item.id())) throw new IllegalArgumentException("Duplicate labels");
                cases.add(item);
            }
            if (cases.isEmpty()) throw new IllegalArgumentException("No human labels");
        } catch (RuntimeException e) {
            return List.of(EvaluationRunner.failure("local-golden-invalid", Category.LOCAL_PRIVATE_DATASET, Evidence.LOCAL_PRIVATE_DATASET, Reason.INVALID_LABELS));
        }
        try {
            return LiveEvaluationRunner.bounded(Duration.ofSeconds(60), () -> {
                var local = localIndex(environment);
                var p = local.properties();
                var index = local.index();
                var search = local.search();
                var results = new ArrayList<CaseResult>();
                boolean bookEvidence = p.rerankEnabled() || Boolean.parseBoolean(environment.get("RAG_BOOK_EVIDENCE_EVALUATION"));
                for (var item : cases) {
                    if (bookEvidence) {
                        if (item.k() != Math.min(3, p.topK())) {
                            results.add(EvaluationRunner.failure(item.id(), Category.LOCAL_PRIVATE_DATASET,
                                    Evidence.LOCAL_PRIVATE_DATASET, Reason.INVALID_LABELS));
                            continue;
                        }
                        results.add(scoreBookEvidence(item, search.retrieveBookEvidence(item.id(), item.question()), p.rerankEnabled()));
                    } else {
                        var documents = index.store().similaritySearch(SearchRequest.builder().query(item.question())
                                .topK(item.k()).similarityThreshold(p.similarityThreshold()).build());
                        results.add(score(item, documents));
                    }
                }
                return List.copyOf(results);
            });
        } catch (Exception e) {
            return cases.stream().map(item -> EvaluationRunner.failure(item.id(), Category.LOCAL_PRIVATE_DATASET, Evidence.LOCAL_PRIVATE_DATASET, Reason.LOCAL_RETRIEVAL_UNAVAILABLE)).toList();
        }
    }
    /** An existing local index with a loopback embedding model. Nothing is downloaded, rebuilt or re-embedded. */
    public record LocalIndex(KnowledgeSearchService search, KnowledgeIndexService index, RagProperties properties) { }

    static LocalIndex localIndex(Map<String, String> environment) throws Exception {
        String endpoint = environment.getOrDefault("RAG_OLLAMA_BASE_URL", "http://localhost:11434");
        var uri = java.net.URI.create(endpoint);
        if (!Set.of("localhost", "127.0.0.1", "[::1]").contains(uri.getHost()) || !"http".equals(uri.getScheme()) || uri.getUserInfo() != null)
            throw new IllegalArgumentException("Private evaluation requires local embedding");
        String model = environment.getOrDefault("RAG_EMBEDDING_MODEL", "bge-m3");
        var embedding = OllamaEmbeddingModel.builder().ollamaApi(OllamaApi.builder().baseUrl(endpoint).build())
            .options(OllamaEmbeddingOptions.builder().model(model).build())
            .modelManagementOptions(ModelManagementOptions.builder().pullModelStrategy(PullModelStrategy.NEVER).build()).build();
        var p = new RagProperties(true, "", environment.getOrDefault("RAG_VECTOR_STORE_PATH", ".run-agent/rag/vector-store.json"), false,
            integer(environment, "RAG_CHUNK_SIZE", 800), integer(environment, "RAG_MIN_CHUNK_SIZE_CHARS", 350),
            integer(environment, "RAG_MIN_CHUNK_LENGTH_TO_EMBED", 10), integer(environment, "RAG_MAX_NUM_CHUNKS", 5000),
            integer(environment, "RAG_TOP_K", 5), Double.parseDouble(environment.getOrDefault("RAG_SIMILARITY_THRESHOLD", "0.5")),
            Duration.ofSeconds(60), RagProperties.ChunkMode.valueOf(environment.getOrDefault("RAG_CHUNK_MODE", "FLAT")
                .toUpperCase(java.util.Locale.ROOT)), Boolean.parseBoolean(environment.get("RAG_RERANK_ENABLED")), false,
            Double.parseDouble(environment.getOrDefault("RAG_UNDETERMINED_SIMILARITY_THRESHOLD",
                Double.toString(RagProperties.DEFAULT_UNDETERMINED_THRESHOLD))));
        // Load only; missing index/source never causes an automatic rebuild of private books.
        if (!Files.isRegularFile(Path.of(p.vectorStorePath()))) throw new IllegalStateException("Local index unavailable");
        var index = new KnowledgeIndexService(p, embedding, new KnowledgeDocumentLoader(), model, endpoint, ObservationRegistry.NOOP);
        index.initialize();
        var beans = new StaticListableBeanFactory(Map.of("knowledgeIndex", index));
        return new LocalIndex(new KnowledgeSearchService(p, beans.getBeanProvider(KnowledgeIndexService.class), ObservationTestSupport.noop()),
            index, p);
    }
    public static CaseResult score(GoldenCase item, List<Document> documents) {
        Map<String, Double> metrics;
        boolean pass;
        if (item.expectedNoContext()) {
            pass = documents.isEmpty();
            metrics = Map.of("localNoContextAccuracy", pass ? 1.0 : 0.0);
        } else if (!item.relevantDocumentIds().isEmpty()) {
            var score = EvaluationMetrics.retrieval(item.relevantDocumentIds(), documents.stream().map(Document::getId).toList(), item.k());
            pass = score.recall() == 1.0;
            metrics = Map.of("localRecallAtK", score.recall(), "localPrecisionAtK", score.precision(), "localMrr", score.reciprocalRank());
        } else {
            pass = documents.stream().limit(item.k()).anyMatch(doc -> item.expectedSourceTitle().equals(value(doc, "sourceTitle"))
                && (item.expectedChapter() == null || item.expectedChapter().equals(value(doc, "chapter")))
                && (item.expectedPage() == null || item.expectedPage().equals(value(doc, "pageNumber"))));
            metrics = Map.of("localSourceHit", pass ? 1.0 : 0);
        }
        return new CaseResult(item.id(), Category.LOCAL_PRIVATE_DATASET, Evidence.LOCAL_PRIVATE_DATASET, pass ? Status.PASS : Status.FAIL,
            metrics, pass ? Reason.OK : Reason.RETRIEVAL_BELOW_THRESHOLD);
    }
    static CaseResult scoreBookEvidence(GoldenCase item, KnowledgeSearchService.BookMatches matches, boolean reranked) {
        var result = score(item, matches.selected());
        var metrics = new HashMap<>(result.metrics());
        score(item, matches.candidates().stream().limit(item.k()).toList()).metrics()
                .forEach((name, value) -> metrics.put("vector_" + name, value));
        if (reranked && !item.relevantDocumentIds().isEmpty()) {
            var candidates = matches.candidates().stream().map(Document::getId).toList();
            metrics.put("localCandidateRecallAt12", EvaluationMetrics.retrieval(item.relevantDocumentIds(), candidates, 12).recall());
        }
        if (reranked) metrics.put("localRerankMillis", matches.rerankNanos() / 1_000_000.0);
        return new CaseResult(result.caseId(), result.category(), result.evidence(), result.status(), metrics, result.reasonCode());
    }

    public static DatasetIdentity identity(Path golden) throws Exception {
        byte[] bytes = Files.readAllBytes(golden);
        String version;
        try { version = safeId(EvaluationFixtures.JSON.readTree(bytes).path("datasetVersion").asText()); }
        catch (RuntimeException e) { version = "invalid"; }
        return new DatasetIdentity(version, EvaluationReportWriter.checksum(bytes));
    }
    private static String value(Document document, String key) { return String.valueOf(document.getMetadata().get(key)); }
    private static int integer(Map<String, String> environment, String name, int fallback) { return Integer.parseInt(environment.getOrDefault(name, Integer.toString(fallback))); }
}
