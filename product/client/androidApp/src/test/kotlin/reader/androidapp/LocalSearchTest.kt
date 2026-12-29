package reader.androidapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSearchTest {
    @Test fun findsCaseInsensitiveHitsAtOriginalOrdinals() {
        val blocks = listOf(SearchBlock(7, "Alpha\nBeta"), SearchBlock(12, "alpha again"))
        assertEquals(listOf(7, 12), LocalSearch.find(blocks, "ALPHA").map { it.ordinal })
        assertEquals("Alpha Beta", LocalSearch.find(blocks, "alpha").first().excerpt)
    }

    @Test fun rejectsBlankQueriesAndLimitsResults() {
        val blocks = (0..10).map { SearchBlock(it, "match") }
        assertTrue(LocalSearch.find(blocks, "   ").isEmpty())
        assertEquals(2, LocalSearch.find(blocks, "match", 2).size)
    }
}
