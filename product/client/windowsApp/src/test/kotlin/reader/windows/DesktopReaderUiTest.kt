package reader.windows

import reader.windows.local.Block
import reader.windows.local.Document
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopReaderUiTest {
    @Test fun questionReusesSearchTermOnlyWhenItsOwnFieldIsBlank() {
        assertEquals("这段讲什么？", resolveChatQuestion(" 这段讲什么？ ", "别的搜索词"))
        assertEquals("本地证据", resolveChatQuestion("  ", " 本地证据 "))
        assertEquals("", resolveChatQuestion(" ", " "))
    }

    @Test fun semanticHitMarksTheBlockWithoutInventingAWordMatch() {
        val document = Document("doc", "书", "v1", "READY", null)
        val content = renderReaderContent(document, listOf(
            Block(1, null, "标题", "先读这一段。"),
            Block(2, null, "相关段落", "讨论树木和季节。")
        ), emptyList(), null)
        val paragraph = requireNotNull(content.blockBodyRange(2))
        assertEquals("讨论树木和季节。", content.text.substring(paragraph))
        assertNull(content.searchRange(2, "植物何时生长"))
        assertTrue(content.text.indexOf("[2]") < paragraph.first)
        assertNull(content.blockBodyRange(3))
    }
}
