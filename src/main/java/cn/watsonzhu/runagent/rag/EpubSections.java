package cn.watsonzhu.runagent.rag;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.parser.Parser;
import org.jsoup.select.NodeVisitor;

import static cn.watsonzhu.runagent.rag.KnowledgeDocumentLoader.addSection;

final class EpubSections {
    private static final int MAX_ENTRY_BYTES = 4 * 1024 * 1024;
    private static final int MAX_BOOK_BYTES = 64 * 1024 * 1024;

    private final ZipFile zip;
    private int bytesRead;

    private EpubSections(ZipFile zip) {
        this.zip = zip;
    }

    static List<KnowledgeDocumentLoader.Section> read(Path path) throws IOException {
        try (var zip = new ZipFile(path.toFile())) {
            return new EpubSections(zip).readBook();
        }
    }

    private List<KnowledgeDocumentLoader.Section> readBook() throws IOException {
        Element root = parse("META-INF/container.xml", Parser.xmlParser()).selectFirst("rootfile[full-path]");
        if (root == null) throw new IOException("Missing EPUB package");
        String packagePath = root.attr("full-path");
        var opf = parse(packagePath, Parser.xmlParser());
        Element spine = opf.selectFirst("spine");
        if (spine == null) throw new IOException("Missing EPUB spine");

        var manifest = new HashMap<String, Element>();
        opf.select("manifest > item[id][href]").forEach(item -> manifest.put(item.id(), item));
        var nav = manifest.values().stream().filter(item -> item.hasAttr("properties")
                && List.of(item.attr("properties").split("\\s+")).contains("nav")).findFirst().orElse(null);
        var ncx = manifest.get(spine.attr("toc"));
        var titles = new HashMap<String, Map<String, String>>();
        readToc(packagePath, nav, true, titles);
        readToc(packagePath, ncx, false, titles);

        var sections = new ArrayList<KnowledgeDocumentLoader.Section>();
        var readSpine = new LinkedHashSet<String>();
        String activeChapter = null;
        for (var ref : spine.select("itemref[idref]")) {
            var item = manifest.get(ref.attr("idref"));
            if (item == null || item == nav || !isHtml(item)) continue;
            var target = Target.resolve(packagePath, item.attr("href"));
            if (target == null || !readSpine.add(target.path())) continue;
            var body = parse(target.path(), Parser.htmlParser()).body();
            body.select("nav, script, style, noscript, template, svg, [hidden]").remove();
            var chapterTitles = titles.getOrDefault(target.path(), Map.of());
            activeChapter = appendBody(sections, target.path(), body, chapterTitles, activeChapter);
        }
        return sections;
    }

    private static boolean isHtml(Element item) {
        return switch (item.attr("media-type")) {
            case "application/xhtml+xml", "text/html" -> true;
            default -> false;
        };
    }

    private void readToc(String packagePath, Element item, boolean html,
            Map<String, Map<String, String>> titles) throws IOException {
        var target = item == null ? null : Target.resolve(packagePath, item.attr("href"));
        if (target == null || zip.getEntry(target.path()) == null) return;
        var toc = parse(target.path(), html ? Parser.htmlParser() : Parser.xmlParser());
        if (html) {
            for (var nav : toc.select("nav")) {
                if (List.of(nav.attr("epub:type").split("\\s+")).contains("toc")
                        || nav.attr("role").equals("doc-toc")) {
                    nav.select("a[href]").forEach(a -> addTitle(titles, target.path(), a.attr("href"), a.text()));
                }
            }
        } else {
            for (var point : toc.select("navMap navPoint")) {
                var label = point.selectFirst(":root > navLabel > text");
                var content = point.selectFirst(":root > content[src]");
                if (label != null && content != null) {
                    addTitle(titles, target.path(), content.attr("src"), label.text());
                }
            }
        }
    }

