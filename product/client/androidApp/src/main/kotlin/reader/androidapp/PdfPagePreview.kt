package reader.androidapp

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import kotlin.math.sqrt

internal data class PdfPreviewPage(val bitmap: Bitmap, val index: Int, val pageCount: Int)

internal class PdfPagePreview(private val resolver: ContentResolver) {
    fun render(uri: Uri, index: Int): PdfPreviewPage {
        val descriptor = resolver.openFileDescriptor(uri, "r") ?: throw PdfPreviewFailure("无法读取所选文件")
        val renderer = try {
            val size = descriptor.statSize
            validatePdfPreviewFileSize(size)
            PdfRenderer(descriptor)
        } catch (failure: Throwable) {
            descriptor.close()
            throw failure
        }
        renderer.use {
            val count = renderer.pageCount
            validatePdfPreviewPageCount(count)
            if (index !in 0 until count) throw PdfPreviewFailure("页码超出范围")
            renderer.openPage(index).use { page ->
                val (width, height) = pdfPreviewDimensions(page.width, page.height)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return PdfPreviewPage(bitmap, index, count)
                } catch (failure: Throwable) {
                    bitmap.recycle()
                    throw failure
                }
            }
        }
    }

    companion object {
        internal const val MAX_FILE_BYTES = 25L * 1024 * 1024
        internal const val MAX_PAGES = 500
    }
}

internal fun pdfPreviewDimensions(width: Int, height: Int): Pair<Int, Int> {
    if (width <= 0 || height <= 0) throw PdfPreviewFailure("PDF 页面尺寸无效")
    val scale = minOf(1.0, 1600.0 / maxOf(width, height), sqrt(2_000_000.0 / (width.toDouble() * height)))
    return maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
}

internal fun validatePdfPreviewFileSize(size: Long) {
    if (size <= 0 || size > PdfPagePreview.MAX_FILE_BYTES) {
        throw PdfPreviewFailure("文件大小未知、为空或超过 25 MiB；未预览")
    }
}

internal fun validatePdfPreviewPageCount(count: Int) {
    if (count !in 1..PdfPagePreview.MAX_PAGES) throw PdfPreviewFailure("PDF 须为 1–500 页；未预览")
}

internal class PdfPreviewFailure(message: String) : Exception(message)
