package reader.androidapp

import android.content.Context
import android.net.Uri

internal data class PdfIndexPage(
    val pageIndex: Int,
    val pageCount: Int,
    val text: String,
    val truncated: Boolean
)

internal class PdfIndexExtraction(context: Context) {
    private val preview = PdfPagePreview(context)

    fun extractPage(uri: Uri, pageIndex: Int): PdfIndexPage = preview.indexPage(uri, pageIndex)
}

internal const val MAX_INDEX_PAGE_CHARS = 16_384
internal const val MAX_INDEX_PAGE_MILLIS = 7_500L

internal fun boundedPdfIndexText(parts: Sequence<String>, nowMillis: () -> Long): PdfPreviewText {
    val started = nowMillis()
    val output = StringBuilder()
    for (part in parts) {
        if (nowMillis() - started >= MAX_INDEX_PAGE_MILLIS) return PdfPreviewText(output.toString(), true)
        if (part.isEmpty()) continue
        if (output.isNotEmpty()) {
            if (output.length == MAX_INDEX_PAGE_CHARS) return PdfPreviewText(output.toString(), true)
            output.append('\n')
        }
        val remaining = MAX_INDEX_PAGE_CHARS - output.length
        var end = minOf(part.length, remaining)
        if (end < part.length && end > 0 && Character.isHighSurrogate(part[end - 1]) && Character.isLowSurrogate(part[end])) end--
        if (end == 0) return PdfPreviewText(output.toString(), true)
        output.append(part, 0, end)
        if (end < part.length) return PdfPreviewText(output.toString(), true)
    }
    return PdfPreviewText(output.toString(), false)
}

internal fun validatePdfIndexPage(
    requestedIndex: Int,
    pageIndex: Int,
    pageCount: Int,
    text: String,
    truncated: Boolean
): PdfIndexPage {
    if (pageCount !in 1..PdfPagePreview.MAX_PAGES || requestedIndex !in 0 until pageCount ||
        pageIndex != requestedIndex || text.length > MAX_INDEX_PAGE_CHARS
    ) throw PdfPreviewFailure("隔离索引文字结果无效")
    return PdfIndexPage(pageIndex, pageCount, text, truncated)
}
