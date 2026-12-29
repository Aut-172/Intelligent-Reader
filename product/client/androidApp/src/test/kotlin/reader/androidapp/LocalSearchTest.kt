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

    @Test fun excerptKeepsSupplementaryCharactersAtBothBoundaries() {
        val left = "🗂${"前".repeat(35)}"
        val right = "${"后".repeat(63)}📖"
        val block = SearchBlock(8, "序${left}证据${right}尾")

        assertEquals(listOf(SearchHit(8, "${left}证据$right", 38, 2)), LocalSearch.find(listOf(block), "证据"))
    }
}
