package reader.windows.local

import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.rendering.PDFRenderer
import reader.core.TextParser
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

enum class Format { TEXT, MARKDOWN, PDF }
enum class Degradation { OCR_REQUIRED, EMPTY_TEXT }
data class Block(val ordinal: Int, val page: Int?, val heading: String?, val text: String)
internal enum class OcrStatus { RECOGNIZED, EMPTY, UNAVAILABLE, FAILED, SKIPPED_LIMIT }
internal data class OcrPage(val page: Int, val status: OcrStatus)
internal data class ParseResult(
    val blocks: List<Block>,
    val degradation: Degradation? = null,
    val ocrPages: List<OcrPage> = emptyList()
)
internal class ParseFailure(val code: String) : Exception(code)

internal object LocalParser {
    fun parse(format: Format, bytes: ByteArray): ParseResult = parse(format, bytes, TesseractOcr.fromEnvironment())

    internal fun parse(format: Format, bytes: ByteArray, ocr: OcrEngine): ParseResult = when (format) {
        Format.TEXT, Format.MARKDOWN -> parseText(format, bytes)
        Format.PDF -> parsePdf(bytes, ocr)
    }

    private fun parseText(format: Format, bytes: ByteArray): ParseResult {
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw ParseFailure("INVALID_UTF8")
        }
        if ('\u0000' in text) throw ParseFailure("INVALID_TEXT")
        val blocks = TextParser.parse(text, format == Format.MARKDOWN).map { Block(it.ordinal, null, it.heading, it.text) }
        return ParseResult(blocks, Degradation.EMPTY_TEXT.takeIf { blocks.isEmpty() })
    }

    private fun parsePdf(bytes: ByteArray, ocr: OcrEngine): ParseResult = try {
        Loader.loadPDF(bytes).use { pdf ->
            if (pdf.isEncrypted && !pdf.currentAccessPermission.canExtractContent()) throw ParseFailure("PDF_EXTRACTION_DENIED")
            if (pdf.numberOfPages > 500) throw ParseFailure("PAGE_LIMIT_EXCEEDED")
            val stripper = PDFTextStripper().apply { sortByPosition = true }
            val blocks = mutableListOf<Block>()
            val ocrPages = mutableListOf<OcrPage>()
            var characters = 0
            var renderedPixels = 0L
            val deadline = System.nanoTime() + 60_000_000_000L
            val renderer by lazy { PDFRenderer(pdf).apply { isSubsamplingAllowed = true } }
            for (page in 1..pdf.numberOfPages) {
                stripper.startPage = page
                stripper.endPage = page
                val text = stripper.getText(pdf)
                characters += text.length
                if (characters > 5_000_000) throw ParseFailure("TEXT_LIMIT_EXCEEDED")
                val pageBlocks = TextParser.parse(text, false)
                pageBlocks.forEach { blocks += Block(blocks.size, page, null, it.text) }
                if (pageBlocks.isNotEmpty()) continue
                val remainingMillis = (deadline - System.nanoTime()) / 1_000_000
                val cropBox = pdf.getPage(page - 1).cropBox
                val pixels = ocrPixels(cropBox.width.toDouble(), cropBox.height.toDouble())
                val recognition = when {
                    !ocr.available -> OcrResult.Unavailable
                    ocrPages.size >= 12 || remainingMillis <= 0 || pixels == null ||
                        renderedPixels + pixels > 48_000_000L -> OcrResult.SkippedLimit
                    else -> {
                        renderedPixels += pixels
                        try {
                            val image = renderer.renderImageWithDPI(page - 1, 200f)
                            try { ocr.recognize(image, minOf(15_000, remainingMillis)) }
                            finally { image.flush() }
                        } catch (_: IOException) {
                            OcrResult.Failed
                        } catch (_: RuntimeException) {
                            OcrResult.Failed
                        }
                    }
                }
                val ocrBlocks = if (recognition is OcrResult.Text && recognition.value.length <= 100_000 &&
                    characters + recognition.value.length <= 5_000_000) {
                    TextParser.parse(recognition.value, false)
                } else emptyList()
                val status = when {
                    recognition is OcrResult.Text && ocrBlocks.isNotEmpty() -> OcrStatus.RECOGNIZED
                    recognition is OcrResult.Text && (recognition.value.length > 100_000 ||
                        characters + recognition.value.length > 5_000_000) -> OcrStatus.FAILED
                    recognition is OcrResult.Text -> OcrStatus.EMPTY
                    recognition == OcrResult.Unavailable -> OcrStatus.UNAVAILABLE
                    recognition == OcrResult.SkippedLimit -> OcrStatus.SKIPPED_LIMIT
                    else -> OcrStatus.FAILED
                }
                ocrPages += OcrPage(page, status)
                if (status == OcrStatus.RECOGNIZED) {
                    characters += (recognition as OcrResult.Text).value.length
                    ocrBlocks.forEach { blocks += Block(blocks.size, page, null, it.text) }
                }
            }
            ParseResult(blocks, Degradation.OCR_REQUIRED.takeIf {
                blocks.isEmpty() || ocrPages.any { it.status != OcrStatus.RECOGNIZED }
            }, ocrPages)
        }
    } catch (_: InvalidPasswordException) {
        throw ParseFailure("PDF_PASSWORD_REQUIRED")
    } catch (_: IOException) {
        throw ParseFailure("INVALID_PDF")
    }

    private fun ocrPixels(width: Double, height: Double): Long? {
        if (!width.isFinite() || !height.isFinite() || width <= 0 || height <= 0) return null
        val pixelWidth = kotlin.math.ceil(width * 200 / 72).toLong() + 2
        val pixelHeight = kotlin.math.ceil(height * 200 / 72).toLong() + 2
        if (pixelWidth <= 0 || pixelHeight <= 0 || pixelWidth > 6_000_000 / pixelHeight) return null
        return pixelWidth * pixelHeight
    }
}
