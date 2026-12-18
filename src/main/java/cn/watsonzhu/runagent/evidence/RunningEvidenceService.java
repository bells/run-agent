package cn.watsonzhu.runagent.evidence;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.config.RagProperties;
import cn.watsonzhu.runagent.observability.SiteChatMetrics;
import cn.watsonzhu.runagent.observability.SiteChatMetrics.Stage;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import cn.watsonzhu.runagent.rag.KnowledgeSearchService;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

@Service
public class RunningEvidenceService {
    private static final int MAX_EXCERPTS = 3;
    private final KnowledgeSearchService knowledge;
    private final WeatherEvidenceService forecasts;
    private final RagProperties properties;
    private final SiteChatMetrics metrics;
    private final Scheduler io = Schedulers.newBoundedElastic(4, 8, "running-evidence");

    public RunningEvidenceService(KnowledgeSearchService knowledge, WeatherEvidenceService forecasts, RagProperties properties) {
        this(knowledge, forecasts, properties, SiteChatMetrics.defaultRegistry());
    }

    @Autowired
    public RunningEvidenceService(KnowledgeSearchService knowledge, WeatherEvidenceService forecasts, RagProperties properties,
                                  SiteChatMetrics metrics) {
        this.knowledge = knowledge;
        this.forecasts = forecasts;
        this.properties = properties;
        this.metrics = metrics;
    }

    public Bundle collect(String topic, AdviceContext context) {
        return collect(topic, context, false, properties.similarityThreshold());
    }

    public boolean citationsEnabled() {
        return properties.citationsEnabled();
    }

    public Bundle collectForChat(String topic, AdviceContext context) {
        return collect(topic, context, citationsEnabled(), properties.similarityThreshold());
    }

    /** For a question neither the rules nor the classifier could place: keep only passages clearly related to it. */
    public Bundle collectForUndetermined(String topic, AdviceContext context) {
        return collect(topic, context, citationsEnabled(), properties.undeterminedThreshold());
    }

    private Bundle collect(String topic, AdviceContext context, boolean cite, double threshold) {
        var bookEvidence = Mono.fromCallable(() -> retrieve(topic, cite, threshold))
                .subscribeOn(io).timeout(Duration.ofSeconds(3))
                .onErrorReturn(Books.withStatus(EvidenceStatus.UNAVAILABLE));
        if (topic != null && !topic.isBlank()) bookEvidence = metrics.asyncStage(Stage.BOOKS, bookEvidence);
        return Mono.zip(bookEvidence, forecast(context), (books, weather) -> {
            String contextText = "Knowledge status: " + books.evidence().status()
                    + "\n" + books.promptContext()
                    + "\nWeather status: " + weather.status()
                    + (weather.status() == EvidenceStatus.READY ? "\n" + weather + "\n" + weather.sessionGuidance() : "");
            return new Bundle(new Evidence(books.evidence(), weather), contextText, books.excerpts(), books.citationCandidates());
        }).block();
    }

    public Weather weather(AdviceContext context) {
        return forecast(context).block();
    }

    private Mono<Weather> forecast(AdviceContext context) {
        if (context.city() == null) {
            return Mono.just(Weather.status(EvidenceStatus.NOT_REQUESTED));
        }
        return metrics.asyncStage(Stage.WEATHER, Mono.fromCallable(() -> forecasts.read(context))
                .subscribeOn(io).timeout(Duration.ofSeconds(5))
                .onErrorReturn(TimeoutException.class, Weather.failed(WeatherFailure.TIMEOUT))
                .onErrorReturn(Weather.failed(WeatherFailure.UNEXPECTED)));
    }

