package reader.windows.local

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.awt.Color
import java.nio.file.Path
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PdfPagePreviewTest {
    @get:Rule val folder = TemporaryFolder()
    private val root: Path get() = folder.root.toPath()
    private val library: LocalLibrary get() = LocalLibrary(root.resolve("reader.db"))

    private fun pdf(path: Path, vararg sizes: PDRectangle) {
        PDDocument().use { document ->
            sizes.forEach { document.addPage(PDPage(it)) }
            document.getPage(sizes.lastIndex).let { page ->
                PDPageContentStream(document, page).use { content ->
                    content.setNonStrokingColor(Color.RED)
                    content.addRect(0f, 0f, page.mediaBox.width, page.mediaBox.height)
                    content.fill()
                }
            }
            document.save(path.toFile())
        }
    }

    @Test fun previewsAnUnindexedPageFromTheImportedCopyWithoutTheSourceFile() {
        val file = root.resolve("scan.pdf")
        pdf(file, PDRectangle.LETTER, PDRectangle(9000f, 9000f))
        val document = library.import(file)
        file.deleteExisting()
        library.pdfPage(document.id, document.version, 2).useImage { image ->
            assertTrue(image.width in 1..1400)
            assertTrue(image.height in 1..1400)
            assertTrue(image.width.toLong() * image.height <= 2_000_000)
            assertEquals(Color.RED.rgb, image.getRGB(image.width / 2, image.height / 2))
        }
        assertEquals("QUEUED", library.documents().single().status)
        assertEquals("PDF_PAGE_OUT_OF_RANGE", assertFailsWith<IllegalArgumentException> {
            library.pdfPage(document.id, document.version, 3)
        }.message)
    }

    @Test fun rejectsStaleVersionAndNonPdfWithoutRendering() {
        val file = root.resolve("book.pdf")
        pdf(file, PDRectangle.LETTER)
        val document = library.import(file)
        val replacement = root.resolve("replacement.txt").apply { writeText("New version") }
        library.import(replacement, document.id, document.version)
        assertEquals("DOCUMENT_VERSION_CHANGED_REFRESH", assertFailsWith<IllegalArgumentException> {
            library.pdfPage(document.id, document.version, 1)
        }.message)
        assertEquals("NOT_A_PDF", assertFailsWith<IllegalArgumentException> {
            library.pdfPage(document.id, library.documents().single().version, 1)
        }.message)
    }

    @Test fun rejectsInvalidPageAndOversizedCropBeforeRendering() {
        val file = root.resolve("large.pdf")
        pdf(file, PDRectangle(10_001f, 100f))
        val document = library.import(file)
        assertEquals("PDF_PAGE_OUT_OF_RANGE", assertFailsWith<IllegalArgumentException> {
            library.pdfPage(document.id, document.version, 0)
        }.message)
        assertEquals("PDF_PAGE_TOO_LARGE", assertFailsWith<IllegalArgumentException> {
            library.pdfPage(document.id, document.version, 1)
        }.message)
    }

    @Test fun rendersViewportSizedOriginalPagesFromStoredCopy() {
        val file = root.resolve("wide.pdf")
        pdf(file, PDRectangle(1200f, 800f), PDRectangle.LETTER)
        val document = library.import(file)
        file.deleteExisting()
        assertEquals(2, library.pdfPageCount(document.id, document.version))
        library.pdfPage(document.id, document.version, 1, 2400, 4096).useImage { image ->
            assertEquals(2400, image.width)
            assertEquals(1600, image.height)
        }
        library.pdfPage(document.id, document.version, 2, 1000, 600).useImage { image ->
            assertTrue(image.width <= 1000)
            assertTrue(image.height <= 600)
            assertEquals(Color.RED.rgb, image.getRGB(image.width / 2, image.height / 2))
        }
        assertEquals("PDF_RENDER_SIZE_OUT_OF_RANGE", assertFailsWith<IllegalArgumentException> {
            library.pdfPage(document.id, document.version, 1, 4097, 100)
        }.message)
    }
}

private inline fun java.awt.image.BufferedImage.useImage(block: (java.awt.image.BufferedImage) -> Unit) {
    try { block(this) } finally { flush() }
}