    private static void addTitle(Map<String, Map<String, String>> titles, String tocPath, String href, String title) {
        var target = Target.resolve(tocPath, href);
        if (target != null && !title.isBlank()) {
            titles.computeIfAbsent(target.path(), key -> new HashMap<>()).putIfAbsent(target.anchor(), title.strip());
        }
    }

    private static String appendBody(List<KnowledgeDocumentLoader.Section> sections, String path, Element body,
            Map<String, String> titles, String previousChapter) {
        var matchedAnchors = new HashMap<Element, String>();
        for (var element : body.getAllElements()) {
            String anchor = element.id().isEmpty() ? element.attr("name") : element.id();
            if (!anchor.isEmpty() && titles.containsKey(anchor)) matchedAnchors.put(element, titles.get(anchor));
        }
        class BodyReader implements NodeVisitor {
            private final StringBuilder content = new StringBuilder();
            private final LinkedHashSet<String> boundaries = new LinkedHashSet<>();
            private String locator = path;
            // An EPUB chapter may start on a title-only page and continue through several spine items.
            private String chapter = titles.getOrDefault("", previousChapter);
            private int headingNumber;

            @Override public void head(Node node, int depth) {
                if (node instanceof TextNode text) {
                    content.append(text.text());
                } else if (node instanceof Element element) {
                    var title = matchedAnchors.get(element);
                    if (title != null) {
                        String anchor = element.id().isEmpty() ? element.attr("name") : element.id();
                        if (boundaries.add(anchor)) split(path + "#" + anchor, title);
                    } else if (matchedAnchors.isEmpty() && !titles.containsKey("") && isHeading(element)) {
                        String heading = element.text().strip();
                        if (!heading.isBlank()) split(path + "#heading-" + ++headingNumber, heading);
                    }
                    if (element.isBlock() || element.normalName().equals("br")) newline();
                }
            }

            @Override public void tail(Node node, int depth) {
                if (node instanceof Element element && element.isBlock()) newline();
                if (node == body) addSection(sections, locator, chapter, content);
            }

            private void newline() {
                if (!content.isEmpty() && content.charAt(content.length() - 1) != '\n') content.append('\n');
            }

            private void split(String nextLocator, String nextChapter) {
                addSection(sections, locator, chapter, content);
                locator = nextLocator;
                chapter = nextChapter;
            }
        }
        var reader = new BodyReader();
        body.traverse(reader);
        return reader.chapter;
    }

    private static boolean isHeading(Element element) {
        return switch (element.normalName()) {
            case "h1", "h2", "h3", "h4", "h5", "h6" -> true;
            default -> false;
        };
    }

    private Document parse(String path, Parser parser) throws IOException {
        var entry = zip.getEntry(path);
        int limit = Math.min(MAX_ENTRY_BYTES, MAX_BOOK_BYTES - bytesRead);
        if (entry == null || entry.isDirectory() || entry.getSize() > limit) {
            throw new IOException("EPUB entry missing or exceeds size limit");
        }
        try (var input = zip.getInputStream(entry)) {
            byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) throw new IOException("EPUB exceeds size limit");
            bytesRead += bytes.length;
            // Jsoup parses the supplied bytes only. It does not resolve XML entities or fetch external resources.
            return Jsoup.parse(new ByteArrayInputStream(bytes), null, "", parser);
        }
    }

    private record Target(String path, String anchor) {
        static Target resolve(String currentPath, String href) {
            if (href.isBlank()) return null;
            try {
                var reference = new URI(href.strip().replace(" ", "%20"));
                if (reference.isAbsolute() || reference.getRawAuthority() != null || reference.getRawQuery() != null) {
                    return null;
                }
                var base = new URI(null, null, "/" + currentPath, null);
                var resolved = base.resolve(reference).normalize();
                String path = resolved.getPath();
                if (path == null || !path.startsWith("/") || path.contains("/../") || path.endsWith("/..")) return null;
                return new Target(path.substring(1), resolved.getFragment() == null ? "" : resolved.getFragment());
            } catch (URISyntaxException e) {
                return null;
            }
        }
    }
}
