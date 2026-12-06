package cn.watsonzhu.runagent.config;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;

@ConfigurationProperties(prefix = "run-agent.rag")
public record RagProperties(boolean enabled, String sourcePath, String vectorStorePath, boolean reindex,
        int chunkSize, int minChunkSizeChars, int minChunkLengthToEmbed, int maxNumChunks,
        int topK, double similarityThreshold, Duration timeout, ChunkMode chunkMode,
        boolean rerankEnabled, boolean citationsEnabled, double undeterminedSimilarityThreshold) {
    public enum ChunkMode { FLAT, SECTION }

    // bge-m3 scores unrelated questions mostly below this and running questions mostly above it.
    public static final double DEFAULT_UNDETERMINED_THRESHOLD = 0.6;

    @ConstructorBinding
    public RagProperties {
        if (chunkMode == null) chunkMode = ChunkMode.FLAT;
        if (chunkSize < 1 || minChunkSizeChars < 0 || minChunkLengthToEmbed < 0 || maxNumChunks < 1
                || topK < 1 || topK > 100 || !Double.isFinite(similarityThreshold)
                || similarityThreshold < 0 || similarityThreshold > 1
                || !Double.isFinite(undeterminedSimilarityThreshold)
                || undeterminedSimilarityThreshold < 0 || undeterminedSimilarityThreshold > 1
                || timeout == null || timeout.isNegative() || timeout.isZero()
                || vectorStorePath == null || vectorStorePath.isBlank()) {
            throw new IllegalArgumentException("Invalid RAG configuration");
        }
    }

    public RagProperties(boolean enabled, String sourcePath, String vectorStorePath, boolean reindex,
            int chunkSize, int minChunkSizeChars, int minChunkLengthToEmbed, int maxNumChunks,
            int topK, double similarityThreshold, Duration timeout) {
        this(enabled, sourcePath, vectorStorePath, reindex, chunkSize, minChunkSizeChars, minChunkLengthToEmbed,
                maxNumChunks, topK, similarityThreshold, timeout, ChunkMode.FLAT, false, false, DEFAULT_UNDETERMINED_THRESHOLD);
    }

    public RagProperties(boolean enabled, String sourcePath, String vectorStorePath, boolean reindex,
            int chunkSize, int minChunkSizeChars, int minChunkLengthToEmbed, int maxNumChunks,
            int topK, double similarityThreshold, Duration timeout, ChunkMode chunkMode,
            boolean rerankEnabled, boolean citationsEnabled) {
        this(enabled, sourcePath, vectorStorePath, reindex, chunkSize, minChunkSizeChars, minChunkLengthToEmbed,
                maxNumChunks, topK, similarityThreshold, timeout, chunkMode, rerankEnabled, citationsEnabled,
                DEFAULT_UNDETERMINED_THRESHOLD);
    }

    /** Questions the classifier could not place keep only passages that clearly relate to them. */
    public double undeterminedThreshold() {
        return Math.max(similarityThreshold, undeterminedSimilarityThreshold);
    }

    public TokenTextSplitter splitter() {
        return TokenTextSplitter.builder().withChunkSize(chunkSize).withMinChunkSizeChars(minChunkSizeChars)
                .withMinChunkLengthToEmbed(minChunkLengthToEmbed).withMaxNumChunks(maxNumChunks)
                .withKeepSeparator(true).withPunctuationMarks(List.of('。', '？', '！', '；', '\n', '.', '?', '!', ';'))
                .build();
    }
}
