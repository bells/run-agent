package cn.watsonzhu.runagent.controller;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import cn.watsonzhu.runagent.agent.RunAgentService;
import cn.watsonzhu.runagent.evidence.SiteResearch;
import cn.watsonzhu.runagent.conversation.ChatHistory;
import cn.watsonzhu.runagent.evidence.AdviceContext;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.Evidence;
import cn.watsonzhu.runagent.exception.AiRequestException;
import cn.watsonzhu.runagent.marathon.MarathonChat;
import cn.watsonzhu.runagent.observability.SiteChatMetrics;
import cn.watsonzhu.runagent.observability.SiteChatMetrics.Outcome;
import cn.watsonzhu.runagent.service.SiteChatIntentRouter;
import cn.watsonzhu.runagent.service.SiteTrainingChat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;

import static cn.watsonzhu.runagent.controller.PrivateApiAccess.error;

@RestController
@ConditionalOnProperty(name = "run-agent.private-chat.enabled", havingValue = "true")
public class PrivateChatController {
    static final String REQUEST_ID_HEADER = "X-Request-Id";
    private static final Logger LOGGER = LoggerFactory.getLogger(PrivateChatController.class);
    static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final long INTERVAL_NANOS = Duration.ofSeconds(4).toNanos();
    private final SiteChatEngine engine;
    private final PrivateApiAccess access;
    private final SiteChatMetrics metrics;
    private final boolean publicEnabled;
    private final Admission owner = new Admission(Integer.MAX_VALUE);
    private final Admission visitor;

    @Autowired
    public PrivateChatController(
            RunAgentService agent,
            @Value("${run-agent.private-chat.token:}") String token,
            RunningEvidenceService evidence,
            @Value("${run-agent.public-api.enabled:false}") boolean publicEnabled,
            @Value("${run-agent.public-api.chat-daily-limit:40}") int publicDailyLimit,
            Optional<MarathonChat> marathons,
            SiteTrainingChat training,
            SiteChatMetrics metrics,
            SiteChatIntentRouter intentRouter,
            Optional<SiteResearch> research) {
        this(agent, token, evidence, publicEnabled, publicDailyLimit, marathons.orElse(null), training, metrics,
                intentRouter, research.orElse(null));
    }

    public PrivateChatController(RunAgentService agent, String token, RunningEvidenceService evidence,
                                 boolean publicEnabled, int publicDailyLimit, Optional<MarathonChat> marathons,
                                 SiteTrainingChat training, SiteChatMetrics metrics, SiteChatIntentRouter intentRouter) {
        this(agent, token, evidence, publicEnabled, publicDailyLimit, marathons.orElse(null), training, metrics, intentRouter);
    }

    public PrivateChatController(RunAgentService agent, String token, RunningEvidenceService evidence,
                                 boolean publicEnabled, int publicDailyLimit, Optional<MarathonChat> marathons) {
        this(agent, token, evidence, publicEnabled, publicDailyLimit, marathons.orElse(null), null);
    }

    public PrivateChatController(RunAgentService agent, String token, RunningEvidenceService evidence,
                                 boolean publicEnabled, int publicDailyLimit, Optional<MarathonChat> marathons,
                                 SiteTrainingChat training) {
        this(agent, token, evidence, publicEnabled, publicDailyLimit, marathons.orElse(null), training);
    }

    PrivateChatController(RunAgentService agent, String token, RunningEvidenceService evidence,
                          boolean publicEnabled, int publicDailyLimit, MarathonChat marathons) {
        this(agent, token, evidence, publicEnabled, publicDailyLimit, marathons, null);
    }

    PrivateChatController(RunAgentService agent, String token, RunningEvidenceService evidence, boolean publicEnabled,
                          int publicDailyLimit, MarathonChat marathons, SiteTrainingChat training) {
        this(agent, token, evidence, publicEnabled, publicDailyLimit, marathons, training, SiteChatMetrics.defaultRegistry(), null);
    }

