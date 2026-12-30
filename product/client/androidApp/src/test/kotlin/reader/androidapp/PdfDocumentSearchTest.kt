package reader.androidapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfDocumentSearchTest {
    @Test fun scansAllPagesAndKeepsOrderedHits() {
        val hits = scanPdfDocument(4, { 0L }) { it == 0 || it == 3 }
        assertEquals(listOf(0, 3), hits.pages)
        assertEquals(4, hits.scannedPages)
        assertFalse(hits.truncated)
    }

    @Test fun stopsAtDeadlineWithoutClaimingUnscannedPages() {
        var elapsed = 0L
        val hits = scanPdfDocument(8, { elapsed }) { index ->
            elapsed += MAX_DOCUMENT_SCAN_MILLIS / 2
            index == 0
        }
        assertEquals(listOf(0), hits.pages)
        assertEquals(2, hits.scannedPages)
        assertTrue(hits.truncated)
    }

    @Test fun capsHitPagesAndRejectsExcessPages() {
        val hits = scanPdfDocument(PdfPagePreview.MAX_PAGES, { 0L }) { true }
        assertEquals(MAX_DOCUMENT_HITS, hits.pages.size)
        assertEquals(MAX_DOCUMENT_HITS, hits.scannedPages)
        assertTrue(hits.truncated)
        assertTrue(runCatching { scanPdfDocument(PdfPagePreview.MAX_PAGES + 1, { 0L }) { false } }.isFailure)
    }
}
