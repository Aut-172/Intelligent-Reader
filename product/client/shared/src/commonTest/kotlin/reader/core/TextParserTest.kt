package reader.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TextParserTest {
    @Test fun maintainsHeadingPathAndFencedCode() {
        val blocks = TextParser.parse("# Top\r\nintro\n\n## Child\n```\n# literal\n```\n\n# Next\nlast", true)
        assertEquals(listOf("Top", "Top / Child", "Next"), blocks.map { it.heading })
        assertEquals(listOf(0, 1, 2), blocks.map { it.ordinal })
        assertEquals("## Child\n```\n# literal\n```", blocks[1].text)
    }

    @Test fun handlesPlainTextAndDoesNotSplitSurrogates() {
        val raw = "#".repeat(1999) + "😀tail"
        val blocks = TextParser.parse(raw, false)
        assertNull(blocks[0].heading)
        assertEquals("😀tail", blocks[1].text)
        assertEquals(raw, blocks.joinToString("") { it.text })
        assertEquals(emptyList(), TextParser.parse("\uFEFF\n\t ", true))
    }
}