    private Books retrieve(String topic, boolean cite, double threshold) {
        if (topic == null || topic.isBlank()) {
            return Books.withStatus(EvidenceStatus.NOT_REQUESTED);
        }
        if (!knowledge.isAvailable()) {
            return Books.withStatus(EvidenceStatus.UNAVAILABLE);
        }
        var matches = knowledge.retrieveBookEvidence(UUID.randomUUID().toString(), topic, threshold).selected();
        List<Source> sources = new ArrayList<>();
        List<CitationCandidate> citationCandidates = new ArrayList<>();
        StringBuilder promptContext = new StringBuilder();
        List<String> excerpts = new ArrayList<>();
        for (var match : matches) {
            if (excerpts.size() == MAX_EXCERPTS) break;
            Object rawTitle = match.getMetadata().get("sourceTitle");
            String text = match.getText();
            if (!(rawTitle instanceof String title) || title.isBlank() || text == null || text.isBlank()) continue;
            Object rawChapter = match.getMetadata().get("chapter");
            var source = new Source(truncate(title, 160),
                    rawChapter instanceof String chapter ? truncate(chapter, 160) : null);
            if (!sources.contains(source)) sources.add(source);
            String excerpt = KnowledgeSearchService.bookEvidence(text);
            excerpts.add(excerpt);
            if (cite) {
                citationCandidates.add(new CitationCandidate(match.getId(), source));
                promptContext.append("[E").append(citationCandidates.size()).append("] ");
            }
            promptContext.append("Retrieved from ").append(source.title());
            if (source.chapter() != null) promptContext.append(" / ").append(source.chapter());
            promptContext.append(":\n").append(excerpt).append("\n\n");
        }
        EvidenceStatus status = sources.isEmpty() ? EvidenceStatus.NO_MATCH : EvidenceStatus.READY;
        return new Books(new Knowledge(status, List.copyOf(sources)), promptContext.toString(), List.copyOf(excerpts),
                List.copyOf(citationCandidates));
    }

    private static String truncate(String text, int maxCodePoints) {
        int size = text.codePointCount(0, text.length());
        return text.substring(0, text.offsetByCodePoints(0, Math.min(size, maxCodePoints)));
    }

    @PreDestroy
    void close() {
        io.dispose();
    }

    public enum EvidenceStatus { READY, NOT_REQUESTED, UNAVAILABLE, NO_MATCH }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Source(String title, String chapter) { }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Citation(int number, String chunkId, String title, String chapter) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Knowledge(EvidenceStatus status, List<Source> sources, List<Citation> citations) {
        public Knowledge(EvidenceStatus status, List<Source> sources) {
            this(status, sources, null);
        }
    }

    public record CitationCandidate(String chunkId, Source source) { }

