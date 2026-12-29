package reader.windows

import reader.windows.local.Block
import reader.windows.local.Document
import reader.windows.local.Note
import reader.windows.local.Position
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReaderContentTest {
    private val document = Document("doc", "Book", "v2", "READY", null)
    private val blocks = listOf(
        Block(3, 1, "First", "First paragraph"),
        Block(8, 2, "Second", "Second paragraph")
    )

    @Test fun savesOnlyTheBlockUnderTheCaretAndResumesAtItsHeader() {
        val rendered = renderReaderContent(document, blocks, listOf(Note("note", "v2", 3, "memo", false)), Position("v2", 8, false))
        assertNull(rendered.ordinalAt(0))
        assertEquals(3, rendered.ordinalAt(rendered.text.indexOf("[3]")))
        assertEquals(3, rendered.ordinalAt(rendered.text.indexOf("First paragraph") + 5))
        assertEquals(8, rendered.ordinalAt(rendered.text.indexOf("Second paragraph") + 5))
        assertNull(rendered.ordinalAt(rendered.text.indexOf("Notes")))
        assertEquals(rendered.text.indexOf("[8]"), rendered.resumeOffset(document.version))
    }

    @Test fun refusesToNavigateStaleOrMissingVersionedAnchors() {
        assertNull(renderReaderContent(document, blocks, emptyList(), Position("v1", 8, true)).resumeOffset(document.version))
        assertNull(renderReaderContent(document, blocks, emptyList(), Position("v1", 8, false)).resumeOffset(document.version))
        assertNull(renderReaderContent(document, blocks, emptyList(), Position("v2", 9, false)).resumeOffset(document.version))
    }

    @Test fun locatesSearchHitsWithoutASavedReadingPosition() {
        val rendered = renderReaderContent(document, blocks, emptyList(), null)
        assertEquals(rendered.text.indexOf("[8]"), rendered.offsetAt(8))
        assertNull(rendered.offsetAt(9))
        assertNull(rendered.resumeOffset(document.version))
    }
}
