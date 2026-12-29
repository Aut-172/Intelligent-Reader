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
}