    public enum WeatherFailure {
        CATALOG_UNAVAILABLE, SEARCH_TOOL_MISSING, FORECAST_TOOL_MISSING, SEARCH_FAILED, FORECAST_FAILED,
        INVALID_RESPONSE, LOCATION_NO_MATCH, INVALID_LOCATION, OUTSIDE_WINDOW, HOUR_MISSING,
        MEASUREMENTS_MISSING, TIMEOUT, UNEXPECTED
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DailyForecast(LocalDate date, Double minTemperatureC, Double maxTemperatureC,
                                Integer maxPrecipitationProbability, Double maxWindKph) {
        public boolean hasMeasurements() {
            return minTemperatureC != null || maxTemperatureC != null || maxPrecipitationProbability != null
                    || maxWindKph != null;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Weather(EvidenceStatus status, String city, String timezone, String validAt,
                          String observedAt, Double temperatureC, Double apparentTemperatureC,
                          Integer precipitationProbability, Double windKph, Integer europeanAqi,
                          @JsonIgnore Double gustKph,
                          @JsonIgnore Integer weatherCode,
                          @JsonIgnore List<DailyForecast> raceDays,
                          @JsonProperty("dailyForecasts") @JsonInclude(JsonInclude.Include.NON_EMPTY) List<DailyForecast> chatDays,
                          @JsonIgnore WeatherFailure failure) {
        public Weather {
            raceDays = raceDays == null ? List.of() : List.copyOf(raceDays);
            chatDays = chatDays == null ? List.of() : List.copyOf(chatDays);
        }

        // Race preparation keeps its original internal-only evidence contract.
        public List<DailyForecast> dailyForecasts() {
            return chatDays.isEmpty() ? raceDays : chatDays;
        }

        public Weather(EvidenceStatus status, String city, String timezone, String validAt,
                       String observedAt, Double temperatureC, Double apparentTemperatureC,
                       Integer precipitationProbability, Double windKph, Integer europeanAqi,
                       Double gustKph, Integer weatherCode, List<DailyForecast> raceDays) {
            this(status, city, timezone, validAt, observedAt, temperatureC, apparentTemperatureC,
                    precipitationProbability, windKph, europeanAqi, gustKph, weatherCode, raceDays, List.of(), null);
        }

        static Weather daily(String city, String timezone, String observedAt, List<DailyForecast> days, boolean race) {
            return new Weather(EvidenceStatus.READY, city, timezone, null, observedAt, null, null, null,
                    null, null, null, null, race ? days : List.of(), race ? List.of() : days, null);
        }

        static Weather failed(WeatherFailure reason) {
            var status = switch (reason) {
                case LOCATION_NO_MATCH, OUTSIDE_WINDOW -> EvidenceStatus.NO_MATCH;
                default -> EvidenceStatus.UNAVAILABLE;
            };
            return new Weather(status, null, null, null, null, null, null, null, null, null,
                    null, null, List.of(), List.of(), reason);
        }

        public Weather(EvidenceStatus status, String city, String timezone, String validAt,
                       String observedAt, Double temperatureC, Double apparentTemperatureC,
                       Integer precipitationProbability, Double windKph, Integer europeanAqi) {
            this(status, city, timezone, validAt, observedAt, temperatureC, apparentTemperatureC,
                    precipitationProbability, windKph, europeanAqi, null, null, List.of());
        }

        public boolean hasAdverseConditions() {
            boolean severeWeather = weatherCode != null && switch (weatherCode) {
                case 56, 57, 65, 66, 67, 71, 73, 75, 77, 82, 85, 86, 95, 96, 99 -> true;
                default -> false;
            };
            boolean strongWind = (windKph != null && windKph >= 40) || (gustKph != null && gustKph >= 60);
            Double feelsLike = apparentTemperatureC == null ? temperatureC : apparentTemperatureC;
            return status == EvidenceStatus.READY && (severeWeather || strongWind
                    || (feelsLike != null && feelsLike <= -15) || (europeanAqi != null && europeanAqi > 60));
        }

        private String sessionGuidance() {
            if (!dailyForecasts().isEmpty()) {
                return "Daily city forecasts only. Use measurements for their stated local date. A daily range or "
                        + "maximum is not a race-start measurement. State when a requested day has no measurements.";
            }
            if (hasAdverseConditions()) {
                return "Conservative session guidance: recommend rescheduling outdoor running or indoor aerobic work. "
                        + "Explain the applicable measured weather risk and keep the indoor option practical.";
            }
            return "Session guidance: distinguish a short easy run from intervals or a long run. "
                    + "Report precipitation as probability, and disclose missing observations, including AQI if absent. "
                    + "Weather evidence alone cannot establish route safety.";
        }

        static Weather status(EvidenceStatus status) {
            return new Weather(status, null, null, null, null, null, null, null, null, null);
        }
    }

    public record Evidence(Knowledge knowledge, Weather weather) {
        public Evidence withCitations(List<Citation> citations) {
            if (citations.isEmpty()) return this;
            return new Evidence(new Knowledge(knowledge.status(), knowledge.sources(), List.copyOf(citations)), weather);
        }
    }

    private record Books(Knowledge evidence, String promptContext, List<String> excerpts,
                         List<CitationCandidate> citationCandidates) {
        static Books withStatus(EvidenceStatus status) {
            return new Books(new Knowledge(status, List.of()), "", List.of(), List.of());
        }
    }
    public record Bundle(Evidence evidence, String promptContext, List<String> excerpts,
                         List<CitationCandidate> citationCandidates) {
        private static final int VERBATIM_LIMIT = 96;
        private static final Pattern FORMATTING = Pattern.compile("[\\p{Z}\\p{P}\\p{S}\\s]+");

        public Bundle(Evidence evidence, String promptContext) {
            this(evidence, promptContext, List.of());
        }

        public Bundle(Evidence evidence, String promptContext, List<String> excerpts) {
            this(evidence, promptContext, excerpts, List.of());
        }

        public boolean allowsAnswer(String answer) {
            if (excerpts.isEmpty()) return true;
            String normalizedAnswer = FORMATTING.matcher(answer).replaceAll("");
            if (normalizedAnswer.length() < VERBATIM_LIMIT) return true;
            for (String excerpt : excerpts) {
                String text = FORMATTING.matcher(excerpt).replaceAll("");
                for (int start = 0; start <= text.length() - VERBATIM_LIMIT; start++) {
                    if (normalizedAnswer.contains(text.substring(start, start + VERBATIM_LIMIT))) return false;
                }
            }
            return true;
        }

        public static Bundle empty() {
            return new Bundle(new Evidence(new Knowledge(EvidenceStatus.NOT_REQUESTED, List.of()),
                    Weather.status(EvidenceStatus.NOT_REQUESTED)), "");
        }
    }
}
