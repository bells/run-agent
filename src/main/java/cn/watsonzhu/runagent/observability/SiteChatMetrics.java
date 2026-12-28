package cn.watsonzhu.runagent.observability;

import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import cn.watsonzhu.runagent.evidence.ForecastRequest;
import cn.watsonzhu.runagent.evidence.TopicEvidence;
import cn.watsonzhu.runagent.service.AdviceCandidate.Topic;
import cn.watsonzhu.runagent.service.AdvicePlan;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.Weather;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.Bundle;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.EvidenceStatus;
import cn.watsonzhu.runagent.marathon.MarathonChat.EvidenceOutcome;
import cn.watsonzhu.runagent.service.SiteChatRoute.Intent;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

@Component
public final class SiteChatMetrics {
    private static final Logger log = LoggerFactory.getLogger(SiteChatMetrics.class);
    private static final SiteChatMetrics DEFAULT = new SiteChatMetrics(Metrics.globalRegistry);
    private final MeterRegistry meters;
    private final ObservationRegistry observations;

    public SiteChatMetrics(MeterRegistry meters) {
        this(meters, ObservationRegistry.NOOP);
    }

    @Autowired
    public SiteChatMetrics(MeterRegistry meters, ObservationRegistry observations) {
        this.meters = meters;
        this.observations = observations;
    }

    public <T> T books(Supplier<T> action) {
        return ToolObservation.BOOKS.call(observations, action);
    }

    public static SiteChatMetrics defaultRegistry() {
        return DEFAULT;
    }

    public Turn start() {
        return start(null);
    }

    public Turn start(String requestId) {
        return new Turn(requestId);
    }

    public <T> T stage(Stage stage, Supplier<T> action) {
        return meters.timer("runagent.chat.stage.duration", "stage", label(stage)).record(action);
    }

    public <T> Mono<T> asyncStage(Stage stage, Mono<T> action) {
        return Mono.defer(() -> {
            long started = System.nanoTime();
            return action.doFinally(signal -> meters.timer("runagent.chat.stage.duration", "stage", label(stage))
                    .record(System.nanoTime() - started, TimeUnit.NANOSECONDS));
        });
    }

    /** Time from the request to the first streamed text. Routing and evidence finish before any text can go out. */
    public void firstDelta(Intent intent, long nanos) {
        meters.timer("runagent.chat.stream.first_delta", "intent", label(intent)).record(nanos, TimeUnit.NANOSECONDS);
    }

    public void degraded(Stage stage) {
        meters.counter("runagent.chat.degraded", "stage", label(stage)).increment();
    }

    private void evidence(Stage stage, Enum<?> outcome) {
        meters.counter("runagent.chat.evidence", "source", label(stage), "outcome", label(outcome)).increment();
    }

    /**
     * How one cited answer ended. Only PARSED is a full answer, so every other outcome is also a degradation.
     * EXCERPT_BLOCKED means a paragraph that copied a book passage was withheld.
     */
    public enum CitedOutcome { PARSED, SALVAGED, DECLINED, REJECTED, EXCERPT_BLOCKED, FALLBACK, FALLBACK_FAILED }

    public void cited(CitedOutcome outcome) {
        meters.counter("runagent.chat.cited_answer", "outcome", label(outcome)).increment();
        if (outcome != CitedOutcome.PARSED) degraded(Stage.MODEL);
    }

    public enum AssessmentOutcome { ANSWERED, LOCAL_FALLBACK, CLARIFY, REJECTED }

    public void assessment(AssessmentOutcome outcome) {
        meters.counter("runagent.chat.performance_assessment", "outcome", label(outcome)).increment();
    }

    public enum UnderstandingOutcome {
        ACCEPTED, REDACTED, PERMIT_REJECTED, TIMEOUT, PROVIDER_ERROR, INVALID_SCHEMA, SEMANTIC_REJECTED
    }

    public void plan(AdvicePlan plan) {
        meters.counter("runagent.chat.advice.plan", "reason", label(plan.reason())).increment();
    }

    public void coverage(Topic topic, TopicEvidence.Status status) {
        meters.counter("runagent.chat.topic.coverage", "topic", label(topic), "status", label(status)).increment();
    }

    public void forecast(ForecastRequest.Kind kind, Weather card) {
        String outcome = card.failure() != null ? label(card.failure()) : label(card.status());
        meters.counter("runagent.chat.forecast.plan", "kind", label(kind), "outcome", outcome).increment();
    }

