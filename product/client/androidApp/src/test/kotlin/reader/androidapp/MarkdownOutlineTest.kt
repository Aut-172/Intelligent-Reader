package reader.androidapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import reader.core.TextBlock
import reader.core.TextParser

class MarkdownOutlineTest {
    @Test fun listsOnlyHeadingTransitionsNotRepeatedBlockPaths() {
        val markdown = "# Top\nintro\n\nmore text\n\n## Child\nchild body\n\n# Top\nagain\n\n# Other\nend"
        val blocks = TextParser.parse(markdown, true)

        assertEquals(listOf("Top", "Top / Child", "Top", "Other"), markdownOutline(blocks, true).map { it.heading })
        assertEquals(listOf(0, 2, 3, 4), markdownOutline(blocks, true).map { it.ordinal })
    }

    @Test fun doesNotTreatFencedOrFragmentMarkersAsHeadings() {
        val blocks = TextParser.parse("# Top\n\n```\n# not a heading\n```\n\nbody\n\n## Child", true)
        assertEquals(listOf("Top", "Top / Child"), markdownOutline(blocks, true).map { it.heading })
        assertEquals(listOf(0, 3), markdownOutline(blocks, true).map { it.ordinal })
    }

    @Test fun handlesEmptyPlainTextAndLimitsEntries() {
        assertTrue(markdownOutline(emptyList(), true).isEmpty())
        assertTrue(markdownOutline(listOf(TextBlock(0, null, "body")), true).isEmpty())
        assertTrue(markdownOutline(TextParser.parse("# Title", true), false).isEmpty())
        val blocks = (0..50).map { TextBlock(it * 2, "Heading $it", "# Heading $it") }
        val entries = markdownOutline(blocks, true)
        assertEquals(31, entries.size)
        assertEquals(60, entries.last().ordinal)
        assertEquals(30, restoreBlockIndex(blocks, entries.last().ordinal))
    }
}
