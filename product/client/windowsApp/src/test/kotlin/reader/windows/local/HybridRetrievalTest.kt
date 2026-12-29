package reader.windows.local

import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class HybridRetrievalTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private val root: Path get() = temporaryFolder.root.toPath()

    @Test fun unavailableVectorPreservesFullTextAndValidation() {
        val library = LocalLibrary(root.resolve("reader.db"))
        val document = library.import(root.resolve("sample.txt").apply { writeText("中文搜索\n\nAnother 中文搜索") })
        assertTrue(library.processNext())
        val retrieval = HybridRetrieval(library)
        assertEquals(library.search("中文搜索"), retrieval.search("中文搜索"))
        assertEquals(library.search("中文搜索", document.id, 1), retrieval.search("中文搜索", document.id, 1))
        assertEquals(library.search("中文搜索"), HybridRetrieval(library, VectorCandidates { _, _, _ -> emptyList() }).search("中文搜索"))
        assertTrue(retrieval.search("中文搜索", "missing").isEmpty())
        assertFailsWith<IllegalArgumentException> { retrieval.search("中文搜索", limit = 0) }
        assertFailsWith<IllegalStateException> {
            HybridRetrieval(library, VectorCandidates { _, _, _ -> error("VECTOR_PROVIDER_FAILED") }).search("中文搜索")
        }
    }

    @Test fun fusesRankedCandidatesAndRejectsStaleOrOutOfScopeAnchors() {
        val library = LocalLibrary(root.resolve("reader.db"))
        val document = library.import(root.resolve("sample.txt").apply {
            writeText("target first\n\ntarget second\n\nother third")
        })
        val outsider = library.import(root.resolve("outside.txt").apply { writeText("outside") })
        assertTrue(library.processNext())
        assertTrue(library.processNext())
        val lexical = library.search("target", document.id)
        assertEquals(2, lexical.size)
        val first = RetrievalAnchor(document.id, document.version, lexical[0].block.ordinal)
        val second = RetrievalAnchor(document.id, document.version, lexical[1].block.ordinal)
        val third = RetrievalAnchor(document.id, document.version, library.blocks(document.id).last().ordinal)
        val provided = listOf(
            RetrievalAnchor(outsider.id, outsider.version, 0),
            RetrievalAnchor(document.id, "stale", third.ordinal),
            second, third, second, first
        )
        val retrieval = HybridRetrieval(library, VectorCandidates { _, scope, _ ->
            assertEquals(document.id, scope)
            provided
        })
        val expected = listOf(lexical[1].block.ordinal, lexical[0].block.ordinal, third.ordinal)
        repeat(3) {
            assertEquals(expected, retrieval.search("target", document.id).map { it.block.ordinal })
            assertEquals(expected.take(2), retrieval.search("target", document.id, 2).map { it.block.ordinal })
        }

        root.resolve("sample.txt").writeText("replacement")
        library.import(root.resolve("sample.txt"), document.id)
        assertTrue(retrieval.search("target", document.id).isEmpty())
    }

    @Test fun capsUntrustedVectorCandidatesBeforeValidatingAnchors() {
        val library = LocalLibrary(root.resolve("reader.db"))
        val document = library.import(root.resolve("sample.txt").apply { writeText("unique text") })
        assertTrue(library.processNext())
        val anchor = RetrievalAnchor(document.id, document.version, 0)
        val retrieval = HybridRetrieval(library, VectorCandidates { _, _, _ ->
            List(100) { anchor.copy(ordinal = it + 1) } + anchor
        })
        assertTrue(retrieval.search("absent").isEmpty())
    }
}
