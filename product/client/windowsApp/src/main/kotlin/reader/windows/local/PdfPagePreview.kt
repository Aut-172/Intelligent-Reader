package reader.windows.local

import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import java.awt.image.BufferedImage
import java.io.IOException
import kotlin.math.sqrt

internal object PdfPagePreview {
    fun render(bytes: ByteArray, page: Int): BufferedImage = try {
        Loader.loadPDF(bytes).use { pdf ->
            require(pdf.numberOfPages <= 500 && page in 1..pdf.numberOfPages) { "PDF_PAGE_OUT_OF_RANGE" }
            val crop = pdf.getPage(page - 1).cropBox
            val width = crop.width.toDouble()
            val height = crop.height.toDouble()
            require(width.isFinite() && height.isFinite() && width in 1.0..10_000.0 &&
                height in 1.0..10_000.0) { "PDF_PAGE_TOO_LARGE" }
            val scale = minOf(1.5, 1400.0 / width, 1400.0 / height, sqrt(2_000_000.0 / (width * height)))
            val image = PDFRenderer(pdf).apply { isSubsamplingAllowed = true }
                .renderImage(page - 1, scale.toFloat(), ImageType.RGB)
            if (image.width > 1400 || image.height > 1400 || image.width.toLong() * image.height > 2_000_000) {
                image.flush()
                throw IllegalArgumentException("PDF_PAGE_TOO_LARGE")
            }
            image
        }
    } catch (_: InvalidPasswordException) {
        throw IllegalArgumentException("PDF_PASSWORD_REQUIRED")
    } catch (_: IOException) {
        throw IllegalArgumentException("INVALID_PDF")
    }
}
