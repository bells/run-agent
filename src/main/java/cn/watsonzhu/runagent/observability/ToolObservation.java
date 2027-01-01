package cn.watsonzhu.runagent.observability;

import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.ObservationView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

/** Fixed operation names only. Never pass provider errors, arguments, URLs or content to an observation. */
public enum ToolObservation {
    OFFICIAL("tavily", "official"),
    REPORT_PHOTOS("publisher", "race_report_photos"),
    REPORT_NEWS("tavily", "race_report_news"),
    REPORT_WEB("tavily", "race_report_web"),
    REPORT_DETAILS("tavily", "race_report_details"),
    UPDATES_NEWS("tavily", "updates_news"),
    UPDATES_WEB("tavily", "updates_web"),
    CALENDAR("tavily", "calendar"),
    RESEARCH("tavily", "research"),
    NOTICE("official", "page"),
    IMAGE("official", "image"),
    LOCATION("weather_mcp", "openmeteo_search_locations"),
    FORECAST("weather_mcp", "openmeteo_get_forecast"),
    AIR("weather_mcp", "openmeteo_get_air_quality"),
    SUMMARY("running_mcp", "getRunningSummary"),
    BEST("running_mcp", "getPersonalBest"),
    RECENT("running_mcp", "getRecentRuns"),
    BOOKS("books", "retrieve");

    private static final Logger LOG = LoggerFactory.getLogger(ToolObservation.class);
    private final String tool;
    private final String operation;

    ToolObservation(String tool, String operation) {
        this.tool = tool;
        this.operation = operation;
    }

    static final class Counts {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger tavily = new AtomicInteger();
    }

    public <T> T call(ObservationRegistry registry, Supplier<T> supplier) {
        var attempt = new Attempt(registry, registry.getCurrentObservation());
        T result;
        try (var ignored = attempt.observation.openScope()) {
            result = supplier.get();
        } catch (RuntimeException | Error failure) {
            attempt.failed(failure);
            throw failure;
        }
        attempt.finish("success");
        return result;
    }

    /** Capture the parent while building the fan-out. Count each subscription separately, never the plan. */
    public <T> Mono<T> observe(ObservationRegistry registry, Mono<T> source) {
        var parent = registry.getCurrentObservation();
        return Mono.defer(() -> {
            var attempt = new Attempt(registry, parent);
            return source.doOnSuccess(value -> attempt.finish(outcome(value)))
                    .doOnError(attempt::failed)
                    .doOnCancel(() -> attempt.finish("cancelled"));
        });
    }

    private String outcome(Object value) {
        if (value == null) return "unavailable";
        if (value instanceof JsonNode response && tool.equals("tavily")) {
            var results = response.path("results");
            if (!results.isArray()) return "invalid_response";
            if (results.isEmpty()) return "empty";
        }
        return "success";
    }

    private final class Attempt {
        private final Observation observation;
        private final long started = System.nanoTime();
        private final AtomicBoolean finished = new AtomicBoolean();
        private final String requestId;

        Attempt(ObservationRegistry registry, Observation parent) {
            observation = Observation.createNotStarted("runagent.tool.call", registry)
                    .lowCardinalityKeyValue("tool", tool).lowCardinalityKeyValue("operation", operation);
            if (parent != null) observation.parentObservation(parent);
            String id = null;
            for (ObservationView current = parent; current != null; current = current.getContextView().getParentObservation()) {
                var context = current.getContextView();
                Counts counts = context.get(Counts.class);
                if (counts == null) continue;
                counts.calls.incrementAndGet();
                if ("tavily".equals(tool)) counts.tavily.incrementAndGet();
                var key = context.getHighCardinalityKeyValue("requestId");
                if (key != null) id = key.getValue();
                break;
            }
            requestId = id;
            if (requestId != null) observation.highCardinalityKeyValue("requestId", requestId);
            observation.start();
        }

        void failed(Throwable failure) {
            finish(failure instanceof TimeoutException ? "timeout"
                    : failure instanceof CancellationException ? "cancelled" : "error");
        }

        void finish(String outcome) {
            if (!finished.compareAndSet(false, true)) return;
            observation.lowCardinalityKeyValue("outcome", outcome);
            if (!"success".equals(outcome) && !"empty".equals(outcome) && !"cancelled".equals(outcome)) {
                observation.error(new ToolFailed());
            }
            // Reactor may complete on a different thread. Scope the log to this exact span.
            try (var ignored = observation.openScope()) {
                LOG.info("tool_call requestId={} tool={} operation={} outcome={} elapsedMs={}", requestId,
                        tool, operation, outcome, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            } finally {
                observation.stop();
            }
        }
    }

    private static final class ToolFailed extends RuntimeException {
        private ToolFailed() { super("Tool call failed", null, false, false); }
    }
}
