package reader.windows.local

import java.nio.file.Path
import java.sql.DriverManager
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class PersistedVectorIndexTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private val root: Path get() = temporaryFolder.root.toPath()
    private val path: Path get() = root.resolve("vectors.db")
    private val positive = RetrievalAnchor("document", "v1", 0)
    private val negative = RetrievalAnchor("other", "v1", 1)

    private fun open(model: String = "model-v1", dimension: Int = 2, capacity: Int = 2) =
        PersistedVectorIndex(path, model, dimension, { doubleArrayOf(1.0, 0.0) }, capacity)

    @Test fun reopensWithSameModelAndRejectsDifferentModelOrDimensionWithoutRewriting() {
        val first = open()
        val supplied = doubleArrayOf(1.0, 0.0)
        first.put(positive, supplied)
        first.put(negative, doubleArrayOf(-1.0, 0.0))
        supplied[0] = -1.0
        assertEquals(listOf(positive, negative), open().search("q", null, 2))
        assertEquals(listOf(positive), open().search("q", "document", 2))
        assertEquals("VECTOR_MODEL_MISMATCH", assertFailsWith<IllegalStateException> {
            open(model = "model-v2")
        }.message)
        assertEquals("VECTOR_MODEL_MISMATCH", assertFailsWith<IllegalStateException> {
            open(dimension = 3)
        }.message)
        assertEquals(listOf(positive, negative), open().search("q", null, 2))
    }

    @Test fun enforcesCapacityAndSupportsReplacementRemovalAndExplicitRebuild() {
        val index = open(capacity = 1)
        index.put(positive, doubleArrayOf(1.0, 0.0))
        assertFailsWith<IllegalArgumentException> { index.put(negative, doubleArrayOf(-1.0, 0.0)) }
        index.put(positive, doubleArrayOf(-1.0, 0.0))
        assertEquals(listOf(positive), open(capacity = 1).search("q", null, 1))
        assertFalse(index.remove(negative))
        assertTrue(index.remove(positive))
        index.put(negative, doubleArrayOf(0.0, 1.0))
        assertFailsWith<IllegalArgumentException> {
            index.rebuild(listOf(negative to doubleArrayOf(1.0, 0.0), positive to doubleArrayOf(1.0, 0.0)))
        }
        assertFailsWith<IllegalArgumentException> {
            index.rebuild(listOf(negative to doubleArrayOf(Double.NaN, 1.0)))
        }
        assertEquals(listOf(negative), open(capacity = 1).search("q", null, 1))
        index.rebuild(listOf(positive to doubleArrayOf(1.0, 0.0)))
        assertEquals(listOf(positive), open(capacity = 1).search("q", null, 1))
        index.rebuild(emptyList())
        assertTrue(open(capacity = 1).search("q", null, 1).isEmpty())
    }

    @Test fun failedRebuildRollsBackEvenAfterDeletingOldRows() {
        val index = open()
        index.put(positive, doubleArrayOf(1.0, 0.0))
        DriverManager.getConnection("jdbc:sqlite:$path").use { database ->
            database.createStatement().use { statement ->
                statement.execute("CREATE TRIGGER reject_vector BEFORE INSERT ON vector_entry BEGIN SELECT RAISE(ABORT, 'rejected'); END")
            }
        }
        assertFailsWith<IllegalStateException> {
            index.rebuild(listOf(negative to doubleArrayOf(-1.0, 0.0)))
        }
        assertEquals(listOf(positive), open().search("q", null, 2))
    }

    @Test fun corruptCheckpointFailsClosedAndDoesNotAutoRebuild() {
        val index = open()
        index.put(positive, doubleArrayOf(1.0, 0.0))
        DriverManager.getConnection("jdbc:sqlite:$path").use { database ->
            database.execute("UPDATE vector_entry SET embedding=? WHERE document_id=?", byteArrayOf(1, 2), positive.documentId)
        }
        assertEquals("VECTOR_INDEX_CORRUPT", assertFailsWith<IllegalStateException> { open() }.message)
        assertEquals("VECTOR_INDEX_CORRUPT", assertFailsWith<IllegalStateException> {
            index.search("q", null, 1)
        }.message)
        index.rebuild(listOf(negative to doubleArrayOf(-1.0, 0.0)))
        assertEquals(listOf(negative), open().search("q", null, 1))
        DriverManager.getConnection("jdbc:sqlite:$path").use { database ->
            database.execute("UPDATE vector_entry SET embedding=?", ByteArray(16) { 0 })
        }
        assertEquals("VECTOR_INDEX_CORRUPT", assertFailsWith<IllegalStateException> { open() }.message)
    }

    @Test fun wrongDatabaseAndInvalidBytesAreRejectedWithoutTouchingLibrary() {
        path.writeBytes(byteArrayOf(1, 2, 3, 4))
        assertEquals("VECTOR_INDEX_CORRUPT", assertFailsWith<IllegalStateException> { open() }.message)
        val libraryPath = root.resolve("reader.db")
        val library = LocalLibrary(libraryPath)
        val file = root.resolve("sample.txt").apply { writeText("The original document") }
        library.import(file)
        assertEquals("WRONG_VECTOR_DATABASE", assertFailsWith<IllegalStateException> {
            PersistedVectorIndex(libraryPath, "model-v1", 2, { doubleArrayOf(1.0, 0.0) })
        }.message)
        assertEquals(1, LocalLibrary(libraryPath).documents().size)
    }

    @Test fun hybridStillChecksCurrentLibraryVersionForPersistedCandidates() {
        val library = LocalLibrary(root.resolve("reader.db"))
        val source = root.resolve("sample.txt").apply { writeText("original content") }
        val document = library.import(source)
        assertTrue(library.processNext())
        val index = open()
        index.put(RetrievalAnchor(document.id, document.version, 0), doubleArrayOf(1.0, 0.0))
        val retrieval = HybridRetrieval(library, open())
        assertEquals(1, retrieval.search("not in text", document.id).size)
        source.writeText("new content")
        library.import(source, document.id)
        assertTrue(retrieval.search("not in text", document.id).isEmpty())
    }
}
