package cn.watsonzhu.runagent.evidence;

import java.util.List;
import java.util.stream.IntStream;

import cn.watsonzhu.runagent.evidence.RunningEvidenceService.CitationCandidate;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.Source;
import cn.watsonzhu.runagent.model.CitedBookAnswer;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BookCitationRendererTest {
    private static final Source SOURCE = new Source("合成训练指南", "训练节奏");
    private static final List<CitationCandidate> CANDIDATES = List.of(new CitationCandidate("chunk-1", SOURCE));

    @Test
    void keepsTheParagraphBoundAndFlagsWhatItDropped() {
        var paragraphs = IntStream.rangeClosed(1, 11)
                .mapToObj(i -> new CitedBookAnswer.Paragraph("第 " + i + " 段。", List.of("E1"))).toList();

        var answer = BookCitationRenderer.render(new CitedBookAnswer(paragraphs), CANDIDATES);

        assertThat(answer.usable()).isTrue();
        assertThat(answer.truncated()).isTrue();
        assertThat(answer.plainText()).startsWith("第 1 段。").endsWith("第 8 段。").doesNotContain("第 9 段");
    }

    @Test
    void anAnswerInsideTheBoundIsNotTruncated() {
        var answer = BookCitationRenderer.render(new CitedBookAnswer(List.of(
                new CitedBookAnswer.Paragraph("第一段。", List.of("E1")),
                new CitedBookAnswer.Paragraph("第二段。", List.of()))), CANDIDATES);

        assertThat(answer.usable()).isTrue();
        assertThat(answer.truncated()).isFalse();
        assertThat(answer.content()).isEqualTo("第一段。 [1]\n\n第二段。\n\n参考章节\n\n[1] 《合成训练指南》 · 训练节奏");
    }

    @Test
    void separatesAModelDeclineFromParagraphsThatAllFailedValidation() {
        var decline = BookCitationRenderer.render(new CitedBookAnswer(List.of()), CANDIDATES);
        var rejected = BookCitationRenderer.render(new CitedBookAnswer(List.of(
                new CitedBookAnswer.Paragraph("引用了不存在的证据。", List.of("E9")),
                new CitedBookAnswer.Paragraph("模型自写编号 [2]。", List.of()))), CANDIDATES);

        assertThat(decline.usable()).isTrue();
        assertThat(decline.content()).isEqualTo("这次没有足够的书籍依据来支持回答。");
        assertThat(rejected.usable()).isFalse();
        assertThat(BookCitationRenderer.render(null, CANDIDATES).usable()).isFalse();
    }

    @Test
    void withholdsACopiedPassageAndEverythingAfterIt() {
        var render = new BookCitationRenderer.Stream(CANDIDATES, text -> !text.contains("整段照抄"));

        assertThat(render.accept(new CitedBookAnswer.Paragraph("第一段。", List.of("E1")))).isEqualTo("第一段。 [1]");
        assertThat(render.accept(new CitedBookAnswer.Paragraph("这一段整段照抄了书。", List.of("E1")))).isNull();
        assertThat(render.accept(new CitedBookAnswer.Paragraph("第三段。", List.of()))).isNull();

        var answer = render.finish(false);
        assertThat(render.blocked()).isTrue();
        assertThat(answer.usable()).isTrue();
        assertThat(answer.content()).isEqualTo("第一段。 [1]\n\n参考章节\n\n[1] 《合成训练指南》 · 训练节奏");
    }

    @Test
    void aCopiedFirstParagraphLeavesNothingToRender() {
        var answer = BookCitationRenderer.render(new CitedBookAnswer(List.of(
                new CitedBookAnswer.Paragraph("整段照抄。", List.of("E1")))), CANDIDATES, text -> false);

        assertThat(answer.usable()).isFalse();
    }
}
