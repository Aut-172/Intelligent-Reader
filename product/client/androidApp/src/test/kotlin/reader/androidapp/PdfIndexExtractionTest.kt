package reader.androidapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfIndexExtractionTest {
    @Test fun extractsMultiplePartsWithoutTruncating() {
        val result = boundedPdfIndexText(sequenceOf("first", "second")) { 0L }
        assertEquals("first\nsecond", result.text)
        assertFalse(result.truncated)
    }

    @Test fun capsCharactersWithoutSplittingSurrogatePairs() {
        val result = boundedPdfIndexText(sequenceOf("a".repeat(MAX_INDEX_PAGE_CHARS - 1) + "😀more")) { 0L }
        assertEquals("a".repeat(MAX_INDEX_PAGE_CHARS - 1), result.text)
        assertTrue(result.truncated)
        assertTrue(result.text.length <= MAX_INDEX_PAGE_CHARS)
    }

    @Test fun capsElapsedTime() {
        var elapsed = 0L
        val result = boundedPdfIndexText(sequenceOf("first", "second")) {
            elapsed.also { elapsed = MAX_INDEX_PAGE_MILLIS }
        }
        assertEquals("", result.text)
        assertTrue(result.truncated)
    }

    @Test fun validatesRequestedPageAndResponseBounds() {
        assertEquals(PdfIndexPage(1, 2, "hello", false), validatePdfIndexPage(1, 1, 2, "hello", false))
        listOf(
            { validatePdfIndexPage(1, 0, 2, "hello", false) },
            { validatePdfIndexPage(2, 2, 2, "hello", false) },
            { validatePdfIndexPage(0, 0, 0, "hello", false) },
            { validatePdfIndexPage(0, 0, PdfPagePreview.MAX_PAGES + 1, "hello", false) },
            { validatePdfIndexPage(0, 0, 1, "x".repeat(MAX_INDEX_PAGE_CHARS + 1), true) }
        ).forEach { assertTrue(runCatching(it).isFailure) }
    }
}
