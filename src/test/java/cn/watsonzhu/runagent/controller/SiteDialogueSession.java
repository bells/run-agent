package cn.watsonzhu.runagent.controller;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.http.HttpHeaders;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Enter at the same boundary as a saved owner turn. History here has already been supplied by the host. */
public final class SiteDialogueSession {
    private static final JsonMapper JSON = new JsonMapper();

    private SiteDialogueSession() {}

    public record Result(int status, String content, JsonNode evidence, String deltas, long latencyMs, Long firstDeltaMs,
                         boolean privateAnswer) {}

    public static Result run(PrivateChatController controller, JsonNode body, boolean owner) {
        var request = PrivateChatController.PrivateChatRequest.from(body, new HttpHeaders());
        if (request == null) throw new IllegalArgumentException("Invalid synthetic dialogue");
        var first = new AtomicReference<Long>();
        long started = System.nanoTime();
        var response = ChatStream.response("synthetic", stream -> PrivateChatController.execute("synthetic",
                () -> controller.answer("synthetic", request, owner, stream)));
        var events = ((Flux<?>) response.getBody()).cast(ServerSentEvent.class)
                .doOnNext(event -> {
                    if ("delta".equals(event.event())) first.compareAndSet(null, elapsed(started));
                }).collectList().block(Duration.ofSeconds(35));
        var deltas = new StringBuilder();
        for (var event : events) {
            if ("delta".equals(event.event())) deltas.append(JSON.valueToTree(event.data()).path("text").asString());
            if ("error".equals(event.event())) {
                return new Result(JSON.valueToTree(event.data()).path("status").asInt(500), null, null,
                        deltas.toString(), elapsed(started), first.get(), false);
            }
            if ("done".equals(event.event()) && event.data() instanceof PrivateChatController.PrivateChatResponse reply) {
                return new Result(200, reply.content(), JSON.valueToTree(reply.evidence()), deltas.toString(),
                        elapsed(started), first.get(), reply.privateAnswer());
            }
        }
        throw new IllegalStateException("Missing terminal event");
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }
}
