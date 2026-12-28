package cn.watsonzhu.runagent.rag;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import cn.watsonzhu.runagent.config.RagProperties;
import cn.watsonzhu.runagent.config.RagProperties.ChunkMode;
import cn.watsonzhu.runagent.exception.KnowledgeBaseUnavailableException;

public class KnowledgeIndexService {
    private final io.micrometer.observation.ObservationRegistry observations;
    private static final Logger log = LoggerFactory.getLogger(KnowledgeIndexService.class);
    private static final String SECTION_VERSION = "section-v3";
    private final RagProperties properties;
    private final EmbeddingModel embeddingModel;
    private final KnowledgeDocumentLoader loader;
    private final String modelName;
    private final String endpoint;
    private volatile VectorStore readyStore;

    public KnowledgeIndexService(RagProperties properties, EmbeddingModel embeddingModel,
            KnowledgeDocumentLoader loader, String modelName, String endpoint, io.micrometer.observation.ObservationRegistry observations) {
        this.observations = observations;
        this.properties = properties;
        this.embeddingModel = embeddingModel;
        this.loader = loader;
        this.modelName = modelName;
        this.endpoint = endpoint;
    }

    public void initialize() {
        // 初始化完成前保持不可用。先在候选库上检查配置、文件完整性和片段数，再向检索线程发布。
        readyStore = null;
        long started = System.nanoTime();
        try {
            Path path = Path.of(properties.vectorStorePath()).toAbsolutePath();
            Path manifest = Path.of(path + ".manifest");
            SimpleVectorStore candidate = SimpleVectorStore.builder(embeddingModel).observationRegistry(observations)
                    .customObservationConvention(new cn.watsonzhu.runagent.observability.PrivacySafeVectorStoreConvention()).build();
            if (Files.exists(path) && !properties.reindex()) {
                Properties saved = new Properties();
                try (var input = Files.newInputStream(manifest)) { saved.load(input); }
                if (!fingerprint().equals(saved.getProperty("fingerprint"))) {
                    throw new IllegalStateException("Index configuration changed");
                }
                if (!checksum(path).equals(saved.getProperty("checksum"))) {
                    throw new IllegalStateException("Index persistence is incomplete or corrupted");
                }
                candidate.load(path.toFile());
                validateSavedStore(path, Integer.parseInt(saved.getProperty("chunks")));
                log.info("rag phase=LOADED chunks={} embeddingModel={} latencyMs={}",
                        saved.getProperty("chunks"), modelName, elapsed(started));
            } else {
                if (properties.sourcePath() == null || properties.sourcePath().isBlank()) {
                    throw new IllegalStateException("Source is required");
                }
                var documents = loader.load(Path.of(properties.sourcePath()), properties.chunkMode());
                var chunks = chunk(documents);
                log.info("rag phase=CHUNKED documents={} chunks={}", documents.size(), chunks.size());
                candidate.add(chunks);
                persist(candidate, path, manifest, chunks.size());
                log.info("rag phase=INDEXED documents={} chunks={} embeddingModel={} latencyMs={} bytes={}",
                        documents.size(), chunks.size(), modelName, elapsed(started), Files.size(path));
            }
            // Publish only after the whole index has been embedded, persisted and validated.
            readyStore = candidate;
        } catch (Exception exception) {
            // Reader/provider exceptions may contain local paths or book text. Never log their message/stack.
            log.warn("rag phase=UNAVAILABLE reason=INDEX_INITIALIZATION_FAILED latencyMs={} action=check_local_source_model_or_reindex",
                    elapsed(started));
        }
    }

