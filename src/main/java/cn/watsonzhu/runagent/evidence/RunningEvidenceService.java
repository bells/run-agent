package cn.watsonzhu.runagent.evidence;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.config.RagProperties;
import cn.watsonzhu.runagent.observability.SiteChatMetrics;
import cn.watsonzhu.runagent.observability.SiteChatMetrics.Stage;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import cn.watsonzhu.runagent.rag.KnowledgeSearchService;
import cn.watsonzhu.runagent.service.AdviceCandidate.Topic;
import cn.watsonzhu.runagent.service.AdvicePlan;
import jakarta.annotation.PreDestroy;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

@Service
public class RunningEvidenceService {
    private static final int MAX_EXCERPTS = 3;
    private static final int MAX_BOOK_QUERIES = 2;
    private static final Duration BOOK_TIMEOUT = Duration.ofSeconds(3);
    private final KnowledgeSearchService knowledge;
    private final WeatherEvidenceService forecasts;
    private final RagProperties properties;
    private final SiteChatMetrics metrics;
    private final boolean forecastPaused;
    private final Scheduler io = Schedulers.newBoundedElastic(4, 8, "running-evidence");

    public RunningEvidenceService(KnowledgeSearchService knowledge, WeatherEvidenceService forecasts, RagProperties properties) {
        this(knowledge, forecasts, properties, SiteChatMetrics.defaultRegistry());
    }

    public RunningEvidenceService(KnowledgeSearchService knowledge, WeatherEvidenceService forecasts, RagProperties properties,
                                  SiteChatMetrics metrics) {
        this(knowledge, forecasts, properties, metrics, false);
    }

