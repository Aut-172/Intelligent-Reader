package reader.windows.local

import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.text.PDFTextStripper
import reader.core.TextParser
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

enum class Format { TEXT, MARKDOWN, PDF }
enum class Degradation { OCR_REQUIRED, EMPTY_TEXT }
data class Block(val ordinal: Int, val page: Int?, val heading: String?, val text: String)
internal data class ParseResult(val blocks: List<Block>, val degradation: Degradation? = null)
internal class ParseFailure(val code: String) : Exception(code)

internal object LocalParser {
    fun parse(format: Format, bytes: ByteArray): ParseResult = when (format) {
        Format.TEXT, Format.MARKDOWN -> parseText(format, bytes)
        Format.PDF -> parsePdf(bytes)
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

    private fun parsePdf(bytes: ByteArray): ParseResult = try {
        Loader.loadPDF(bytes).use { pdf ->
            if (pdf.isEncrypted && !pdf.currentAccessPermission.canExtractContent()) throw ParseFailure("PDF_EXTRACTION_DENIED")
            if (pdf.numberOfPages > 500) throw ParseFailure("PAGE_LIMIT_EXCEEDED")
            val stripper = PDFTextStripper().apply { sortByPosition = true }
            val blocks = mutableListOf<Block>()
            var missingText = false
            var characters = 0
            for (page in 1..pdf.numberOfPages) {
                stripper.startPage = page
                stripper.endPage = page
                val text = stripper.getText(pdf)
                characters += text.length
                if (characters > 5_000_000) throw ParseFailure("TEXT_LIMIT_EXCEEDED")
                val pageBlocks = TextParser.parse(text, false)
                if (pageBlocks.isEmpty()) missingText = true
                pageBlocks.forEach { blocks += Block(blocks.size, page, null, it.text) }
            }
            ParseResult(blocks, Degradation.OCR_REQUIRED.takeIf { missingText || blocks.isEmpty() })
        }
    } catch (_: InvalidPasswordException) {
        throw ParseFailure("PDF_PASSWORD_REQUIRED")
    } catch (_: IOException) {
        throw ParseFailure("INVALID_PDF")
    }
}