    private PrivateChatController(RunAgentService agent, String token, RunningEvidenceService evidence, boolean publicEnabled,
                                  int publicDailyLimit, MarathonChat marathons, SiteTrainingChat training, SiteChatMetrics metrics,
                                  SiteChatIntentRouter intentRouter) {
        this(agent, token, evidence, publicEnabled, publicDailyLimit, marathons, training, metrics, intentRouter, null);
    }

    private PrivateChatController(RunAgentService agent, String token, RunningEvidenceService evidence, boolean publicEnabled,
                                  int publicDailyLimit, MarathonChat marathons, SiteTrainingChat training, SiteChatMetrics metrics,
                                  SiteChatIntentRouter intentRouter, SiteResearch research) {
        this.engine = new SiteChatEngine(agent, evidence, marathons, training, metrics, intentRouter, publicEnabled, research);
        this.access = new PrivateApiAccess(token);
        this.metrics = metrics;
        this.publicEnabled = publicEnabled;
        this.visitor = new Admission(publicDailyLimit);
    }

    public PrivateChatController(RunAgentService agent, String token, RunningEvidenceService evidence,
                                 boolean publicEnabled, int publicDailyLimit) {
        this(agent, token, evidence, publicEnabled, publicDailyLimit, Optional.empty());
    }

    PrivateChatController(RunAgentService agent, String token) {
        this(agent, token, null, false, 40);
    }

    @PostMapping(value = "/api/v1/chat", consumes = "application/json", produces = {"application/json", "text/event-stream"})
    public Mono<ResponseEntity<?>> chat(
            @RequestHeader HttpHeaders headers,
            @RequestBody(required = false) Mono<JsonNode> body) {
        String requestId = UUID.randomUUID().toString();
        String authorization = headers.getFirst(HttpHeaders.AUTHORIZATION);
        // 仅缺少凭据时允许匿名访问。携带错误令牌必须返回 401，避免站主在不知情时读到公开数据。
        boolean anonymous = publicEnabled && authorization == null;
        if (!anonymous && !access.allows(authorization)) {
            return trackRequest("chat", requestId, Mono.just(PrivateApiAccess.unauthorized(requestId)));
        }
        var response = body.flatMap(node -> {
                    var request = PrivateChatRequest.from(node, headers);
                    if (request == null || (!anonymous && !request.history().isEmpty())) return Mono.just(invalid(requestId));
                    if (ChatStream.requested(headers)) {
                        return Mono.just(ChatStream.response(requestId, stream -> trackRequest("chat-stream", requestId,
                                execute(requestId, () -> answer(requestId, request, !anonymous, stream)))));
                    }
                    return execute(requestId, () -> answer(requestId, request, !anonymous, null));
                })
                .switchIfEmpty(Mono.fromSupplier(() -> invalid(requestId)))
                .onErrorResume(ServerWebInputException.class, exception -> Mono.just(invalid(requestId)));
        return trackRequest("chat", requestId, response);
    }

    ResponseEntity<?> answer(String requestId, PrivateChatRequest request, boolean ownerAuthorized, ChatStream stream)
            throws TimeoutException {
        try (var turn = metrics.start(requestId)) {
            turn.orchestration(ownerAuthorized);
            try {
                ResponseEntity<?> response = answer(requestId, request, ownerAuthorized, turn, stream);
                if (stream != null) {
                    stream.firstDeltaNanos().ifPresent(nanos -> metrics.firstDelta(turn.routeIntent(), nanos));
                }
                return response;
            } catch (RuntimeException failure) {
                turn.outcome(Outcome.ERROR);
                throw failure;
            }
        }
    }

    private ResponseEntity<?> answer(String requestId, PrivateChatRequest request, boolean ownerAuthorized,
                                    SiteChatMetrics.Turn turn, ChatStream stream) throws TimeoutException {
        // 在外层请求超时前留出收尾时间。各阶段都从这个绝对截止时间计算余量，不能每次重新计时。
        long answerDeadline = System.nanoTime() + TIMEOUT.minusSeconds(1).toNanos();
        Admission admission = ownerAuthorized ? owner : visitor;
        if (!admission.tryStart()) {
            turn.outcome(Outcome.RATE_LIMITED);
            return error(429, requestId, "RATE_LIMITED", "The request limit has been reached. Try again later.");
        }
        try {
            return engine.execute(requestId, request, ownerAuthorized, turn, stream, answerDeadline);
        } finally {
            admission.finish();
        }
    }

