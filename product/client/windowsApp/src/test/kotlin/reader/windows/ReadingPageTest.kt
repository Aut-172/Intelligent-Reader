package reader.windows

import reader.windows.ai.Evidence
import reader.windows.local.Block
import reader.windows.local.Document
import reader.windows.local.Note
import java.awt.image.BufferedImage
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import javax.swing.text.StyleConstants

class ReadingPageTest {
    private val markdown = Document("doc", "notes.md", "v1", "READY", null)

    @Test fun rendersOnlyBoundedLocalRelativeImages() {
        val root = Files.createTempDirectory("markdown-images")
        val outside = Files.createTempFile("outside-image", ".png")
        try {
            Files.createDirectories(root.resolve("assets"))
            val image = root.resolve("assets").resolve("sample.png")
            ImageIO.write(BufferedImage(2, 3, BufferedImage.TYPE_INT_ARGB), "png", image.toFile())
            ImageIO.write(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB), "png", outside.toFile())
            val source = "Before ![picture](assets\\sample.png) after ![blocked](https://example.org/a.png)"
            val page = renderReadingPage(markdown, listOf(Block(0, null, null, source)), null, markdownBaseDir = root)
            val index = page.content.text.indexOf('\uFFFC')
            assertTrue(index >= 0)
            assertEquals(2, StyleConstants.getIcon(page.styled.getCharacterElement(index).attributes).iconWidth)
            assertTrue("blocked" in page.content.text)
            assertFalse("https://" in page.content.text)
            assertNull(loadMarkdownImage(root, "../${outside.fileName}"))
            assertNull(loadMarkdownImage(root, outside.toString()))
            assertNull(loadMarkdownImage(root, "C:\\outside.png"))
            assertNull(loadMarkdownImage(root, "//server/share.png"))
            assertNull(loadMarkdownImage(root, "https://example.org/a.png"))
            assertNull(loadMarkdownImage(root, "assets/missing.png"))
            assertNull(loadMarkdownImage(null, "assets/sample.png"))
            assertEquals("Before picture\n\n", renderReadingPage(markdown,
                listOf(Block(0, null, null, "Before ![picture](assets/sample.png)")), null).content.text)
            assertEquals("![literal](assets/sample.png)", renderReadingPage(markdown,
                listOf(Block(0, null, null, "```\n![literal](assets/sample.png)\n```")), null,
                markdownBaseDir = root).content.text.trimEnd())
        } finally {
            Files.deleteIfExists(root.resolve("assets/sample.png"))
            Files.deleteIfExists(root.resolve("assets"))
            Files.deleteIfExists(root)
            Files.deleteIfExists(outside)
        }
    }

    @Test fun readerLabelsSeparateScansAwaitingOcrFromReadableDocuments() {
        val scan = markdown.copy(title = "scan.pdf", degradation = "OCR_REQUIRED")
        assertEquals("扫描页待识别", documentStatusLabel(scan))
        assertEquals("扫描页待识别", documentStatusLabel(scan, hasIndexedText = false))
        assertEquals("部分扫描页待识别", documentStatusLabel(scan, hasIndexedText = true))
        assertEquals("可阅读", documentStatusLabel(scan.copy(degradation = null)))
        assertEquals("解析失败", documentStatusLabel(scan.copy(status = "FAILED")))
    }

    @Test fun rendersImportedMarkdownAsSafeSelectableTypography() {
        val source = "# Chapter\nA **bold** and *soft* [local](https://example.org/image.png) line.\n- Item\n> Quoted\n```kotlin\nval n = 1\n```"
        val page = renderReadingPage(markdown, listOf(Block(4, null, "Chapter", source)), null)
        val text = page.content.text
        assertEquals("Chapter\nA bold and soft local line.\n• Item\n│ Quoted\nval n = 1", text.trimEnd())
        assertFalse("https://" in text)
        assertFalse("```" in text)
        assertTrue(StyleConstants.isBold(page.styled.getCharacterElement(text.indexOf("bold")).attributes))
        assertTrue(StyleConstants.isItalic(page.styled.getCharacterElement(text.indexOf("soft")).attributes))
        assertTrue(StyleConstants.isUnderline(page.styled.getCharacterElement(text.indexOf("local")).attributes))
        assertEquals(ReaderFonts.family, StyleConstants.getFontFamily(page.styled.getCharacterElement(text.indexOf("Chapter")).attributes))
        assertEquals(ReaderFonts.family, StyleConstants.getFontFamily(page.styled.getCharacterElement(text.indexOf("bold")).attributes))
        assertEquals("Monospaced", StyleConstants.getFontFamily(page.styled.getCharacterElement(text.indexOf("val n")).attributes))
        assertEquals(4, page.content.ordinalAt(text.indexOf("Item")))
        assertNull(page.selection(text.indexOf("bold"), text.length))
        val selection = requireNotNull(page.selection(text.indexOf("bold"), text.indexOf("bold") + 4))
        assertEquals("bold", selection.quote)
        assertEquals("Quote: bold\nRange: ${selection.start}–${selection.end}\n\nMy thought", annotationText(selection, "My thought"))
    }

    @Test fun prefersInstalledSansSerifOnlyWhenItSupportsChineseAndLatin() {
        val installed = listOf("Microsoft YaHei", "Microsoft YaHei UI")
        assertEquals("Microsoft YaHei UI", ReaderFonts.chooseFamily(installed) { it == "Microsoft YaHei UI" })
        assertEquals("Microsoft YaHei", ReaderFonts.chooseFamily(installed) { it == "Microsoft YaHei" })
        assertEquals("SansSerif", ReaderFonts.chooseFamily(installed) { false })
        assertEquals("SansSerif", ReaderFonts.chooseFamily(emptyList()) { true })
    }

    @Test fun keepsRawEvidenceMappingForVisibleTextAndPlainDocuments() {
        val source = "# Title\nA **bold** phrase"
        val page = renderReadingPage(markdown, listOf(Block(1, null, "Title", source)), null)
        val evidence = Evidence("doc", "v1", 1, source.indexOf("bold"), "bold")
        val range = requireNotNull(page.excerptRange(evidence))
        assertEquals("bold", page.content.text.substring(range))
        assertNull(page.excerptRange(evidence.copy(start = source.indexOf("**"), text = "**bold**")))
        val plain = renderReadingPage(markdown.copy(title = "notes.txt"), listOf(Block(0, null, null, "# literal")), null)
        assertEquals("# literal\n\n", plain.content.text)
        assertEquals("# literal", plain.content.text.substring(requireNotNull(plain.excerptRange(
            Evidence("doc", "v1", 0, 0, "# literal")))))
    }

    @Test fun restoresOnlyTheExactSavedAnnotationSelection() {
        val page = renderReadingPage(markdown, listOf(Block(5, null, null, "**same** same")), null)
        val start = page.content.text.lastIndexOf("same")
        val selection = requireNotNull(page.selection(start, start + 4))
        val note = Note("note", "v1", 5, annotationText(selection, "My comment"), false)
        assertEquals(start until start + 4, page.annotationRange(note))
        assertNull(page.annotationRange(note.copy(text = note.text.replace("Quote: same", "Quote: other"))))
        assertNull(page.annotationRange(note.copy(stale = true)))
    }
}
