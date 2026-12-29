package reader.windows.local

import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class LocalVectorIndexTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private val root: Path get() = temporaryFolder.root.toPath()

    @Test fun exactCosineOrdersCandidatesAndBreaksTiesByAnchor() {
        val index = LocalVectorIndex(2, { doubleArrayOf(3.0, 0.0) })
        val second = RetrievalAnchor("b", "v", 0)
        val first = RetrievalAnchor("a", "v", 1)
        val earlier = first.copy(ordinal = 0)
        val newer = first.copy(version = "w")
        index.put(second, doubleArrayOf(2.0, 0.0))
        index.put(first, doubleArrayOf(1.0, 0.0))
        index.put(earlier, doubleArrayOf(1.0, 0.0))
        index.put(newer, doubleArrayOf(1.0, 0.0))
        index.put(RetrievalAnchor("c", "v", 0), doubleArrayOf(1.0, 1.0))
        index.put(RetrievalAnchor("d", "v", 0), doubleArrayOf(-1.0, 0.0))
        repeat(3) {
            assertEquals(listOf(earlier, first, newer, second), index.search("q", null, 4))
            assertEquals(listOf(second), index.search("q", "b", 100))
            assertTrue(index.search("q", "missing", 100).isEmpty())
        }
    }

    @Test fun copiesEmbeddingsReplacesEntriesAndReclaimsCapacity() {
        val query = doubleArrayOf(1.0, 0.0)
        val index = LocalVectorIndex(2, { query }, maxEntries = 1)
        val first = RetrievalAnchor("a", "v", 0)
        val second = RetrievalAnchor("b", "v", 0)
        val supplied = doubleArrayOf(1.0, 0.0)
        index.put(first, supplied)
        supplied[0] = -1.0
        query[0] = 0.0
        query[1] = 1.0
        assertEquals(listOf(first), index.search("q", null, 1))
        assertFailsWith<IllegalArgumentException> { index.put(second, doubleArrayOf(0.0, 1.0)) }
        index.put(first, doubleArrayOf(0.0, 1.0))
        assertEquals(listOf(first), index.search("q", null, 1))
        assertTrue(index.remove(first))
        assertFalse(index.remove(first))
        index.put(second, doubleArrayOf(1.0, 0.0))
        assertEquals(listOf(second), index.search("q", null, 1))
    }

    @Test fun changingSuppliedArrayCannotReverseRanking() {
        val index = LocalVectorIndex(2, { doubleArrayOf(1.0, 0.0) })
        val positive = RetrievalAnchor("positive", "v", 0)
        val negative = RetrievalAnchor("negative", "v", 0)
        val supplied = doubleArrayOf(1.0, 0.0)
        index.put(positive, supplied)
        index.put(negative, doubleArrayOf(-1.0, 0.0))
        assertEquals(listOf(positive, negative), index.search("q", null, 2))
        supplied[0] = -1.0
        assertEquals(listOf(positive, negative), index.search("q", null, 2))
    }

    @Test fun rejectsInvalidBoundsDimensionsValuesNormsAnchorsAndSearch() {
        assertFailsWith<IllegalArgumentException> { LocalVectorIndex(0, { doubleArrayOf(1.0) }) }
        assertFailsWith<IllegalArgumentException> { LocalVectorIndex(2049, { doubleArrayOf(1.0) }) }
        assertFailsWith<IllegalArgumentException> { LocalVectorIndex(1, { doubleArrayOf(1.0) }, 0) }
        assertFailsWith<IllegalArgumentException> { LocalVectorIndex(1, { doubleArrayOf(1.0) }, 4097) }
        val anchor = RetrievalAnchor("doc", "version", 0)
        val index = LocalVectorIndex(2, { doubleArrayOf(1.0, 0.0) })
        for (vector in listOf(doubleArrayOf(1.0), doubleArrayOf(1.0, 2.0, 3.0),
            doubleArrayOf(Double.NaN, 1.0), doubleArrayOf(Double.POSITIVE_INFINITY, 1.0),
            doubleArrayOf(0.0, 0.0))) {
            assertFailsWith<IllegalArgumentException> { index.put(anchor, vector) }
        }
        for (invalid in listOf(anchor.copy(documentId = ""), anchor.copy(version = " "),
            anchor.copy(ordinal = -1), anchor.copy(documentId = "a".repeat(257)))) {
            assertFailsWith<IllegalArgumentException> { index.put(invalid, doubleArrayOf(1.0, 0.0)) }
        }
        assertFailsWith<IllegalArgumentException> { index.search("q", null, 0) }
        assertFailsWith<IllegalArgumentException> { index.search("q", null, 101) }
        assertFailsWith<IllegalArgumentException> { index.search("q", "", 1) }
        assertFailsWith<IllegalArgumentException> { index.search("q", "x".repeat(257), 1) }
        assertFailsWith<IllegalArgumentException> { index.search("q".repeat(257), null, 1) }
        for (query in listOf(doubleArrayOf(1.0), doubleArrayOf(1.0, 0.0, 0.0),
            doubleArrayOf(Double.NaN, 1.0), doubleArrayOf(Double.NEGATIVE_INFINITY, 1.0),
            doubleArrayOf(0.0, 0.0))) {
            assertFailsWith<IllegalArgumentException> { LocalVectorIndex(2, { query }).search("q", null, 1) }
        }
    }

    @Test fun finiteExtremeMagnitudesRemainComparable() {
        val index = LocalVectorIndex(2, { doubleArrayOf(1e-300, 0.0) })
        val matched = RetrievalAnchor("matched", "v", 0)
        index.put(matched, doubleArrayOf(1e300, 0.0))
        index.put(RetrievalAnchor("other", "v", 0), doubleArrayOf(0.0, 1e-300))
        assertEquals(matched, index.search("q", null, 1).single())
    }

    @Test fun injectedCandidatesStillRequireCurrentLocalBlocks() {
        val library = LocalLibrary(root.resolve("reader.db"))
        val document = library.import(root.resolve("sample.txt").apply { writeText("local source") })
        assertTrue(library.processNext())
        val index = LocalVectorIndex(2, { doubleArrayOf(1.0, 0.0) })
        val current = RetrievalAnchor(document.id, document.version, 0)
        index.put(current, doubleArrayOf(1.0, 0.0))
        index.put(current.copy(version = "old"), doubleArrayOf(1.0, 0.0))
        index.put(current.copy(ordinal = 99), doubleArrayOf(1.0, 0.0))
        val retrieval = HybridRetrieval(library, index)
        assertEquals(listOf(0), retrieval.search("not in text", document.id).map { it.block.ordinal })
        root.resolve("sample.txt").writeText("new source")
        library.import(root.resolve("sample.txt"), document.id)
        assertTrue(retrieval.search("not in text", document.id).isEmpty())
    }
}
