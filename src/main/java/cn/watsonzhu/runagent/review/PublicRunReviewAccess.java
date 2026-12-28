package cn.watsonzhu.runagent.review;

import java.time.Duration;
import java.util.Arrays;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "run-agent.run-review.enabled", havingValue = "true")
public final class PublicRunReviewAccess {
    private static final Pattern RUN_ID = Pattern.compile("[1-9][0-9]{0,15}");
    private final Mono<Set<Long>> allowedIds;

    public PublicRunReviewAccess(
            @Value("${run-agent.public-api.review-all-published:false}") boolean allPublished,
            @Value("${run-agent.public-api.review-ids:}") String publicRunIds,
            @Value("${run-agent.run-review.evidence-base-url:}") String baseUrl, ObjectMapper json) {
        // Access checks apply even when generation is paused and only saved reports can be read.
        allowedIds = allPublished
                ? new HttpRunReviewEvidenceSource(baseUrl, json).publishedIds(Duration.ofSeconds(15))
                : Mono.just(parsePublicRunIds(publicRunIds));
    }

    public Mono<Boolean> allows(long id) {
        return allowedIds.map(ids -> ids.contains(id));
    }

    public static long parseRunId(String value) {
        if (!RUN_ID.matcher(value).matches()) return 0;
        long id = Long.parseLong(value);
        return RunReviewEvidence.validRunId(id) ? id : 0;
    }

    private static Set<Long> parsePublicRunIds(String value) {
        if (value.isBlank()) return Set.of();
        return Arrays.stream(value.split(",", -1)).map(String::strip).map(id -> {
            long parsed = parseRunId(id);
            if (parsed == 0) throw new IllegalArgumentException("Public review allowlist contains an invalid run ID");
            return parsed;
        }).collect(Collectors.toUnmodifiableSet());
    }
}
