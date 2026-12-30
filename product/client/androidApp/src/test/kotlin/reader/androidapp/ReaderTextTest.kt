package reader.androidapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderTextTest {
    @Test fun markdownStylesVisibleTextAndMapsSearchOffsets() {
        val source = "# Heading\nA **bold** and *soft* [link](https://example.com)"
        val rendered = renderReaderText(source, true)
        assertEquals("Heading\nA bold and soft link", rendered.body)
        assertTrue(rendered.spans.any { it.style == ReaderStyle.HEADING && rendered.body.substring(it.start, it.end) == "Heading" })
        assertTrue(rendered.spans.any { it.style == ReaderStyle.BOLD && rendered.body.substring(it.start, it.end) == "bold" })
        val hit = rendered.sourceRange(source.indexOf("bold"), source.indexOf("bold") + 4)!!
        assertEquals("bold", rendered.body.substring(hit.first, hit.last + 1))
    }

    @Test fun plainTextRetainsOriginalOffsets() {
        val rendered = renderReaderText("a **b**", false)
        assertEquals("a **b**", rendered.body)
        assertEquals(2..4, rendered.sourceRange(2, 5))
    }

    @Test fun listsQuotesAndCodeFencesKeepReadableContent() {
        val rendered = renderReaderText("- item\n> quote\n```\ncode **literal**\n```", true)
        assertEquals("• item\nquote\n\ncode **literal**\n", rendered.body)
        assertTrue(rendered.spans.any { it.style == ReaderStyle.LIST })
        assertTrue(rendered.spans.any { it.style == ReaderStyle.QUOTE })
        assertTrue(rendered.spans.any { it.style == ReaderStyle.CODE && rendered.body.substring(it.start, it.end) == "code **literal**" })
    }

    @Test fun exactAnchorRejectsChangedTextAndInvalidSelection() {
        val anchor = ExcerptAnchor("version", 2, 3, "selected")
        assertEquals(3..10, anchor.range("version", 2, "abcselected xyz"))
        assertNull(anchor.range("other", 2, "abcselected xyz"))
        assertNull(anchor.range("version", 2, "abcchanged xyz"))
        assertEquals("selected", selectedExcerpt("abcselected xyz", 3, 11))
        assertNull(selectedExcerpt("abc", 1, 1))
    }
}
