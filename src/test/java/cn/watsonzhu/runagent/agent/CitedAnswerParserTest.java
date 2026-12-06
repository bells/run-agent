package cn.watsonzhu.runagent.agent;

import java.util.List;

import cn.watsonzhu.runagent.model.CitedBookAnswer;
import cn.watsonzhu.runagent.model.CitedGeneration;
import cn.watsonzhu.runagent.model.CitedGeneration.Outcome;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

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
    void returnsNothingForTextWithoutAnyParagraphObject() {
        assertThat(CitedAnswerParser.parse(null)).isEqualTo(CitedGeneration.EMPTY);
        assertThat(CitedAnswerParser.parse("  ")).isEqualTo(CitedGeneration.EMPTY);
        assertThat(CitedAnswerParser.parse("书籍依据不足。")).isEqualTo(CitedGeneration.EMPTY);
        assertThat(CitedAnswerParser.parse("{\"answer\":\"没有采用段落结构\"}")).isEqualTo(CitedGeneration.EMPTY);
        assertThat(CitedAnswerParser.parse("{\"paragraphs\":[]")).isEqualTo(CitedGeneration.EMPTY);
    }
}