    public List<Document> chunk(List<Document> documents) {
        var splitter = properties.splitter();
        if (properties.chunkMode() == ChunkMode.SECTION) {
            var chunks = new java.util.ArrayList<Document>();
            for (var section : documents) {
                var split = splitter.apply(List.of(section));
                verifyChunkCount(chunks.size() + split.size(), false);
                var metadata = section.getMetadata();
                String prefix = metadata.get("sourceId") + "|" + metadata.get("sourceRevision") + "|"
                        + metadata.get("sectionId") + "|" + chunkIdentity();
                for (int i = 0; i < split.size(); i++) {
                    String id = UUID.nameUUIDFromBytes((prefix + "|" + i).getBytes(StandardCharsets.UTF_8)).toString();
                    var chunkMetadata = new java.util.HashMap<>(metadata);
                    chunkMetadata.put("chunkIndex", i);
                    chunks.add(new Document(id, split.get(i).getText(), chunkMetadata));
                }
            }
            verifyChunkCount(chunks.size(), true);
            return List.copyOf(chunks);
        }
        var chunks = splitter.apply(documents);
        verifyChunkCount(chunks.size(), true);
        return chunks;
    }

    private void verifyChunkCount(int count, boolean complete) {
        // TokenTextSplitter appends remaining tokens when its loop limit is reached; reject that oversized tail.
        if ((complete && count == 0) || count > properties.maxNumChunks()) {
            throw new KnowledgeBaseUnavailableException("Knowledge chunk limit exceeded or no usable chunks.");
        }
    }

    public boolean isAvailable() { return readyStore != null; }

    public VectorStore store() {
        if (readyStore == null) throw new KnowledgeBaseUnavailableException("Knowledge index is not available.");
        return readyStore;
    }

    private void persist(SimpleVectorStore candidate, Path path, Path manifest, int count) throws Exception {
        Files.createDirectories(path.getParent());
        Path temporary = Files.createTempFile(path.getParent(), "index-", ".json");
        Path temporaryManifest = Files.createTempFile(path.getParent(), "index-", ".manifest");
        try {
            candidate.save(temporary.toFile());
            validateSavedStore(temporary, count);
            Properties info = new Properties();
            info.setProperty("fingerprint", fingerprint());
            info.setProperty("chunks", Integer.toString(count));
            info.setProperty("checksum", checksum(temporary));
            try (var output = Files.newOutputStream(temporaryManifest)) { info.store(output, "RunAgent RAG index"); }
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            Files.move(temporaryManifest, manifest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
            Files.deleteIfExists(temporaryManifest);
        }
    }

    private void validateSavedStore(Path path, int count) throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(path.toFile());
        if (!json.isObject() || count < 1 || count > properties.maxNumChunks() || json.size() != count) {
            throw new IllegalStateException("Invalid index");
        }
        int dimension = -1;
        for (var entry : json) {
            var vector = entry.path("embedding");
            if (!vector.isArray() || vector.isEmpty() || !entry.path("text").isTextual()
                    || entry.path("text").asText().isBlank()) throw new IllegalStateException("Invalid vector");
            if (dimension == -1) dimension = vector.size();
            if (dimension != vector.size()) throw new IllegalStateException("Inconsistent dimensions");
            double norm = 0;
            for (var value : vector) {
                if (!value.isNumber() || !Double.isFinite(value.asDouble())) throw new IllegalStateException("Invalid vector");
                norm += value.asDouble() * value.asDouble();
            }
            if (norm == 0) throw new IllegalStateException("Zero vector");
        }
        log.info("rag phase=VALIDATED chunks={} dimension={}", count, dimension);
    }

    private String fingerprint() throws Exception {
        String identity = modelName + "|" + endpoint + "|" + chunkIdentity();
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8)));
    }

    private String chunkIdentity() {
        return properties.chunkSize() + "|" + properties.minChunkSizeChars() + "|" + properties.minChunkLengthToEmbed()
                + (properties.chunkMode() == ChunkMode.FLAT ? "|v05" : "|" + SECTION_VERSION);
    }

    static String checksum(Path path) throws java.security.NoSuchAlgorithmException, java.io.IOException {
        var digest = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(path)) {
            byte[] buffer = new byte[8192];
            int length;
            while ((length = input.read(buffer)) != -1) digest.update(buffer, 0, length);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static long elapsed(long started) { return (System.nanoTime() - started) / 1_000_000; }
}
