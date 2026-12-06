package cn.watsonzhu.runagent.evidence;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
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

    private BookCitationRenderer() { }

    public static Answer render(CitedBookAnswer draft, List<CitationCandidate> candidates) {
        if (draft == null || draft.paragraphs() == null) return UNRENDERABLE;
        var allowed = new HashMap<String, CitationCandidate>();
        for (int i = 0; i < candidates.size(); i++) allowed.put("E" + (i + 1), candidates.get(i));
        var used = new LinkedHashMap<String, Citation>();
        var marked = new ArrayList<String>();
        var plain = new ArrayList<String>();
        boolean truncated = false;
        for (var paragraph : draft.paragraphs()) {
            if (paragraph == null || paragraph.text() == null || paragraph.text().isBlank()
                    || paragraph.text().length() > MAX_PARAGRAPH_LENGTH || paragraph.sourceRefs() == null
                    || paragraph.sourceRefs().size() > MAX_PARAGRAPHS || INLINE_REFERENCE.matcher(paragraph.text()).find()) {
                continue;
            }
            var references = new LinkedHashSet<>(paragraph.sourceRefs());
            if (!allowed.keySet().containsAll(references)) continue;
            if (marked.size() == MAX_PARAGRAPHS) {
                // Stay inside the citation bound without discarding the paragraphs that already passed validation.
                truncated = true;
                break;
            }

            var text = new StringBuilder(paragraph.text().strip());
            plain.add(text.toString());
            for (String reference : references) {
                var candidate = allowed.get(reference);
                var citation = used.computeIfAbsent(candidate.chunkId(), id -> new Citation(used.size() + 1, id,
                        candidate.source().title(), candidate.source().chapter()));
                text.append(" [").append(citation.number()).append(']');
            }
            marked.add(text.toString());
        }
        if (marked.isEmpty()) {
            // No paragraph is the model declining to answer. Paragraphs that all failed validation are not a decline.
            return draft.paragraphs().isEmpty() ? new Answer(INSUFFICIENT, INSUFFICIENT, List.of()) : UNRENDERABLE;
        }

        String content = String.join("\n\n", marked);
        if (!used.isEmpty()) {
            content += "\n\n参考章节\n\n" + used.values().stream().map(BookCitationRenderer::referenceLine)
                    .collect(Collectors.joining("\n\n"));
        }
        return new Answer(content, String.join("\n\n", plain), List.copyOf(used.values()), true, truncated);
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
