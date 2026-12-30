package reader.windows.local

import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory
import org.apache.pdfbox.text.PDFTextStripper
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.awt.Color
import java.awt.Font
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalOcrTest {
    @get:Rule val folder = TemporaryFolder()

    private class FakeOcr(private val answer: OcrResult, override val available: Boolean = true) : OcrEngine {
        var calls = 0
        override fun recognize(image: BufferedImage, timeoutMillis: Long): OcrResult {
            calls++
            assertTrue(image.width > 0 && image.height > 0)
            assertTrue(timeoutMillis in 1..15_000)
            return answer
        }
    }

    @Test fun keepsNativePageAndRecognizesOnlyScannedPage() {
        val engine = FakeOcr(OcrResult.Text("SCAN CONTENT"))
        val result = LocalParser.parse(Format.PDF, pdfWithNativeAndScan(), engine)
        assertEquals(1, engine.calls)
        assertEquals(listOf(1, 2), result.blocks.map { it.page })
        assertTrue(result.blocks.first().text.contains("NATIVE CONTENT"))
        assertTrue(result.blocks.last().text.contains("SCAN CONTENT"))
        assertEquals(null, result.degradation)
        assertEquals(listOf(OcrPage(2, OcrStatus.RECOGNIZED)), result.ocrPages)
    }

    @Test fun unavailableFailureAndEmptyDoNotInventBlocks() {
        val bytes = pdfWithNativeAndScan()
        val unavailable = FakeOcr(OcrResult.Text("ignored"), false)
        val first = LocalParser.parse(Format.PDF, bytes, unavailable)
        assertEquals(0, unavailable.calls)
        assertEquals(Degradation.OCR_REQUIRED, first.degradation)
        assertEquals(OcrStatus.UNAVAILABLE, first.ocrPages.single().status)
        for ((answer, status) in listOf(OcrResult.Failed to OcrStatus.FAILED,
            OcrResult.Text("  ") to OcrStatus.EMPTY)) {
            val result = LocalParser.parse(Format.PDF, bytes, FakeOcr(answer))
            assertEquals(Degradation.OCR_REQUIRED, result.degradation)
            assertEquals(status, result.ocrPages.single().status)
            assertEquals(1, result.blocks.size)
        }
    }

    @Test fun pageAndAssetLimitsSkipWithoutInvokingEngine() {
        val engine = FakeOcr(OcrResult.Text("SHOULD NOT APPEAR"))
        val bytes = PDDocument().use { pdf ->
            pdf.addPage(PDPage(PDRectangle(30_000f, 30_000f)))
            val stream = ByteArrayOutputStream()
            pdf.save(stream)
            stream.toByteArray()
        }
        val result = LocalParser.parse(Format.PDF, bytes, engine)
        assertEquals(0, engine.calls)
        assertEquals(OcrStatus.SKIPPED_LIMIT, result.ocrPages.single().status)
        assertEquals(Degradation.OCR_REQUIRED, result.degradation)
        assertFalse(TesseractOcr.fromEnvironment(emptyMap()).available)
        assertFalse(TesseractOcr.fromEnvironment(mapOf("READER_OCR_TESSERACT" to "relative.exe",
            "READER_OCR_TESSDATA" to "relative", "READER_OCR_LANG" to "eng;evil")).available)
    }

    @Test fun configuredLocalTesseractRecognizesGeneratedScan() {
        val engine = TesseractOcr.fromEnvironment()
        if (System.getenv("READER_OCR_INTEGRATION") != "true") return
        assertTrue(engine.available, "Set READER_OCR_TESSERACT, READER_OCR_TESSDATA and READER_OCR_LANG")
        val result = LocalParser.parse(Format.PDF, pdfWithNativeAndScan(), engine)
        assertEquals(OcrStatus.RECOGNIZED, result.ocrPages.single().status)
        assertTrue(result.blocks.last().text.uppercase().contains("SCAN CONTENT"))
        assertEquals(null, result.degradation)
    }

    @Test fun imageOnlyPdfBecomesSearchableInFreshLibrary() {
        if (System.getenv("READER_OCR_INTEGRATION") != "true") return
        assertTrue(TesseractOcr.fromEnvironment().available, "OCR integration configuration is required")
        val bytes = PDDocument().use { pdf ->
            val scan = PDPage()
            pdf.addPage(scan)
            addScan(pdf, scan)
            val stream = ByteArrayOutputStream()
            pdf.save(stream)
            stream.toByteArray()
        }
        Loader.loadPDF(bytes).use { pdf ->
            assertTrue(PDFTextStripper().getText(pdf).isBlank())
        }
        val root = folder.root.toPath()
        val library = LocalLibrary(root.resolve("reader.db"))
        val document = library.import(root.resolve("scan.pdf").apply { writeBytes(bytes) })
        assertTrue(library.processNext())
        assertFalse(library.processNext())
        assertEquals("READY", library.documents().single().status)
        assertEquals(null, library.documents().single().degradation)
        val hit = library.search("SCAN", document.id).single()
        assertEquals(1, hit.block.page)
        assertTrue(hit.block.text.uppercase().contains("SCAN CONTENT"))
        assertEquals(hit.block, library.blocks(document.id).single())
    }

    private fun pdfWithNativeAndScan(): ByteArray = PDDocument().use { pdf ->
        val native = PDPage()
        pdf.addPage(native)
        PDPageContentStream(pdf, native).use { content ->
            content.beginText()
            content.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 16f)
            content.newLineAtOffset(50f, 700f)
            content.showText("NATIVE CONTENT")
            content.endText()
        }
        val scan = PDPage()
        pdf.addPage(scan)
        addScan(pdf, scan)
        val stream = ByteArrayOutputStream()
        pdf.save(stream)
        stream.toByteArray()
    }

    private fun addScan(pdf: PDDocument, scan: PDPage) {
        val image = BufferedImage(800, 200, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            graphics.color = Color.WHITE
            graphics.fillRect(0, 0, image.width, image.height)
            graphics.color = Color.BLACK
            graphics.font = Font("SansSerif", Font.BOLD, 64)
            graphics.drawString("SCAN CONTENT", 30, 120)
        } finally {
            graphics.dispose()
        }
        PDPageContentStream(pdf, scan).use { content ->
            content.drawImage(LosslessFactory.createFromImage(pdf, image), 50f, 500f, 500f, 125f)
        }
        image.flush()
    }
}
