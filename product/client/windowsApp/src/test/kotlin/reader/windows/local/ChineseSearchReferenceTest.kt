package reader.windows.local

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import reader.testfixtures.ChineseSearchCorpus
import reader.testfixtures.ChineseSearchMeasurement

class ChineseSearchReferenceTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private val root: Path get() = temporaryFolder.root.toPath()

    @Test fun measuresReferenceCorpusResourcesWhenOptedIn() {
        val measurement = ChineseSearchMeasurement.enabled() ?: return
        val sources = ChineseSearchCorpus.documents.map { (name, paragraphs) ->
            root.resolve("$name.txt").apply { writeText(paragraphs.joinToString("\n\n")) }
        }
        println(
            "CHINESE_SEARCH_MEASURE side=windows corpus_documents=${sources.size} " +
                "corpus_blocks=${ChineseSearchCorpus.documents.values.sumOf { it.size }} " +
                "queries=${ChineseSearchCorpus.queries.size} " +
                "index_scope=fresh_SQLite_DB_import_txt_parse_and_FTS5_index_per_run_sources_precreated " +
                "query_scope=LocalLibrary.search_all_documents_default_limit_30 " +
                "heap_scope=JVM_used_heap_snapshots_no_GC_not_peak"
        )
        val databases = (0 until measurement.warmups + measurement.samples).map { run ->
            root.resolve("index-$run").createDirectories().resolve("reader.db")
        }.iterator()
        lateinit var library: LocalLibrary
        measurement.run("windows", "index") {
            library = LocalLibrary(databases.next())
            sources.forEach { library.import(it) }
            repeat(sources.size) { assertTrue(library.processNext()) }
            sources.size
        }
        ChineseSearchCorpus.queries.forEachIndexed { index, query ->
            println("CHINESE_SEARCH_MEASURE side=windows query_index=$index query_label=${query.label}")
            val countTotal = measurement.run("windows", "query_$index") {
                library.search(query.needle).size
            }
            assertEquals(query.expected.size.toLong() * measurement.samples, countTotal, query.label)
        }
    }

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
