package cn.watsonzhu.runagent.evidence;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import cn.watsonzhu.runagent.evidence.RunningEvidenceService.Citation;
import cn.watsonzhu.runagent.evidence.RunningEvidenceService.CitationCandidate;
import cn.watsonzhu.runagent.model.CitedBookAnswer;

public final class BookCitationRenderer {
    private static final int MAX_PARAGRAPHS = 8;
    private static final int MAX_PARAGRAPH_LENGTH = 600;
    private static final Pattern INLINE_REFERENCE = Pattern.compile("[\\[【［]\\s*(?:[Ee]\\s*)?\\p{Nd}[^\\r\\n\\]】］]*[\\]】］]");
    private static final String INSUFFICIENT = "这次没有足够的书籍依据来支持回答。";
    private static final Answer UNRENDERABLE = new Answer(INSUFFICIENT, INSUFFICIENT, List.of(), false, false);
    private static final Answer DECLINED = new Answer(INSUFFICIENT, INSUFFICIENT, List.of());

    private BookCitationRenderer() { }

    public static Answer render(CitedBookAnswer draft, List<CitationCandidate> candidates) {
        return render(draft, candidates, text -> true);
    }

    /** allowsAnswer receives the visible text so far and rejects a paragraph that copies a book passage. */
    public static Answer render(CitedBookAnswer draft, List<CitationCandidate> candidates, Predicate<String> allowsAnswer) {
        if (draft == null || draft.paragraphs() == null) return UNRENDERABLE;
        var rendered = new Stream(candidates, allowsAnswer);
        for (var paragraph : draft.paragraphs()) rendered.accept(paragraph);
        return rendered.finish(draft.paragraphs().isEmpty());
    }

    /**
     * Renders a cited answer one paragraph at a time. Every paragraph is validated, and checked against the book
     * excerpts, before {@link #accept} returns it, so a caller may send each returned text as soon as it arrives.
     */
    public static final class Stream {
        private final HashMap<String, CitationCandidate> allowed = new HashMap<>();
        private final Predicate<String> allowsAnswer;
        private final Predicate<String> allowsAdvice;
        private final LinkedHashMap<String, Citation> used = new LinkedHashMap<>();
        private final List<String> marked = new ArrayList<>();
        private final List<String> plain = new ArrayList<>();
        private boolean truncated;
        private boolean stopped;
        private boolean blocked;

        public Stream(List<CitationCandidate> candidates, Predicate<String> allowsAnswer) {
            this(candidates, allowsAnswer, text -> true);
        }

        public Stream(List<CitationCandidate> candidates, Predicate<String> allowsAnswer, Predicate<String> allowsAdvice) {
            this.allowsAdvice = allowsAdvice;
            // 引用编号只在本轮候选列表内有效。模型返回编号，展示的书名和章节由服务端回填。
            for (int i = 0; i < candidates.size(); i++) allowed.put("E" + (i + 1), candidates.get(i));
            this.allowsAnswer = allowsAnswer;
        }

        /**
         * The text to append to the visible answer, or null when the paragraph is dropped: it failed validation,
         * copied a book passage, or came after the paragraph bound. Nothing after a copied passage is rendered either.
         */
        public String accept(CitedBookAnswer.Paragraph paragraph) {
            if (stopped) return null;
            if (paragraph == null || paragraph.text() == null || paragraph.text().isBlank()
                    || paragraph.text().length() > MAX_PARAGRAPH_LENGTH || paragraph.sourceRefs() == null
                    || paragraph.sourceRefs().size() > MAX_PARAGRAPHS || INLINE_REFERENCE.matcher(paragraph.text()).find()) {
                return null;
            }
            var references = new LinkedHashSet<>(paragraph.sourceRefs());
            if (!allowed.keySet().containsAll(references)) return null;
            if (marked.size() == MAX_PARAGRAPHS) {
                // Stay inside the citation bound without discarding the paragraphs that already passed validation.
                truncated = true;
                stopped = true;
                return null;
            }
            String text = paragraph.text().strip();
            // A copied passage can run across a paragraph boundary, so the guard sees the whole answer so far.
            String draft = String.join("\n\n", plain) + (plain.isEmpty() ? "" : "\n\n") + text;
            if (!allowsAdvice.test(draft)) return null;
            if (!allowsAnswer.test(draft)) {
                blocked = true;
                stopped = true;
                return null;
            }
            plain.add(text);

            var markedText = new StringBuilder(text);
            for (String reference : references) {
                var candidate = allowed.get(reference);
                var citation = used.computeIfAbsent(candidate.chunkId(), id -> new Citation(used.size() + 1, id,
                        candidate.source().title(), candidate.source().chapter()));
                markedText.append(" [").append(citation.number()).append(']');
            }
            marked.add(markedText.toString());
            return marked.size() == 1 ? markedText.toString() : "\n\n" + markedText;
        }

        /**
         * The finished answer. usable is false until one paragraph was rendered; declined tells an empty draft
         * apart from paragraphs that all failed validation.
         */
        public Answer finish(boolean declined) {
            if (marked.isEmpty()) return declined ? DECLINED : UNRENDERABLE;
            String content = String.join("\n\n", marked);
            if (!used.isEmpty()) {
                content += "\n\n参考章节\n\n" + used.values().stream().map(BookCitationRenderer::referenceLine)
                        .collect(Collectors.joining("\n\n"));
            }
            return new Answer(content, String.join("\n\n", plain), List.copyOf(used.values()), true, truncated);
        }

        /** A paragraph copied a book passage and was withheld. */
        public boolean blocked() { return blocked; }

        /** No further paragraph will be rendered, because of the paragraph bound or a copied passage. */
        public boolean stopped() { return stopped; }
    }

    private static String referenceLine(Citation citation) {
        String line = "[" + citation.number() + "] 《" + plainLabel(citation.title()) + "》";
        return citation.chapter() == null ? line : line + " · " + plainLabel(citation.chapter());
    }

    private static String plainLabel(String label) {
        return label.replaceAll("\\s+", " ").replaceAll("([\\\\\\[\\]_*`<>])", "\\\\$1");
    }

    /** truncated means further valid paragraphs existed beyond the paragraph bound. */
    public record Answer(String content, String plainText, List<Citation> citations, boolean usable, boolean truncated) {
        public Answer(String content, String plainText, List<Citation> citations) {
            this(content, plainText, citations, true, false);
        }

        public Answer(String content, String plainText, List<Citation> citations, boolean usable) {
            this(content, plainText, citations, usable, false);
        }
    }
}
