package reader.androidapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import reader.testfixtures.ChineseSearchCorpus

class ChineseSearchReferenceTest {
    @Test fun searchesReferenceCorpusAtOriginalBlockOffsets() {
        assertTrue("Reference corpus must contain documents", ChineseSearchCorpus.documents.isNotEmpty())
        assertTrue("Reference corpus must contain queries", ChineseSearchCorpus.queries.isNotEmpty())

        ChineseSearchCorpus.queries.forEach { query ->
            val actual = mutableListOf<Pair<String, Int>>()
            ChineseSearchCorpus.documents.forEach { (documentId, texts) ->
                val blocks = texts.mapIndexed { ordinal, text -> SearchBlock(ordinal, text) }
                LocalSearch.find(blocks, query.needle, limit = blocks.size).forEach { hit ->
                    val context = "${query.label} ($documentId, block ${hit.ordinal})"
                    assertTrue("$context: ordinal outside source blocks", hit.ordinal in texts.indices)
                    val source = texts[hit.ordinal]
                    assertTrue("$context: negative UTF-16 offset ${hit.offset}", hit.offset >= 0)
                    assertEquals("$context: incorrect UTF-16 match length", query.needle.length, hit.length)
                    assertTrue(
                        "$context: match extends beyond source block (offset ${hit.offset}, length ${hit.length})",
                        hit.offset <= source.length - hit.length,
                    )
                    assertTrue(
                        "$context: original text at UTF-16 offset ${hit.offset} does not match '${query.needle}'",
                        source.substring(hit.offset, hit.offset + hit.length).equals(query.needle, ignoreCase = true),
                    )
                    actual += documentId to hit.ordinal
                }
            }
            assertEquals("${query.label}: duplicate document/block hits", actual.size, actual.toSet().size)
            assertEquals("${query.label}: document/block matches for '${query.needle}'", query.expected, actual.toSet())
        }
    }
}
