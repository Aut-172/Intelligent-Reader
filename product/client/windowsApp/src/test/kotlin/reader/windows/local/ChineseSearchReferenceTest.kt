package reader.windows.local

import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import reader.testfixtures.ChineseSearchCorpus

class ChineseSearchReferenceTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private val root: Path get() = temporaryFolder.root.toPath()

    @Test fun importedChineseReferenceCorpusMatchesDefaultFtsSearch() {
        val library = LocalLibrary(root.resolve("reader.db"))
        val documentIds = ChineseSearchCorpus.documents.mapValues { (name, paragraphs) ->
            library.import(root.resolve("$name.txt").apply {
                writeText(paragraphs.joinToString("\n\n"))
            }).id
        }
        repeat(documentIds.size) {
            assertTrue(library.processNext(), "Expected a parse task for each reference document")
        }
        assertFalse(library.processNext(), "Unexpected additional parse task")

        ChineseSearchCorpus.documents.forEach { (name, paragraphs) ->
            val blocks = library.blocks(documentIds.getValue(name))
            assertEquals(paragraphs.mapIndexed { ordinal, text -> ordinal to text },
                blocks.map { it.ordinal to it.text }, "Parsed blocks for $name")
        }

        val namesById = documentIds.entries.associate { (name, id) -> id to name }
        ChineseSearchCorpus.queries.forEach { query ->
            val actual = library.search(query.needle).map { hit ->
                val name = namesById[hit.documentId]
                    ?: error("Unknown document ID ${hit.documentId} for ${query.label} (${query.needle})")
                name to hit.block.ordinal
            }.toSet()
            val order = compareBy<Pair<String, Int>>({ it.first }, { it.second })
            val missing = (query.expected - actual).sortedWith(order)
            val unexpected = (actual - query.expected).sortedWith(order)
            assertEquals(query.expected, actual,
                "${query.label} (${query.needle}): missing=$missing, unexpected=$unexpected")
        }
    }
}