    public void understanding(UnderstandingOutcome outcome) {
        meters.counter("runagent.chat.understanding", "outcome", label(outcome)).increment();
        if (outcome != UnderstandingOutcome.ACCEPTED) degraded(Stage.SITE_INTENT_MODEL);
    }

    public enum Stage { ROUTE, SITE_INTENT_MODEL, INTENT_MODEL, RACE, RACE_SEARCH, RACE_EXTRACT, OWNER_STATS, BOOKS, WEATHER, WEB_SEARCH, MODEL }
    public enum Outcome { ANSWERED, SOURCED, PARTIAL, NO_EVIDENCE, NEEDS_DETAILS, DEGRADED, RATE_LIMITED, ERROR }

    public final class Turn implements AutoCloseable {
        private final long started = System.nanoTime();
        private Intent intent = Intent.UNDETERMINED;
        private Outcome outcome = Outcome.ERROR;
        private String path;
        private final String requestId;

        private final Observation observation;
        private final Observation.Scope scope;
        private final ToolObservation.Counts counts = new ToolObservation.Counts();

        private Turn(String requestId) {
            this.requestId = requestId;
            observation = Observation.createNotStarted("runagent.chat.turn", observations);
            if (requestId != null) observation.highCardinalityKeyValue("requestId", requestId);
            if (!observation.isNoop()) observation.getContext().put(ToolObservation.Counts.class, counts);
            scope = observation.isNoop() ? Observation.Scope.NOOP : observation.start().openScope();
        }

        // 记录实际执行路径。身份相同的请求仍可读取不同范围的快照，不能用此标签推断数据范围。
        public void orchestration(boolean owner) { path = owner ? "owner_supervisor" : "visitor_workflow"; }

        public void web(EvidenceStatus status) { recordEvidence(Stage.WEB_SEARCH, status); }

        public void intent(Intent intent) {
            this.intent = intent;
        }

        public Intent routeIntent() { return intent; }

        public void outcome(Outcome outcome) {
            this.outcome = outcome;
        }

        public void race(EvidenceOutcome result) {
            intent = Intent.RACE_AND_ATHLETE_INFO;
            if (result != EvidenceOutcome.NOT_REQUESTED) evidence(Stage.RACE, result);
            outcome = switch (result) {
                case SOURCED -> Outcome.SOURCED;
                case PARTIAL -> Outcome.PARTIAL;
                case NO_EVIDENCE -> Outcome.NO_EVIDENCE;
                case DEGRADED -> Outcome.DEGRADED;
                case NEEDS_DETAILS -> Outcome.NEEDS_DETAILS;
                case NOT_REQUESTED -> Outcome.ANSWERED;
            };
            if (outcome == Outcome.DEGRADED || outcome == Outcome.PARTIAL) degraded(Stage.RACE);
        }

        public void bundle(Bundle bundle) {
            if (bundle == null) return;
            recordEvidence(Stage.BOOKS, bundle.evidence().knowledge().status());
            var weather = bundle.evidence().weather();
            recordEvidence(Stage.WEATHER, weather.status());
            if (weather.failure() != null) {
                meters.counter("runagent.chat.weather.failure", "reason", label(weather.failure())).increment();
                log.info("Site chat weather requestId={} status={} reason={}", requestId, weather.status(), weather.failure());
            }
        }

        private void recordEvidence(Stage stage, EvidenceStatus status) {
            if (status == EvidenceStatus.NOT_REQUESTED) return;
            evidence(stage, status);
            if (status == EvidenceStatus.UNAVAILABLE) degraded(stage);
        }

        @Override
        public void close() {
            int tavily = counts.tavily.get();
            int calls = counts.calls.get();
            try {
                observation.lowCardinalityKeyValue("intent", label(intent)).lowCardinalityKeyValue("outcome", label(outcome))
                        .lowCardinalityKeyValue("tavily", tavily == 0 ? "not_called" : "called")
                        .highCardinalityKeyValue("tavily.calls", Integer.toString(tavily))
                        .highCardinalityKeyValue("tool.calls", Integer.toString(calls));
                if (!observation.isNoop()) {
                    log.info("chat_tools requestId={} intent={} outcome={} calls={} tavilyCalls={}",
                            requestId, intent, outcome, calls, tavily);
                }
            } finally {
                scope.close();
                observation.stop();
            }
            if (path != null) {
                meters.timer("runagent.chat.path.duration", "path", path, "intent", label(intent), "outcome", label(outcome))
                        .record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
            }
            meters.timer("runagent.chat.duration", "intent", label(intent), "outcome", label(outcome))
                    .record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
        }
    }

    private static String label(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
