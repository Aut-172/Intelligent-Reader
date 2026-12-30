package reader.windows.local

import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import java.awt.image.BufferedImage
import java.io.IOException

internal object PdfPagePreview {
    fun pageCount(bytes: ByteArray): Int = try {
        Loader.loadPDF(bytes).use { pdf ->
            require(pdf.numberOfPages in 1..500) { "PDF_PAGE_OUT_OF_RANGE" }
            pdf.numberOfPages
        }
    } catch (_: InvalidPasswordException) {
        throw IllegalArgumentException("PDF_PASSWORD_REQUIRED")
    } catch (_: IOException) {
        throw IllegalArgumentException("INVALID_PDF")
    }

    fun render(bytes: ByteArray, page: Int): BufferedImage = render(bytes, page, 1400, 1400, 2_000_000)

    fun render(bytes: ByteArray, page: Int, targetWidth: Int, targetHeight: Int): BufferedImage =
        render(bytes, page, targetWidth, targetHeight, 12_000_000)

    private fun render(bytes: ByteArray, page: Int, targetWidth: Int, targetHeight: Int, maxPixels: Int): BufferedImage = try {
        require(targetWidth in 1..4096 && targetHeight in 1..4096) { "PDF_RENDER_SIZE_OUT_OF_RANGE" }
        Loader.loadPDF(bytes).use { pdf ->
            require(pdf.numberOfPages in 1..500 && page in 1..pdf.numberOfPages) { "PDF_PAGE_OUT_OF_RANGE" }
            val pdfPage = pdf.getPage(page - 1)
            val crop = pdfPage.cropBox
            val rotated = pdfPage.rotation % 180 != 0
            val width = (if (rotated) crop.height else crop.width).toDouble()
            val height = (if (rotated) crop.width else crop.height).toDouble()
            require(width.isFinite() && height.isFinite() && width in 1.0..10_000.0 &&
                height in 1.0..10_000.0) { "PDF_PAGE_TOO_LARGE" }
            val scale = minOf(targetWidth.toDouble() / width, targetHeight.toDouble() / height,
                4096.0 / width, 4096.0 / height, kotlin.math.sqrt(maxPixels.toDouble() / (width * height)))
            val image = PDFRenderer(pdf).apply { isSubsamplingAllowed = true }
                .renderImage(page - 1, scale.toFloat(), ImageType.RGB)
            if (image.width > 4096 || image.height > 4096 || image.width.toLong() * image.height > maxPixels + 8192L) {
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
