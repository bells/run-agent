package cn.watsonzhu.runagent.agent;

import java.io.Reader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;

import cn.watsonzhu.runagent.model.CitedBookAnswer;
import cn.watsonzhu.runagent.model.CitedGeneration;
import cn.watsonzhu.runagent.model.CitedGeneration.Outcome;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CitedAnswerParserTest {
    private static final String FIRST = "{\"text\":\"先建立每周的轻松跑基础。\",\"sourceRefs\":[\"E1\"]}";

    @Test
    void parsesACompleteCompletion() {
        var generation = CitedAnswerParser.parse("{\"paragraphs\":[" + FIRST + "]}");

        assertThat(generation.outcome()).isEqualTo(Outcome.PARSED);
        assertThat(generation.answer().paragraphs()).containsExactly(
                new CitedBookAnswer.Paragraph("先建立每周的轻松跑基础。", List.of("E1")));
    }

    @Test
    void keepsWholeParagraphsWhenTheOutputLimitCutsTheCompletion() {
        var generation = CitedAnswerParser.parse("{\"paragraphs\":[" + FIRST + ",{\"text\":\"随后加入每周一节的阈值课");

        assertThat(generation.outcome()).isEqualTo(Outcome.SALVAGED);
        assertThat(generation.answer().paragraphs()).hasSize(1);
        assertThat(generation.answer().paragraphs().getFirst().text()).isEqualTo("先建立每周的轻松跑基础。");
    }

    @Test
    void keepsEveryWholeParagraphBeforeTheCut() {
        var generation = CitedAnswerParser.parse("{\"paragraphs\":[" + FIRST + "," + FIRST + ",{\"text\":\"第三段没有写完");

        assertThat(generation.outcome()).isEqualTo(Outcome.SALVAGED);
        assertThat(generation.answer().paragraphs()).hasSize(2);
    }

    @Test
    void returnsNothingWhenTheCutFallsInsideTheFirstParagraph() {
        assertThat(CitedAnswerParser.parse("{\"paragraphs\":[{\"text\":\"先建立每周的轻松跑基础")).isEqualTo(CitedGeneration.EMPTY);
    }

    @Test
    void keepsEarlierParagraphsWhenALaterOneCannotBeRead() {
        var generation = CitedAnswerParser.parse("{\"paragraphs\":[" + FIRST
                + ",{\"text\":\"多余字段\",\"sourceRefs\":[\"E1\"],\"note\":\"未约定\"}]}");

        assertThat(generation.outcome()).isEqualTo(Outcome.SALVAGED);
        assertThat(generation.answer().paragraphs()).hasSize(1);
    }

    @Test
    void treatsAWholeArrayWithUnusableFramingAsParsed() {
        var generation = CitedAnswerParser.parse("```json\n{\"paragraphs\":[" + FIRST + "]}\n```\n以上就是回答。");

        assertThat(generation.outcome()).isEqualTo(Outcome.PARSED);
        assertThat(generation.answer().paragraphs()).hasSize(1);
    }

    @Test
    void handsEachParagraphOverAsSoonAsItsObjectIsWhole() throws IOException {
        String content = "{\"paragraphs\":[" + FIRST + "," + FIRST + "," + FIRST + "]}";
        var reader = new CharByChar(content);
        var positionWhenHandedOver = new ArrayList<Integer>();

        var generation = CitedAnswerParser.parse(reader, paragraph -> positionWhenHandedOver.add(reader.position));

        assertThat(generation.outcome()).isEqualTo(Outcome.PARSED);
        assertThat(positionWhenHandedOver).hasSize(3);
        // Each paragraph leaves before the parser has read the next one, let alone the end of the completion.
        int secondStarts = content.indexOf(FIRST, content.indexOf(FIRST) + 1);
        assertThat(positionWhenHandedOver.getFirst()).isLessThan(secondStarts);
        assertThat(positionWhenHandedOver).isSorted().doesNotHaveDuplicates();
    }

    @Test
    void keepsWholeParagraphsWhenACompletionRunsPastTheParagraphBound() {
        var generation = CitedAnswerParser.parse("{\"paragraphs\":[" + FIRST + ",{\"text\":\"" + "长".repeat(13_000));

        assertThat(generation.outcome()).isEqualTo(Outcome.SALVAGED);
        assertThat(generation.answer().paragraphs()).hasSize(1);
    }

    @Test
    void aListenerThatStopsTheAnswerEndsTheRead() {
        assertThatThrownBy(() -> CitedAnswerParser.parse(new java.io.StringReader("{\"paragraphs\":[" + FIRST + "]}"),
                paragraph -> { throw new CancellationException(); })).isInstanceOf(CancellationException.class);
    }

    @Test
    void returnsNothingForTextWithoutAnyParagraphObject() {
        assertThat(CitedAnswerParser.parse(null)).isEqualTo(CitedGeneration.EMPTY);
        assertThat(CitedAnswerParser.parse("  ")).isEqualTo(CitedGeneration.EMPTY);
        assertThat(CitedAnswerParser.parse("书籍依据不足。")).isEqualTo(CitedGeneration.EMPTY);
        assertThat(CitedAnswerParser.parse("{\"answer\":\"没有采用段落结构\"}")).isEqualTo(CitedGeneration.EMPTY);
        assertThat(CitedAnswerParser.parse("{\"paragraphs\":[]")).isEqualTo(CitedGeneration.EMPTY);
    }

    /** Serves one character per read and reports how much of the completion has been consumed. */
    private static final class CharByChar extends Reader {
        private final String content;
        private int position;

        private CharByChar(String content) { this.content = content; }

        @Override
        public int read(char[] buffer, int offset, int length) {
            if (position == content.length()) return -1;
            buffer[offset] = content.charAt(position++);
            return 1;
        }

        @Override
        public int read() {
            return position == content.length() ? -1 : content.charAt(position++);
        }

        @Override
        public void close() { }
    }
}
