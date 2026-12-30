package reader.androidapp

internal data class PdfDocumentHits(val pages: List<Int>, val scannedPages: Int, val pageCount: Int) {
    val truncated: Boolean get() = scannedPages < pageCount
}

internal fun scanPdfDocument(
    pageCount: Int,
    nowMillis: () -> Long,
    hasMatch: (Int) -> Boolean
): PdfDocumentHits {
    validatePdfPreviewPageCount(pageCount)
    val started = nowMillis()
    val pages = ArrayList<Int>()
    var scanned = 0
    while (scanned < pageCount && pages.size < MAX_DOCUMENT_HITS && nowMillis() - started < MAX_DOCUMENT_SCAN_MILLIS) {
        if (hasMatch(scanned)) pages.add(scanned)
        scanned++
    }
    return PdfDocumentHits(pages, scanned, pageCount)
}

internal const val MAX_DOCUMENT_HITS = 50
internal const val MAX_DOCUMENT_SCAN_MILLIS = 7_500L
