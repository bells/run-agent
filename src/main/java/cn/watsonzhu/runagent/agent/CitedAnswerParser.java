package cn.watsonzhu.runagent.agent;

import java.io.FilterReader;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import cn.watsonzhu.runagent.model.CitedBookAnswer;
import cn.watsonzhu.runagent.model.CitedGeneration;
import org.springframework.ai.converter.BeanOutputConverter;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Converts one cited-answer completion into its whole paragraphs. A completion cut at the output limit keeps the
 * paragraphs it finished. The same read serves a complete response and a response still arriving.
 */
final class CitedAnswerParser {
    private static final int MAX_CONTENT_CHARS = 12_000;
    private static final BeanOutputConverter<CitedBookAnswer> FORMAT = new BeanOutputConverter<>(CitedBookAnswer.class,
            JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .build());
    // A streaming read stops at each paragraph, so a following token must not be an error.
    private static final JsonMapper STREAM = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private CitedAnswerParser() { }

    static String format() { return FORMAT.getFormat(); }

    static CitedGeneration parse(String content) {
        if (content == null || content.isBlank()) return CitedGeneration.EMPTY;
        return parse(new StringReader(content), paragraph -> { });
    }

    /**
     * Hands each whole paragraph to the listener as soon as its object is complete, then returns what was recovered.
     * A paragraph cut by the output limit or one that cannot be read never reaches the listener.
     */
    static CitedGeneration parse(Reader content, Consumer<CitedBookAnswer.Paragraph> listener) {
        List<CitedBookAnswer.Paragraph> paragraphs = new ArrayList<>();
        boolean complete = false;
        // Text before the first object, such as a markdown fence or a short preamble, is not part of the answer.
        try (var parser = STREAM.createParser(new Bounded(new FromFirstObject(content)))) {
            if (parser.nextToken() != JsonToken.START_OBJECT) return CitedGeneration.EMPTY;
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                if (!"paragraphs".equals(parser.currentName())) {
                    parser.skipChildren();
                    continue;
                }
                if (parser.nextToken() != JsonToken.START_ARRAY) return CitedGeneration.EMPTY;
                JsonToken token = parser.nextToken();
                while (token == JsonToken.START_OBJECT) {
                    // 以完整 JSON 段落为交付单位。即使后续流被截断，已解析的段落仍可单独接受引用校验。
                    var paragraph = STREAM.readValue(parser, CitedBookAnswer.Paragraph.class);
                    paragraphs.add(paragraph);
                    listener.accept(paragraph);
                    // readValue leaves no current token; the next one tells whether more paragraphs follow.
                    token = parser.nextToken();
                }
                // A closed array means the completion was whole and only its framing was unusable.
                complete = token == JsonToken.END_ARRAY;
                break;
            }
        } catch (java.util.concurrent.CancellationException cancelled) {
            // The visitor left. The request must stop here instead of rendering or answering for a closed stream.
            throw cancelled;
        } catch (RuntimeException cut) {
            // The completion ended inside the current paragraph, or that paragraph could not be read; earlier ones are whole.
        }
        return paragraphs.isEmpty() ? CitedGeneration.EMPTY
                : new CitedGeneration(new CitedBookAnswer(List.copyOf(paragraphs)), complete ? CitedGeneration.Outcome.PARSED : CitedGeneration.Outcome.SALVAGED);
    }

    private static final class FromFirstObject extends FilterReader {
        private boolean started;

        private FromFirstObject(Reader source) { super(source); }

        @Override
        public int read(char[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (!started) {
                int first;
                while ((first = in.read()) != '{' && first != -1) { /* nothing before the object matters */ }
                if (first == -1) return -1;
                started = true;
                buffer[offset] = '{';
                int read = in.read(buffer, offset + 1, length - 1);
                return read < 0 ? 1 : read + 1;
            }
            return in.read(buffer, offset, length);
        }

        @Override
        public int read() throws IOException {
            if (!started) {
                int first;
                while ((first = in.read()) != '{' && first != -1) { /* nothing before the object matters */ }
                if (first == -1) return -1;
                started = true;
                return first;
            }
            return super.read();
        }
    }

    /** Bounds the work spent on one completion; anything beyond it counts as cut. */
    private static final class Bounded extends FilterReader {
        private long chars;

        private Bounded(Reader source) { super(source); }

        @Override
        public int read(char[] buffer, int offset, int length) throws IOException {
            int read = in.read(buffer, offset, length);
            if (read > 0 && (chars += read) > MAX_CONTENT_CHARS) throw new IOException("Completion exceeds the paragraph bound");
            return read;
        }
    }
}
