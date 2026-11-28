package cn.watsonzhu.runagent.rag;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.TextReader;
import org.springframework.ai.reader.tika.TikaDocumentReader;
import org.springframework.core.io.FileSystemResource;
import cn.watsonzhu.runagent.exception.KnowledgeBaseUnavailableException;
import cn.watsonzhu.runagent.config.RagProperties.ChunkMode;

public class KnowledgeDocumentLoader {
    private static final List<String> FORMATS = List.of("epub", "txt", "md");
    private static final Pattern MARKDOWN_HEADING = Pattern.compile("^ {0,3}#{1,6}[ \\t]+(.+?)\\s*#*\\s*$");
    private static final Pattern MARKDOWN_FENCE = Pattern.compile("^ {0,3}(`{3,}|~{3,})(.*)$");

    public List<Document> load(Path source) {
        return load(source, ChunkMode.FLAT);
    }

    public List<Document> load(Path source, ChunkMode mode) {
        try {
            List<Path> selected = selectSources(source);
            List<Document> documents = new ArrayList<>();
            for (Path file : selected) {
                String title = Files.isDirectory(source) ? file.getParent().getFileName().toString()
                        : stem(file);
                // Reader metadata is untrusted; a fresh allowlist prevents local paths entering embeddings or prompts.
                String sourceId = UUID.nameUUIDFromBytes(title.getBytes(StandardCharsets.UTF_8)).toString();
                var extracted = extract(file, mode);
                var metadata = Map.<String, Object>of("sourceId", sourceId, "sourceTitle", title,
                        "sourceType", "book", "filename", file.getFileName().toString());
                String revision = mode == ChunkMode.SECTION ? KnowledgeIndexService.checksum(file) : null;
                for (var section : extracted) {
                    String text = section.text();
                    if (text == null || text.isBlank()
                            || text.chars().filter(c -> c == '\uFFFD').count() > text.length() / 100) {
                        throw unavailable();
                    }
                    var sectionMetadata = new HashMap<>(metadata);
                    if (revision != null) {
                        sectionMetadata.remove("filename");
                        sectionMetadata.put("sourceRevision", revision);
                        sectionMetadata.put("sectionId", UUID.nameUUIDFromBytes(
                                section.locator().getBytes(StandardCharsets.UTF_8)).toString());
                        if (section.chapter() != null) sectionMetadata.put("chapter", section.chapter());
                    }
                    documents.add(new Document(text, sectionMetadata));
                }
                if (extracted.isEmpty()) throw unavailable();
            }
            if (documents.isEmpty()) throw unavailable();
            return List.copyOf(documents);
        } catch (IOException | java.security.NoSuchAlgorithmException | RuntimeException exception) {
            throw unavailable();
        }
    }

    private static List<Section> extract(Path file, ChunkMode mode) throws IOException {
        String extension = extension(file);
        if (mode == ChunkMode.SECTION && extension.equals("epub")) return EpubSections.read(file);
        var resource = new FileSystemResource(file);
        var documents = extension.equals("epub") ? new TikaDocumentReader(resource).get() : new TextReader(resource).get();
        if (mode == ChunkMode.SECTION && extension.equals("md")) {
            return documents.stream().flatMap(doc -> markdown(doc.getText()).stream()).toList();
        }
        return documents.stream().map(doc -> new Section("body", null, doc.getText())).toList();
    }

    private static List<Section> markdown(String text) {
        var sections = new ArrayList<Section>();
        var content = new StringBuilder();
        String chapter = null;
        String fence = "";
        for (String line : text.split("\\R", -1)) {
            var delimiter = MARKDOWN_FENCE.matcher(line);
            boolean fenceLine = delimiter.matches();
            if (fenceLine) {
                String marker = delimiter.group(1);
                if (fence.isEmpty()) fence = marker;
                else if (marker.startsWith(fence) && delimiter.group(2).isBlank()) fence = "";
            }
            var heading = MARKDOWN_HEADING.matcher(line);
            if (!fenceLine && fence.isEmpty() && heading.matches()) {
                addSection(sections, "markdown-" + sections.size(), chapter, content);
                chapter = heading.group(1).strip();
            } else {
                content.append(line).append('\n');
            }
        }
        addSection(sections, "markdown-" + sections.size(), chapter, content);
        return sections;
    }

    static void addSection(List<Section> sections, String locator, String chapter, StringBuilder content) {
        if (!content.toString().isBlank()) sections.add(new Section(locator, chapter, content.toString().strip()));
        content.setLength(0);
    }

    record Section(String locator, String chapter, String text) { }

    public List<Path> selectSources(Path source) throws IOException {
        if (Files.isRegularFile(source)) {
            if (!FORMATS.contains(extension(source))) throw unavailable();
            return List.of(source);
        }
        if (!Files.isDirectory(source)) throw unavailable();
        var direct = preferred(source);
        if (!direct.isEmpty()) return List.of(direct.getFirst());
        // A collection root contains one directory per book. Never index alternate editions of the same book twice.
        List<Path> result = new ArrayList<>();
        try (var entries = Files.list(source)) {
            for (Path directory : entries.filter(Files::isDirectory).sorted().toList()) {
                if (directory.getFileName().toString().startsWith(".")) continue;
                var choices = preferred(directory);
                if (choices.isEmpty()) throw unavailable();
                result.add(choices.getFirst());
            }
        }
        if (result.isEmpty()) throw unavailable();
        return List.copyOf(result);
    }

    private List<Path> preferred(Path directory) throws IOException {
        try (var files = Files.list(directory)) {
            return files.filter(Files::isRegularFile).filter(p -> FORMATS.contains(extension(p)))
                    .filter(p -> !p.getFileName().toString().startsWith("."))
                    .filter(p -> !stem(p).equals("免责声明"))
                    .sorted(Comparator.<Path>comparingInt(p -> FORMATS.indexOf(extension(p)))
                            .thenComparing(p -> p.getFileName().toString())).toList();
        }
    }

    private static String extension(Path file) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String stem(Path file) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot < 0 ? name : name.substring(0, dot);
    }

    private static KnowledgeBaseUnavailableException unavailable() {
        return new KnowledgeBaseUnavailableException("Knowledge source could not be extracted safely.");
    }
}
