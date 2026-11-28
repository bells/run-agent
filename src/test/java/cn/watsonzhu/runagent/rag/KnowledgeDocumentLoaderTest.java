package cn.watsonzhu.runagent.rag;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import cn.watsonzhu.runagent.exception.KnowledgeBaseUnavailableException;
import cn.watsonzhu.runagent.config.RagProperties;
import static org.assertj.core.api.Assertions.*;

class KnowledgeDocumentLoaderTest {
    @TempDir Path directory;
    private final KnowledgeDocumentLoader loader = new KnowledgeDocumentLoader();

    @Test void loadsPortableSyntheticFixture() throws Exception {
        Path source = directory.resolve("synthetic-running-knowledge.txt");
        try (var input = new org.springframework.core.io.ClassPathResource("fixtures/synthetic-running-knowledge.txt").getInputStream()) {
            Files.copy(input, source);
        }
        assertThat(loader.load(source).getFirst().getText()).contains("自创训练知识");
    }

    @Test void loadsSyntheticTextWithOnlySafeMetadata() throws Exception {
        Path source = directory.resolve("自创训练说明.txt");
        Files.writeString(source, "自创知识：轻松训练采用能自然交谈的强度，训练安排需考虑个人恢复情况。");
        var docs = loader.load(source);
        assertThat(docs).hasSize(1);
        assertThat(docs.getFirst().getMetadata()).containsEntry("sourceTitle", "自创训练说明")
                .containsEntry("sourceType", "book");
        assertThat(docs.getFirst().getMetadata().toString()).doesNotContain(directory.toString());
    }

    @Test void choosesOneVersionPerBookAndIgnoresDisclaimers() throws Exception {
        for (String title : new String[] {"甲书", "乙书", "丙书", "丁书"}) {
            Path book = Files.createDirectory(directory.resolve(title));
            Files.writeString(book.resolve("a.md"), "自创知识：训练之后应安排足够的恢复。");
            Files.writeString(book.resolve("a.txt"), "自创知识：轻松跑采用舒适的强度并逐步增加时长。");
            Files.writeString(book.resolve("免责声明.txt"), "这是下载声明。");
            Files.writeString(book.resolve("a.mobi"), "unsupported");
        }
        assertThat(loader.load(directory)).hasSize(4).allSatisfy(doc -> {
            assertThat(doc.getText()).contains("轻松跑");
            assertThat(doc.getMetadata().get("filename")).isEqualTo("a.txt");
        });
    }

    @Test void epubHasPriorityOverText() throws Exception {
        Files.writeString(directory.resolve("book.epub"), "selection only");
        Files.writeString(directory.resolve("book.txt"), "selection only");
        assertThat(loader.selectSources(directory)).extracting(p -> p.getFileName().toString()).containsExactly("book.epub");
    }

