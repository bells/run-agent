package cn.watsonzhu.runagent.agent;

import java.util.ArrayList;
import java.util.List;

import cn.watsonzhu.runagent.model.CitedBookAnswer;
import cn.watsonzhu.runagent.model.CitedGeneration;
import org.springframework.ai.converter.BeanOutputConverter;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Converts one cited-answer completion. A completion cut at the output limit keeps its whole paragraphs. */
final class CitedAnswerParser {
    private static final int MAX_CONTENT_CHARS = 12_000;
    private static final BeanOutputConverter<CitedBookAnswer> FORMAT = new BeanOutputConverter<>(CitedBookAnswer.class,
            JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .build());
    // Jackson 3 rejects a following token by default; streaming reads must stop at each paragraph instead.
    private static final JsonMapper STREAM = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private CitedAnswerParser() { }

    static String format() { return FORMAT.getFormat(); }

    static CitedGeneration parse(String content) {
        if (content == null || content.isBlank() || content.length() > MAX_CONTENT_CHARS) return CitedGeneration.EMPTY;
        try {
            return new CitedGeneration(FORMAT.convert(content), CitedGeneration.Outcome.PARSED);
        } catch (RuntimeException notComplete) {
            return salvage(content);
        }
    }

    /** Reads whole paragraph objects only, so text cut inside a paragraph never becomes a claim. */
    private static CitedGeneration salvage(String content) {
        int start = content.indexOf('{');
        if (start < 0) return CitedGeneration.EMPTY;
        List<CitedBookAnswer.Paragraph> paragraphs = new ArrayList<>();
        try (var parser = STREAM.createParser(content.substring(start))) {
            if (parser.nextToken() != JsonToken.START_OBJECT) return CitedGeneration.EMPTY;
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                if (!"paragraphs".equals(parser.currentName())) {
                    parser.skipChildren();
                    continue;
                }
                if (parser.nextToken() != JsonToken.START_ARRAY) return CitedGeneration.EMPTY;
                JsonToken token = parser.nextToken();
                while (token == JsonToken.START_OBJECT) {
                    paragraphs.add(STREAM.readValue(parser, CitedBookAnswer.Paragraph.class));
                    // readValue leaves no current token; the next one tells whether more paragraphs follow.
                    token = parser.nextToken();
                }
                // A closed array means the completion was whole and only its framing was unusable.
                return paragraphs.isEmpty() ? CitedGeneration.EMPTY : new CitedGeneration(
                        new CitedBookAnswer(List.copyOf(paragraphs)),
                        token == JsonToken.END_ARRAY ? CitedGeneration.Outcome.PARSED : CitedGeneration.Outcome.SALVAGED);
            }
        } catch (RuntimeException cut) {
            // The completion ended inside the current paragraph; the earlier ones are still whole.
        }
        return paragraphs.isEmpty() ? CitedGeneration.EMPTY
                : new CitedGeneration(new CitedBookAnswer(List.copyOf(paragraphs)), CitedGeneration.Outcome.SALVAGED);
    }
}
