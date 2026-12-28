package cn.watsonzhu.runagent.controller;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import static cn.watsonzhu.runagent.controller.PrivateChatController.REQUEST_ID_HEADER;
import static cn.watsonzhu.runagent.controller.PrivateChatController.TIMEOUT;

final class ChatStream {
    private static final MediaType UTF8_EVENTS = new MediaType(MediaType.TEXT_EVENT_STREAM, StandardCharsets.UTF_8);
    private final FluxSink<ServerSentEvent<Object>> sink;
    private final Sinks.Empty<Void> stopped = Sinks.empty();
    private final long started = System.nanoTime();
    private final AtomicLong firstDelta = new AtomicLong(-1);

    private ChatStream(FluxSink<ServerSentEvent<Object>> sink) {
        this.sink = sink;
    }

    static boolean requested(HttpHeaders headers) {
        return headers.getAccept().stream().anyMatch(type -> type.equalsTypeAndSubtype(MediaType.TEXT_EVENT_STREAM)
                && type.getQualityValue() > 0);
    }

    static ResponseEntity<?> response(String requestId, Function<ChatStream, Mono<ResponseEntity<?>>> operation) {
        var events = Flux.<ServerSentEvent<Object>>create(sink -> {
            var stream = new ChatStream(sink);
            // 连接可能在订阅建立前就关闭。先注册可替换的句柄，让迟到的订阅也能立即被释放。
            var subscription = Disposables.swap();
            sink.onDispose(() -> {
                stream.stopped.tryEmitEmpty();
                subscription.dispose();
            });
            sink.next(ServerSentEvent.builder().comment("connected").build());
            if (sink.isCancelled()) return;
            subscription.update(Mono.defer(() -> operation.apply(stream))
                    .subscribe(result -> {
                        // 响应头此时已经送出，业务失败通过终态事件传递，客户端不能只检查 HTTP 200。
                        if (result.getBody() instanceof PrivateApiAccess.ApiError failure) {
                            emit(sink, "error", new Failure(result.getStatusCode().value(),
                                    failure.requestId(), failure.code(), failure.message()));
                        } else {
                            emit(sink, "done", result.getBody());
                        }
                    }, failure -> {
                        emit(sink, "error", new Failure(500, requestId, "CHAT_FAILED", "Chat is temporarily unavailable."));
                        sink.complete();
                    }, sink::complete));
        });
        return ResponseEntity.ok().contentType(UTF8_EVENTS)
                .header(REQUEST_ID_HEADER, requestId)
                .varyBy(HttpHeaders.ACCEPT)
                .cacheControl(CacheControl.noStore()).body(events);
    }

    String collect(Flux<String> chunks) {
        // Cancel the model even when disconnect is detected synchronously while emitting a chunk.
        String content = chunks.takeUntilOther(stopped.asMono())
                .doOnNext(this::delta)
                .collect(StringBuilder::new, StringBuilder::append)
                .map(StringBuilder::toString)
                .block();
        if (sink.isCancelled()) throw new CancellationException();
        return content;
    }

    /** Appends to the visitor's draft. The final answer must start with everything sent this way. */
    void delta(String text) {
        if (text.isEmpty()) return;
        emit(sink, "delta", new Delta(text));
        firstDelta.compareAndSet(-1, System.nanoTime() - started);
    }

    /** Time from the request to the first streamed text, which is what the visitor waits for. */
    OptionalLong firstDeltaNanos() {
        long nanos = firstDelta.get();
        return nanos < 0 ? OptionalLong.empty() : OptionalLong.of(nanos);
    }

    /** Stops a generation that outlives the connection it was writing for. */
    void checkConnected() {
        if (sink.isCancelled() || Thread.currentThread().isInterrupted()) throw new CancellationException();
    }

    void checkBeforeSave() throws TimeoutException {
        if (sink.isCancelled() || Thread.currentThread().isInterrupted()) throw new CancellationException();
        if (System.nanoTime() - started >= TIMEOUT.toNanos()) throw new TimeoutException();
    }

    private static void emit(FluxSink<ServerSentEvent<Object>> sink, String event, Object payload) {
        sink.next(ServerSentEvent.builder(payload).event(event).build());
    }

    private record Delta(String text) {}
    private record Failure(int status, String requestId, String code, String message) {}
}
