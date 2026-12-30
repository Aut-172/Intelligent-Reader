package reader.androidapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextSelectionPreviewTest {
    @Test fun keepsShortParagraphAndHighlightsOriginalOffset() {
        val preview = textSelectionPreview("前文 命中 后文", SearchHit(3, "命中", 3, 2), 12)
        assertEquals("前文 命中 后文", preview.body)
        assertEquals(3, preview.highlightStart)
        assertEquals(5, preview.highlightEnd)
    }

    @Test fun revealsMatchBeyondTheTruncatedBeginning() {
        val text = "前".repeat(12_050) + "命中" + "后".repeat(500)
        val preview = textSelectionPreview(text, SearchHit(3, "命中", 12_050, 2), 12_000)
        assertEquals("命中", preview.body.substring(preview.highlightStart!!, preview.highlightEnd!!))
        assertTrue(preview.highlightStart!! <= 48)
        assertTrue(preview.body.contains("搜索命中附近片段"))
        assertTrue(preview.body.length < 500)
    }

    @Test fun keepsSupplementaryCharactersWholeAtSnippetBoundaries() {
        val text = "前".repeat(251) + "📖" + "中".repeat(47) + "证据" + "🗂" + "后".repeat(300)
        val hit = SearchHit(2, "证据", 300, 2)
        val preview = textSelectionPreview(text, hit, 120)
        assertTrue(preview.body.startsWith("📖"))
        assertEquals("证据", preview.body.substring(preview.highlightStart!!, preview.highlightEnd!!))
    }

    @Test fun ignoresInvalidOffsetsWithoutCreatingAHighlight() {
        val preview = textSelectionPreview("正文", SearchHit(1, "过期", 20, 2), 12)
        assertEquals("正文", preview.body)
        assertNull(preview.highlightStart)
        assertNull(preview.highlightEnd)
    }
}
