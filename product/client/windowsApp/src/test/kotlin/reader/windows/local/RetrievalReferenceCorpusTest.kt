package reader.windows.local

import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class RetrievalReferenceCorpusTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private val root: Path get() = temporaryFolder.root.toPath()

    @Test fun chineseUnicodeQueriesMatchOnlyLabeledCurrentBlocks() {
        val library = LocalLibrary(root.resolve("reader.db"))
        val guide = library.import(root.resolve("guide.txt").apply {
            writeText("离线检索保留本地原文。\n\nRAG 引用核验使用中文证据。")
        })
        val glossary = library.import(root.resolve("glossary.txt").apply {
            writeText("Café 摘录使用 UTF-8 编码。")
        })
        val distractor = library.import(root.resolve("distractor.txt").apply {
            writeText("离线检索是此处的干扰样本。")
        })
        repeat(3) { assertTrue(library.processNext()) }

        val retrieval = HybridRetrieval(library)
        assertEquals(
            setOf(guide.id to 0, distractor.id to 0),
            retrieval.search("离线检索").map { it.documentId to it.block.ordinal }.toSet()
        )
        assertEquals(listOf(0), retrieval.search("“离线检索”", guide.id).map { it.block.ordinal })
        assertEquals(listOf(1), retrieval.search("RAG 引用", guide.id).map { it.block.ordinal })
        assertEquals(listOf(glossary.id), retrieval.search("Café").map { it.documentId })
        assertTrue(retrieval.search("🔒").isEmpty())
        assertTrue(retrieval.search("离线检索", glossary.id).isEmpty())
    }

    @Test fun syntheticParaphraseCandidatesRespectCorpusScopeAndVersion() {
        val library = LocalLibrary(root.resolve("reader.db"))
        val relevant = library.import(root.resolve("relevant.txt").apply {
            writeText("离线检索保留本地原文。")
        })
        val unrelated = library.import(root.resolve("unrelated.txt").apply {
            writeText("云端生成只接收授权摘录。")
        })
        repeat(2) { assertTrue(library.processNext()) }
        val paraphrase = "无需联网阅读"
        assertTrue(library.search(paraphrase).isEmpty())

        val retrieval = HybridRetrieval(library, VectorCandidates { query, _, _ ->
            if (query != paraphrase) emptyList() else listOf(
                RetrievalAnchor(relevant.id, "obsolete-version", 0),
                RetrievalAnchor(relevant.id, relevant.version, 9),
                RetrievalAnchor(relevant.id, relevant.version, 0),
                RetrievalAnchor(unrelated.id, unrelated.version, 0)
            )
        })
        assertEquals(listOf(relevant.id to 0, unrelated.id to 0),
            retrieval.search(paraphrase).map { it.documentId to it.block.ordinal })
        assertEquals(listOf(relevant.id), retrieval.search(paraphrase, relevant.id).map { it.documentId })
        assertEquals(listOf(unrelated.id), retrieval.search(paraphrase, unrelated.id).map { it.documentId })

        root.resolve("relevant.txt").writeText("新的文档版本。")
        library.import(root.resolve("relevant.txt"), relevant.id)
        assertEquals(listOf(unrelated.id), retrieval.search(paraphrase).map { it.documentId })
    }
}
