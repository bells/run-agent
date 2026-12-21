package cn.watsonzhu.runagent.observability;

import java.util.concurrent.TimeoutException;

import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ToolObservationTest {
    @Test
    void eachSubscriptionHasOneTerminalResultIncludingCancellation() {
        var meters = new SimpleMeterRegistry();
        var registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(new DefaultMeterObservationHandler(meters));
        var stalled = ToolObservation.REPORT_NEWS.observe(registry, Mono.never());
        assertThat(meters.find("runagent.tool.call").timers()).isEmpty();
        var subscription = stalled.subscribe();
        subscription.dispose();
        subscription.dispose();
        assertThatThrownBy(() -> ToolObservation.REPORT_NEWS.observe(registry,
                Mono.error(new TimeoutException("private detail"))).block()).hasCauseInstanceOf(TimeoutException.class);
        ToolObservation.REPORT_NEWS.observe(registry, Mono.just(new JsonMapper().readTree("{}"))).block();
        for (String result : new String[]{"cancelled", "timeout", "invalid_response"}) {
            assertThat(meters.get("runagent.tool.call").tags("tool", "tavily", "operation", "race_report_news",
                    "outcome", result).timer().count()).isOne();
        }
        assertThat(registry.getCurrentObservation()).isNull();
    }
}
