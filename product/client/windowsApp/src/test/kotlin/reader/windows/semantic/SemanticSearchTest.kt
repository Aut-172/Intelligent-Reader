package reader.windows.semantic

import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import reader.windows.local.LocalLibrary

class SemanticSearchTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private val root: Path get() = temporaryFolder.root.toPath()

    @Test fun pretrainedParaphraseSearchAcrossDocumentsAndRefresh() {
        val configuredModel = System.getenv("READER_SEMANTIC_TEST_MODEL")
        assumeTrue("Set READER_SEMANTIC_TEST_MODEL to test with pinned E5 assets", !configuredModel.isNullOrBlank())
        val modelDir = Path.of(requireNotNull(configuredModel))
        val libraryDb = root.resolve("reader.db")
        val library = LocalLibrary(libraryDb)
        val battery = library.import(root.resolve("battery.md").apply {
            writeText("# 供电记录\n\n降低传感节点的测量频率，减少电池消耗，运行时长从三天增加到八天。")
        })
        val thermal = library.import(root.resolve("thermal.md").apply {
            writeText("# 低温复盘\n\n保温盒减少设备低温冷启动失败。")
        })
        assertTrue(library.processNext())
        assertTrue(library.processNext())
        SemanticSearch.open(libraryDb, modelDir, root.resolve("semantic.db")).use { search ->
            val query = "怎样让传感节点更久不用换电池"
            assertTrue(search.indexCurrent(battery.id) > 0)
            assertEquals(listOf(battery.id), search.search(query).map { it.documentId }.distinct())
            assertTrue(search.indexCurrent(thermal.id) > 0)
            assertEquals(0, search.indexCurrent())
            val hits = search.search(query)
            assertEquals(battery.id, hits.first().documentId)
            assertTrue(hits.any { it.documentId == thermal.id })
            assertEquals(listOf(battery.id), search.search(query, battery.id).map { it.documentId }.distinct())
            root.resolve("battery.md").writeText("# 新版本\n\n实验结束，移除旧版节电说明。")
            val updated = library.import(root.resolve("battery.md"), battery.id, battery.version)
            assertTrue(search.search(query).none { it.documentId == updated.id })
            assertTrue(library.processNext())
            assertTrue(search.indexCurrent(updated.id) > 0)
            assertTrue(search.search(query).any { it.documentId == thermal.id })
            assertTrue(search.search(query).any { it.documentId == updated.id && it.version == updated.version })
        }
    }
}
