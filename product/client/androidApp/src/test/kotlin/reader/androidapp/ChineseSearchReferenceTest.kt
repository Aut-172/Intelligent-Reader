package reader.androidapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import reader.testfixtures.ChineseSearchCorpus
import reader.testfixtures.ChineseSearchMeasurement

class ChineseSearchReferenceTest {
    @Test fun measuresReferenceCorpusResourcesWhenOptedIn() {
        val measurement = ChineseSearchMeasurement.enabled() ?: return
        val documents = ChineseSearchCorpus.documents
        println(
            "CHINESE_SEARCH_MEASURE side=android corpus_documents=${documents.size} " +
                "corpus_blocks=${documents.values.sumOf { it.size }} queries=${ChineseSearchCorpus.queries.size} " +
                "index_scope=construct_in_memory_SearchBlock_lists_no_persistent_index " +
                "query_scope=LocalSearch.find_per_document_all_blocks_limit_block_count " +
                "heap_scope=JVM_used_heap_snapshots_no_GC_not_peak"
        )
        var blocksByDocument = emptyMap<String, List<SearchBlock>>()
        measurement.run("android", "prepare_blocks") {
            blocksByDocument = documents.mapValues { (_, texts) ->
                texts.mapIndexed { ordinal, text -> SearchBlock(ordinal, text) }
            }
            blocksByDocument.values.sumOf { it.size }
        }
        ChineseSearchCorpus.queries.forEachIndexed { index, query ->
            println("CHINESE_SEARCH_MEASURE side=android query_index=$index query_label=${query.label}")
            val countTotal = measurement.run("android", "query_$index") {
                blocksByDocument.values.sumOf { blocks ->
                    LocalSearch.find(blocks, query.needle, limit = blocks.size).size
                }
            }
            assertEquals(query.label, query.expected.size.toLong() * measurement.samples, countTotal)
        }
    }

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
