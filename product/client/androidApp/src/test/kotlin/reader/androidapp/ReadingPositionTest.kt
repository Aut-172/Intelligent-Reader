package reader.androidapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import reader.core.TextBlock

class ReadingPositionTest {
    private val blocks = listOf(TextBlock(4, null, "first"), TextBlock(17, null, "second"))

    @Test fun resumesAtTheStoredOrdinalRatherThanUsingItAsAListIndex() {
        assertEquals(1, restoreBlockIndex(blocks, 17))
    }

    @Test fun fallsBackWhenNoReadingBlockMatches() {
        assertNull(restoreBlockIndex(blocks, null))
        assertNull(restoreBlockIndex(blocks, 6))
        assertNull(restoreBlockIndex(emptyList(), 17))
    }
}
