package reader.windows

import reader.windows.local.Document
import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopReaderSelectionTest {
    private val documents = listOf(
        Document("alpha", "A", "v1", "READY", null),
        Document("beta", "B", "v2", "READY", null)
    )

    @Test fun selectsImportedDocumentEvenWhenAnotherDocumentWasOpen() {
        assertEquals(1, documentSelectionIndex(documents, "beta", "alpha"))
        assertEquals(0, documentSelectionIndex(documents, "alpha", "beta"))
    }

    @Test fun refreshKeepsSelectionAndFallsBackToFirstAvailableDocument() {
        assertEquals(1, documentSelectionIndex(documents, null, "beta"))
        assertEquals(0, documentSelectionIndex(documents, null, "missing"))
        assertEquals(0, documentSelectionIndex(emptyList(), null, "beta"))
    }
}
