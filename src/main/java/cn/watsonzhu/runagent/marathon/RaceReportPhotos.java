package cn.watsonzhu.runagent.marathon;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import cn.watsonzhu.runagent.observability.ToolObservation;
import io.micrometer.observation.ObservationRegistry;
import org.jsoup.Jsoup;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

/** Publisher-specific markup. No fuzzy image search, video posters or generative captions. */
final class RaceReportPhotos {
    private static final Pattern ARTICLE = Pattern.compile("https://www\\.xkb\\.com\\.cn/articleDetail/[0-9]{1,12}");
    private static final Pattern IMAGE = Pattern.compile(
            "https://cdn\\.xkb\\.com\\.cn/webpic/W[0-9]{7}/W[0-9]{9}/W[0-9]{16,26}\\.jpg");

    static boolean supported(URI url) { return ARTICLE.matcher(url.toASCIIString()).matches(); }

    static Map<String, String> load(WebClient http, ObservationRegistry registry, URI url, Set<String> runners,
                                    Duration timeout, RaceReportAudit audit) {
        if (!supported(url) || runners.isEmpty() || timeout.isZero()) return Map.of();
        try {
            var page = http.get().uri(url).exchangeToMono(response ->
                    response.statusCode().value() == 200 ? response.bodyToMono(String.class)
                            : Mono.<String>error(new IllegalStateException("Article unavailable")));
            String html = ToolObservation.REPORT_PHOTOS.observe(registry, page.timeout(timeout)).block(timeout);
            var result = parse(html, runners);
            audit.photoStatus = result.isEmpty() ? "NO_CAPTION" : "MATCHED";
            return result;
        } catch (RuntimeException unavailable) {
            audit.photoStatus = "UNAVAILABLE";
            return Map.of();
        }
    }

    static Map<String, String> parse(String html, Set<String> runners) {
        if (html == null) return Map.of();
        var photos = new LinkedHashMap<String, String>();
        for (var box : Jsoup.parse(html).select(".docContentBox .app_image_container")) {
            var captions = box.select("p.imagenote");
            var images = box.select("img.app_image[src]");
            if (captions.size() != 1 || images.size() != 1) continue;
            String name = captions.first().text().strip();
            String src = images.first().attr("src");
            if (runners.contains(name) && name.matches("[\\p{IsHan}]{2,5}")
                    && IMAGE.matcher(src).matches() && !photos.containsValue(src)) {
                photos.putIfAbsent(name, src);
            }
            if (photos.size() == 3) break;
        }
        return Map.copyOf(photos);
    }

    private RaceReportPhotos() {}
}
