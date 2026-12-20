package cn.watsonzhu.runagent.evidence;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Set;

import cn.watsonzhu.runagent.config.RagProperties;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.EvidenceStatus;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.Weather;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.DailyForecast;
import cn.watsonzhu.runagent.mcp.McpCatalog;
import cn.watsonzhu.runagent.observability.SiteChatMetrics;
import cn.watsonzhu.runagent.rag.KnowledgeSearchService;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import tools.jackson.databind.json.JsonMapper;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Real evidence assembly over synthetic books and a weather service that answers for the named cities only. */
public final class EvidenceTestSupport {
    private EvidenceTestSupport() { }

    public static RunningEvidenceService synthetic(KnowledgeSearchService knowledge, RagProperties properties,
                                                   SiteChatMetrics metrics, Set<String> cities) {
        var weather = mock(WeatherEvidenceService.class);
        when(weather.read(any(AdviceContext.class), any())).thenAnswer(invocation -> {
            AdviceContext context = invocation.getArgument(0);
            // The real service cannot place a mangled city name either, so one fails the contract tier too.
            return cities.contains(context.city()) ? ready(context) : Weather.status(EvidenceStatus.NO_MATCH);
        });
        return new RunningEvidenceService(knowledge, weather, properties, metrics);
    }

    public static RunningEvidenceService synthetic(KnowledgeSearchService knowledge, RagProperties properties,
                                                   SiteChatMetrics metrics, McpCatalog catalog, Clock clock) {
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("weather", catalog);
        var weather = new WeatherEvidenceService(beans.getBeanProvider(McpCatalog.class), new JsonMapper(), clock);
        return new RunningEvidenceService(knowledge, weather, properties, metrics);
    }

    private static Weather ready(AdviceContext context) {
        var now = LocalDateTime.of(2026, 12, 18, 9, 0);
        var observedAt = now.toInstant(ZoneOffset.ofHours(8)).toString();
        if (context.forecastPeriod() != null) {
            var dates = context.forecastPeriod().dates(now.toLocalDate());
            var days = dates.start().datesUntil(dates.end().plusDays(1))
                    .map(date -> new DailyForecast(date, 12., 18., 10, 12.)).toList();
            return Weather.daily(context.city(), "Asia/Shanghai", observedAt, days, false);
        }
        return new Weather(EvidenceStatus.READY, context.city(), "Asia/Shanghai", context.resolveTime(now).toString(),
                observedAt, 18.0, 17.0, 10, 12.0, 42);
    }

    public static void close(RunningEvidenceService evidence) { evidence.close(); }

    /** A store document; the text is synthetic and self-authored. */
    public static Document book(String id, String chapter, String text) {
        return Document.builder().id(id).text(text).metadata(java.util.Map.of("sourceTitle", "合成训练指南", "chapter", chapter))
                .build();
    }
}
