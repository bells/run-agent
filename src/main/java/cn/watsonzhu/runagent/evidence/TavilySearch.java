package cn.watsonzhu.runagent.evidence;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.observability.ToolObservation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

public final class TavilySearch {
    private static final URI ENDPOINT = URI.create("https://api.tavily.com/search");
    private static final Pattern LINK_HOST = Pattern.compile("(?:[a-z0-9-]+\\.)+[a-z][a-z0-9-]+");

    private TavilySearch() {}

    public static Mono<JsonNode> request(WebClient http, String apiKey, String searchText, String topic,
                                         int limit, int chunks, List<String> domains, Duration timeout,
                                         ToolObservation operation, ObservationRegistry observations) {
        var body = new LinkedHashMap<String, Object>();
        body.put("query", searchText);
        body.put("topic", topic);
        body.put("search_depth", "advanced");
        body.put("chunks_per_source", chunks);
        body.put("max_results", limit);
        body.put("include_answer", false);
        body.put("include_raw_content", false);
        if (!domains.isEmpty()) body.put("include_domains", domains);
        var request = http.post().uri(ENDPOINT).headers(headers -> headers.setBearerAuth(apiKey))
                .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchangeToMono(result -> result.statusCode().is2xxSuccessful()
                        ? result.bodyToMono(JsonNode.class)
                        : Mono.error(new IllegalStateException("Public search failed")))
                .switchIfEmpty(Mono.error(new IllegalStateException("Empty public search response")))
                .timeout(timeout);
        return operation.observe(observations, request)
                .onErrorMap(TimeoutException.class,
                        failure -> new IllegalStateException("Public search timed out", failure));
    }

    public static URI sourceUrl(String value) {
        if (value.length() > 1200) return null;
        try {
            URI uri = URI.create(value);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getPort() != -1 && uri.getPort() != 443) return null;
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if (!LINK_HOST.matcher(host).matches() || host.endsWith(".local") || host.endsWith(".internal")
                    || host.endsWith(".localhost")) return null;
            return uri;
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }
}
