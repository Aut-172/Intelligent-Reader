package reader.androidapp

import org.junit.Assert.assertEquals
import org.junit.Test

class PdfReadingPageTest {
    @Test fun invalidRestoredPagesStartAtFirst() {
        assertEquals(0, restoredPdfPage(-1, 3))
        assertEquals(0, restoredPdfPage(PdfPagePreview.MAX_PAGES, 3))
        assertEquals(0, restoredPdfPage(Int.MAX_VALUE, 3))
        assertEquals(3, restoredPdfPage(null, 3))
    }

    @Test fun savedInstanceStateWinsOverPersistedPage() {
        assertEquals(0, restoredPdfPage(0, 3))
        assertEquals(1, restoredPdfPage(1, 3))
    }

    @Test fun explicitPageUsesActualRenderedBounds() {
        assertEquals(0, pdfPageIndex("1", 2))
        assertEquals(1, pdfPageIndex(" 2 ", 2))
        assertEquals(null, pdfPageIndex("3", 2))
        assertEquals(null, pdfPageIndex("0", 2))
        assertEquals(null, pdfPageIndex("-1", 2))
        assertEquals(null, pdfPageIndex("abc", 2))
        assertEquals(null, pdfPageIndex("2147483648", 2))
        assertEquals(null, pdfPageIndex("1", 0))
    }
}