    @Autowired
    RunningEvidenceService(KnowledgeSearchService knowledge, WeatherEvidenceService forecasts, RagProperties properties,
                           SiteChatMetrics metrics, @Value("${run-agent.private-chat.forecast-paused:false}") boolean forecastPaused) {
        this.forecastPaused = forecastPaused;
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

    public TopicEvidence collectForChat(AdvicePlan plan) {
        return collectForChat(plan, plan.forecast(), AdviceContext.NONE);
    }

    /** A verified race may resolve the planned window or supply the existing race-day forecast. */
    public TopicEvidence collectForChat(AdvicePlan plan, ForecastRequest request, AdviceContext raceDay) {
        var topics = TopicEvidence.knowledgeTopics(plan);
        var weather = request == null ? window(raceDay) : window(request);
        if (topics.isEmpty()) {
            return new TopicEvidence(bundle(Books.withStatus(EvidenceStatus.NOT_REQUESTED), weather.block()), Map.of());
        }
        var selection = Mono.defer(() -> {
            // 同一问题的多个主题共享检索时限。按原主题顺序汇总，让较快返回的主题不会抢占全部引用位置。
            long deadline = System.nanoTime() + BOOK_TIMEOUT.toNanos();
            return Flux.fromIterable(topics).take(MAX_BOOK_QUERIES)
                    .flatMapSequential(topic -> lookup(topic, plan, deadline), MAX_BOOK_QUERIES)
                    .collectList().map(results -> TopicEvidence.select(plan, results, MAX_EXCERPTS));
        });
        return Mono.zip(metrics.asyncStage(Stage.BOOKS, selection), weather, (selected, forecast) -> {
            var books = selected.documents().isEmpty() && selected.coverage().values().stream()
                    .anyMatch(item -> item.status() == TopicEvidence.Status.UNAVAILABLE)
                    ? Books.withStatus(EvidenceStatus.UNAVAILABLE) : books(selected.documents(), citationsEnabled());
            var bundle = bundle(books, forecast);
            var context = new StringBuilder(bundle.promptContext()).append("\nBook coverage for general principles only:");
            for (var topic : topics) {
                var item = selected.coverage().get(topic);
                metrics.coverage(topic, item.status());
                context.append("\n").append(topic).append(" ").append(item.status());
                if (citationsEnabled()) context.append(" ").append(item.ids());
            }
            return new TopicEvidence(new Bundle(bundle.evidence(), context.toString(), bundle.excerpts(),
                    bundle.citationCandidates(), bundle.forecastWindow()), selected.coverage());
        }).block();
    }

    private Mono<TopicEvidence.Result> lookup(Topic topic, AdvicePlan plan, long deadline) {
        var failed = new TopicEvidence.Result(topic, List.of(), true);
        var cancelled = new AtomicBoolean();
        return Mono.fromCallable(() -> {
            if (cancelled.get() || System.nanoTime() >= deadline || !knowledge.isAvailable()) return failed;
            if (cancelled.get() || System.nanoTime() >= deadline) return failed;
            var matches = metrics.books(() -> knowledge.retrieveBookEvidence(UUID.randomUUID().toString(),
                    TopicEvidence.policy(topic, plan).query(), properties.similarityThreshold()));
            return new TopicEvidence.Result(topic, matches.selected(), false);
        }).subscribeOn(io).doOnCancel(() -> cancelled.set(true))
                .timeout(Duration.ofNanos(Math.max(1, deadline - System.nanoTime()))).onErrorReturn(failed);
    }

    /** For a question neither the rules nor the classifier could place: keep only passages clearly related to it. */
    public Bundle collectForUndetermined(String topic, AdviceContext context) {
        return collect(topic, context, citationsEnabled(), properties.undeterminedThreshold());
    }

    private Bundle collect(String topic, AdviceContext context, boolean cite, double threshold) {
        return collect(topic, cite, threshold, window(context));
    }

    private Mono<ForecastWindow> window(AdviceContext context) {
        return forecast(context).map(value ->
                value.failure() == WeatherFailure.PAUSED ? ForecastWindow.failed(WeatherFailure.PAUSED)
                        : new ForecastWindow(value, "", false));
    }

    public Bundle collectForecast(String topic, ForecastRequest request, boolean unplaced) {
        return collect(topic, citationsEnabled(), unplaced ? properties.undeterminedThreshold() : properties.similarityThreshold(),
                window(request));
    }

    private Mono<ForecastWindow> window(ForecastRequest request) {
        Mono<ForecastWindow> weather;
        if (forecastPaused) weather = Mono.just(ForecastWindow.failed(WeatherFailure.PAUSED));
        else if (!request.ready()) weather = Mono.just(ForecastWindow.clarify(request));
        else weather = weatherStage(cancelled -> forecasts.read(request, cancelled), ForecastWindow::failed);
        return weather.doOnNext(window -> metrics.forecast(request.kind(), window.card()));
    }

    private Bundle collect(String topic, boolean cite, double threshold, Mono<ForecastWindow> forecast) {
        var bookEvidence = Mono.fromCallable(() -> retrieve(topic, cite, threshold))
                .subscribeOn(io).timeout(BOOK_TIMEOUT)
                .onErrorReturn(Books.withStatus(EvidenceStatus.UNAVAILABLE));
        if (topic != null && !topic.isBlank()) bookEvidence = metrics.asyncStage(Stage.BOOKS, bookEvidence);
        return Mono.zip(bookEvidence, forecast, RunningEvidenceService::bundle).block();
    }

    private static Bundle bundle(Books books, ForecastWindow window) {
        var weather = window.card();
        boolean planned = !window.summary().isEmpty();
        String contextText = "Knowledge status: " + books.evidence().status()
                + "\n" + books.promptContext()
                + "\nWeather status: " + weather.status()
                + (planned ? "\nHost-rendered forecast: " + window.summary()
                        + (window.adverse() ? "\nRecommend moving indoors or rescheduling." : "")
                        : weather.status() == EvidenceStatus.READY ? "\n" + weather + "\n" + weather.sessionGuidance() : "");
        return new Bundle(new Evidence(books.evidence(), weather), contextText, books.excerpts(),
                books.citationCandidates(), planned ? window : null);
    }

    public Weather weather(AdviceContext context) {
        return forecast(context).block();
    }

    private Mono<Weather> forecast(AdviceContext context) {
        if (context.city() == null) {
            return Mono.just(Weather.status(EvidenceStatus.NOT_REQUESTED));
        }
        if (forecastPaused) return Mono.just(Weather.failed(WeatherFailure.PAUSED));
        return weatherStage(cancelled -> forecasts.read(context, cancelled), Weather::failed);
    }

    private <T> Mono<T> weatherStage(Function<BooleanSupplier, T> read, Function<WeatherFailure, T> failed) {
        var cancelled = new AtomicBoolean();
        return metrics.asyncStage(Stage.WEATHER, Mono.fromCallable(() -> read.apply(cancelled::get))
                .subscribeOn(io).doOnCancel(() -> cancelled.set(true)).timeout(Duration.ofSeconds(5))
                .onErrorReturn(TimeoutException.class, failed.apply(WeatherFailure.TIMEOUT))
                .onErrorReturn(failed.apply(WeatherFailure.UNEXPECTED)));
    }

    private Books retrieve(String topic, boolean cite, double threshold) {
        if (topic == null || topic.isBlank()) {
            return Books.withStatus(EvidenceStatus.NOT_REQUESTED);
        }
        if (!knowledge.isAvailable()) {
            return Books.withStatus(EvidenceStatus.UNAVAILABLE);
        }
        var matches = metrics.books(() -> knowledge.retrieveBookEvidence(UUID.randomUUID().toString(), topic, threshold)).selected();
        return books(matches, cite);
    }

    private static Books books(List<Document> matches, boolean cite) {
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
        MEASUREMENTS_MISSING, TIMEOUT, PAUSED, UNEXPECTED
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
                         List<CitationCandidate> citationCandidates, @JsonIgnore ForecastWindow forecastWindow) {
        public Bundle(Evidence evidence, String promptContext, List<String> excerpts, List<CitationCandidate> citationCandidates) {
            this(evidence, promptContext, excerpts, citationCandidates, null);
        }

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
