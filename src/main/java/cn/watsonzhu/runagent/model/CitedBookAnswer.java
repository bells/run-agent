package cn.watsonzhu.runagent.model;

import java.util.List;

public record CitedBookAnswer(List<Paragraph> paragraphs) {
    public record Paragraph(String text, List<String> sourceRefs) { }
}
