package reader.windows.local

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class SyntheticVectorAcceptanceTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private val database: Path get() = temporaryFolder.root.toPath().resolve("synthetic-vectors.db")

    private val local = RetrievalAnchor("01-本地指南", "v1", 0)
    private val citation = RetrievalAnchor("01-本地指南", "v1", 1)
    private val sync = RetrievalAnchor("02-同步手册", "v1", 0)
    private val annotation = RetrievalAnchor("03-批注手册", "v1", 0)
    private val distractor = RetrievalAnchor("04-干扰文档", "v1", 0)

    private val corpus get() = listOf(
        local to doubleArrayOf(1.0, 0.0, 0.0),
        citation to doubleArrayOf(0.9, 0.3, 0.0),
        sync to doubleArrayOf(0.0, 1.0, 0.0),
        annotation to doubleArrayOf(0.2, 0.0, 0.8),
        distractor to doubleArrayOf(0.0, 0.0, 1.0)
    )

    private data class LabeledQuery(
        val text: String,
        val relevant: Set<RetrievalAnchor>,
        val expectedTopThree: List<RetrievalAnchor>
    )

    private val cases get() = listOf(
        LabeledQuery("不联网也能查原文吗", setOf(local, citation), listOf(local, citation, annotation)),
        LabeledQuery("进度如何跨设备同步", setOf(sync), listOf(sync, citation, local)),
        LabeledQuery("怎样保留批注", setOf(annotation), listOf(distractor, annotation, local))
    )

    private fun syntheticQueryEmbedding(query: String) = when (query) {
        "不联网也能查原文吗" -> doubleArrayOf(1.0, 0.0, 0.0)
        "进度如何跨设备同步" -> doubleArrayOf(0.0, 1.0, 0.0)
        "怎样保留批注" -> doubleArrayOf(0.0, 0.0, 1.0)
        else -> error("Unknown synthetic query: $query")
    }

    @Test fun labeledChineseRankingAndSqliteReopenHaveIdenticalAcceptanceMetrics() {
        val memory = LocalVectorIndex(3, ::syntheticQueryEmbedding, corpus.size)
        val persisted = PersistedVectorIndex(database, "synthetic-fixture-v1", 3,
            ::syntheticQueryEmbedding, corpus.size)
        corpus.forEach { (anchor, vector) -> memory.put(anchor, vector) }
        corpus.asReversed().forEach { (anchor, vector) -> persisted.put(anchor, vector) }
        val reopened = PersistedVectorIndex(database, "synthetic-fixture-v1", 3,
            ::syntheticQueryEmbedding, corpus.size)

        for (index in listOf<VectorCandidates>(memory, persisted, reopened)) {
            val ranked = cases.map { labeled ->
                index.search(labeled.text, null, 3).also {
                    assertEquals(labeled.expectedTopThree, it, labeled.text)
                }
            }
            val recallAtOne = cases.indices.map { position ->
                ranked[position].take(1).count { it in cases[position].relevant }.toDouble() /
                    cases[position].relevant.size
            }.average()
            val recallAtThree = cases.indices.map { position ->
                ranked[position].count { it in cases[position].relevant }.toDouble() /
                    cases[position].relevant.size
            }.average()
            val reciprocalRank = cases.indices.map { position ->
                val rank = ranked[position].indexOfFirst { it in cases[position].relevant }
                if (rank < 0) 0.0 else 1.0 / (rank + 1)
            }.average()
            assertEquals(0.5, recallAtOne)
            assertEquals(1.0, recallAtThree)
            assertEquals(5.0 / 6.0, reciprocalRank)
            assertEquals(listOf(local, citation),
                index.search(cases.first().text, local.documentId, 3))
            assertEquals(listOf(sync), index.search(cases[1].text, sync.documentId, 1))
            assertTrue(index.search(cases.first().text, "不存在的文档", 3).isEmpty())
        }
    }
}