    static Mono<ResponseEntity<?>> trackRequest(String route, String requestId, Mono<ResponseEntity<?>> result) {
        long startedAt = System.nanoTime();
        return result.<ResponseEntity<?>>map(response -> {
            var headers = new HttpHeaders();
            headers.addAll(response.getHeaders());
            // An idempotent turn can return the request ID of the original answer.
            if (!headers.containsHeader(REQUEST_ID_HEADER)) headers.set(REQUEST_ID_HEADER, requestId);
            LOGGER.info("RunAgent chat route={} requestId={} responseRequestId={} status={} durationMs={}",
                    route, requestId, headers.getFirst(REQUEST_ID_HEADER), response.getStatusCode().value(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
            return new ResponseEntity<>(response.getBody(), headers, response.getStatusCode());
        }).doOnError(failure -> LOGGER.info("RunAgent chat route={} requestId={} status=error durationMs={}",
                route, requestId, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)));
    }

    static Mono<ResponseEntity<?>> execute(String requestId, Callable<ResponseEntity<?>> operation) {
        // 会话读写和同步模型调用都可能阻塞。延迟到订阅后再执行，避免占用 Netty 事件循环。
        return Mono.fromCallable(operation)
                .subscribeOn(Schedulers.boundedElastic())
                .timeout(TIMEOUT)
                .onErrorResume(AiRequestException.class, exception ->
                        Mono.just(error(502, requestId, "AI_SERVICE_ERROR", "The AI service is temporarily unavailable.")))
                .onErrorResume(TimeoutException.class, exception ->
                        Mono.just(error(504, requestId, "AI_SERVICE_ERROR", "The AI request timed out.")));
    }

    private static final class Admission {
        private final int dailyLimit;
        private LocalDate day = LocalDate.now(ZoneOffset.UTC);
        private int requests;
        private boolean inFlight;
        private long lastStart = System.nanoTime() - INTERVAL_NANOS;

        private Admission(int dailyLimit) {
            if (dailyLimit < 1) throw new IllegalArgumentException("Chat limit must be positive");
            this.dailyLimit = dailyLimit;
        }

        synchronized boolean tryStart() {
            var today = LocalDate.now(ZoneOffset.UTC);
            if (!day.equals(today)) {
                day = today;
                requests = 0;
            }
            long now = System.nanoTime();
            if (inFlight || now - lastStart < INTERVAL_NANOS || requests >= dailyLimit) return false;
            inFlight = true;
            lastStart = now;
            requests++;
            return true;
        }

        synchronized void finish() {
            inFlight = false;
        }
    }

    static ResponseEntity<?> invalid(String requestId) {
        return error(400, requestId, "INVALID_REQUEST", "Enter a message of at most 4000 characters and valid optional context and history.");
    }

    record PrivateChatRequest(String message, AdviceContext context, List<ChatHistory.Entry> history, String countryHint) {
        PrivateChatRequest(String message, AdviceContext context, List<ChatHistory.Entry> history) {
            this(message, context, history, null);
        }

        static PrivateChatRequest from(JsonNode node, HttpHeaders headers) {
            int fields = 1 + (node.has("context") ? 1 : 0) + (node.has("history") ? 1 : 0);
            if (!node.isObject() || node.size() != fields || !node.path("message").isString()) {
                return null;
            }
            String message = node.path("message").asString();
            if (message.isBlank() || message.codePointCount(0, message.length()) > 4000) {
                return null;
            }
            try {
                var hints = headers.get("X-Vercel-IP-Country");
                String hint = hints != null && hints.size() == 1 && hints.getFirst().matches("[A-Za-z]{2}")
                        ? hints.getFirst() : null;
                return new PrivateChatRequest(message, AdviceContext.parse(node.path("context")),
                        ChatHistory.parse(node.path("history")), hint);
            } catch (IllegalArgumentException exception) {
                return null;
            }
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PrivateChatResponse(String requestId, String content, Evidence evidence, @JsonIgnore boolean privateAnswer) {}
}
