package cn.watsonzhu.runagent.marathon;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static cn.watsonzhu.runagent.marathon.MarathonUpdates.Source;
import static cn.watsonzhu.runagent.marathon.RaceReportAudit.Decision.*;

/** One terminal decision per candidate. Never retain excerpts or URL parameters in telemetry. */
final class RaceReportAudit {
    enum Decision {
        INVALID_URL, DUPLICATE, EMPTY_EXCERPT, PUBLICATION_DATE, EVENT_MISMATCH, MULTIPLE_EVENTS,
        YEAR_MISSING, YEAR_CONFLICT, DAY_MISSING, DAY_CONFLICT, DISTANCE_MISMATCH, AMBIGUOUS_DISTANCE,
        GROUP_MISSING, GROUP_MISMATCH, UNSUPPORTED_DIVISION, UNSAFE_CONTEXT, NO_PLACING, NO_COUNT, COUNT_CONFLICT,
        NO_NEW_EVIDENCE, SOURCE_LIMIT, ACCEPTED
    }

    private static final Logger LOG = LoggerFactory.getLogger(RaceReportAudit.class);
    private final String requestId;
    private final Map<Source, Decision> decisions = new LinkedHashMap<>();
    private final Map<Decision, Integer> counts = new EnumMap<>(Decision.class);
    private final Map<String, Integer> channels = new LinkedHashMap<>();
    private int candidates;
    String model = "SKIPPED";
    int modelRows;
    long modelElapsedMs;
    String modelTokens = "UNKNOWN";
    int rejectedRows;
    String photoStatus = "SKIPPED";
    int photos;

    RaceReportAudit(String requestId) { this.requestId = requestId; }

    List<Source> distinct(List<Source> raw) {
        candidates = raw.size();
        var unique = new LinkedHashMap<String, Source>();
        for (var source : raw) {
            channels.merge(source.channel(), 1, Integer::sum);
            if (source.url() == null || MarathonUpdatesClient.sourceUrl(source.url().toASCIIString()) == null) {
                emit(source, INVALID_URL);
                continue;
            }
            unique.merge(RaceReport.sourceKey(source), source, (a, b) -> {
                boolean keep = a.text().length() >= b.text().length();
                emit(keep ? b : a, DUPLICATE);
                return keep ? a : b;
            });
        }
        return List.copyOf(unique.values());
    }

    void decide(Source source, Decision reason) { decisions.put(source, reason); }

    void finish(RaceReport.Focus focus) {
        decisions.forEach(this::emit);
        if (requestId == null) return;
        int accepted = counts.getOrDefault(ACCEPTED, 0);
        int duplicates = counts.getOrDefault(DUPLICATE, 0);
        counts.remove(ACCEPTED);
        counts.remove(DUPLICATE);
        LOG.info("race_report_audit requestId={} reportFocus={} candidates={} duplicates={} unique={} accepted={} "
                        + "rejected={} reasons={} channels={} model={} modelRows={} rejectedRows={} photos={} photoStatus={} modelElapsedMs={} modelTokens={}",
                requestId, focus, candidates, duplicates, decisions.size(), accepted,
                candidates - duplicates - accepted, counts, channels, model, modelRows, rejectedRows, photos, photoStatus, modelElapsedMs, modelTokens);
    }

    private void emit(Source source, Decision decision) {
        counts.merge(decision, 1, Integer::sum);
        if (requestId == null) return;
        boolean valid = decision != INVALID_URL;
        LOG.info("race_report_source requestId={} channel={} host={} sourceId={} decision={}",
                requestId, source.channel(), valid ? source.url().getHost() : "unknown",
                valid ? fingerprint(RaceReport.sourceKey(source)) : "unknown", decision);
    }

    private static String fingerprint(String url) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