    @Test void sectionModeRespectsEpubSpineAndTocAnchors() throws Exception {
        Path source = directory.resolve("synthetic.epub");
        writeEpub(source, java.util.Map.of(
                    "META-INF/container.xml", "<container><rootfiles><rootfile full-path='OPS/package.opf'/></rootfiles></container>",
                    "OPS/package.opf", """
                        <package version='2.0'><manifest>
                        <item id='one' href='part.xhtml' media-type='application/xhtml+xml'/>
                        <item id='two' href='intro.xhtml' media-type='application/xhtml+xml'/>
                        <item id='three' href='continuation.xhtml' media-type='application/xhtml+xml'/>
                        <item id='four' href='hidden-heading.xhtml' media-type='application/xhtml+xml'/>
                        <item id='five' href='after-heading.xhtml' media-type='application/xhtml+xml'/>
                        <item id='toc' href='toc.ncx' media-type='application/x-dtbncx+xml'/>
                        </manifest><spine toc='toc'><itemref idref='two'/><itemref idref='one'/><itemref idref='three'/>
                        <itemref idref='four'/><itemref idref='five'/></spine></package>
                        """,
                    "OPS/toc.ncx", """
                        <ncx><navMap><navPoint><navLabel><text>第一章</text></navLabel><content src='part.xhtml#a'/></navPoint>
                        <navPoint><navLabel><text>第二章</text></navLabel><content src='part.xhtml#b'/></navPoint></navMap></ncx>
                        """,
                    "OPS/part.xhtml", "<html><body><p id='a'>第一章正文。</p><p id='b'>第二章正文。</p></body></html>",
                    "OPS/continuation.xhtml", "<html><body><p>第二章续页。</p></body></html>",
                    "OPS/hidden-heading.xhtml", "<html><body><h1>第三章</h1></body></html>",
                    "OPS/after-heading.xhtml", "<html><body><p>第三章续页。</p></body></html>",
                    "OPS/intro.xhtml", "<html><body><p>无标题的序言。</p></body></html>"));
        var sections = loader.load(source, RagProperties.ChunkMode.SECTION);
        assertThat(sections).extracting(org.springframework.ai.document.Document::getText)
                .containsExactly("无标题的序言。", "第一章正文。", "第二章正文。", "第二章续页。", "第三章", "第三章续页。");
        assertThat(sections).extracting(doc -> doc.getMetadata().get("chapter"))
                .containsExactly(null, "第一章", "第二章", "第二章", "第三章", "第三章");
    }

    @Test void epub3UsesNavigationTitlesAndDoesNotIndexTheNavigationDocument() throws Exception {
        Path source = directory.resolve("synthetic-v3.epub");
        writeEpub(source, java.util.Map.of(
                "META-INF/container.xml", "<container><rootfile full-path='publication.opf'/></container>",
                "publication.opf", """
                    <package version='3.0' xmlns='http://www.idpf.org/2007/opf'>
                    <manifest><item id='navigation' href='nav.xhtml' properties='nav' media-type='application/xhtml+xml'/>
                    <item id='legacy' href='toc.ncx' media-type='application/x-dtbncx+xml'/>
                    <item id='text' href='chap%20one.xhtml' media-type='application/xhtml+xml'/></manifest>
                    <spine toc='legacy'><itemref idref='navigation'/><itemref idref='text'/></spine></package>
                    """,
                "nav.xhtml", "<html><body><nav epub:type='toc'><a href='chap%20one.xhtml#example'>目录标题</a></nav></body></html>",
                "toc.ncx", "<ncx><navMap><navPoint><navLabel><text>过时标题</text></navLabel><content src='chap%20one.xhtml#example'/></navPoint></navMap></ncx>",
                "chap one.xhtml", "<html><body><h1 id='example'>正文标题</h1><p>独立的章节内容。</p></body></html>"));
        assertThat(loader.load(source, RagProperties.ChunkMode.SECTION)).singleElement().satisfies(section -> {
            assertThat(section.getMetadata()).containsEntry("chapter", "目录标题").doesNotContainKey("filename");
            assertThat(section.getText()).contains("正文标题", "独立的章节内容。").doesNotContain("目录标题");
        });
    }

    private static void writeEpub(Path source, java.util.Map<String, String> entries) throws Exception {
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(source))) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new java.util.zip.ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
    }

    @Test void missingEmptyUnsupportedAndGarbledSourcesFailSafely() throws Exception {
        for (String name : new String[] {"empty.txt", "bad.epub", "bad.mobi", "garbled.txt"}) {
            Path source = directory.resolve(name);
            Files.writeString(source, name.equals("garbled.txt") ? "\uFFFD".repeat(100) : "");
            assertThatThrownBy(() -> loader.load(source)).isInstanceOf(KnowledgeBaseUnavailableException.class)
                    .hasMessage("Knowledge source could not be extracted safely.");
        }
        assertThatThrownBy(() -> loader.load(directory.resolve("missing.txt")))
                .isInstanceOf(KnowledgeBaseUnavailableException.class)
                .hasMessageNotContaining(directory.toString());
    }
}
