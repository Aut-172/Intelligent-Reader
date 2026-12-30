package reader.windows

import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import reader.windows.local.LocalLibrary
import reader.windows.local.TesseractOcr
import reader.windows.semantic.SemanticSearch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PackagedDemoAcceptanceTest {
    @get:Rule val folder = TemporaryFolder()

    private fun packageRoot(): Path {
        val configured = System.getenv("READER_DEMO_TEST_PACKAGE")
        assumeTrue("Set READER_DEMO_TEST_PACKAGE to the unpacked portable demo root", !configured.isNullOrBlank())
        val root = Path.of(requireNotNull(configured))
        assertTrue(root.isAbsolute && Files.isDirectory(root))
        return root
    }

    @Test fun searchesTheShippedMarkdownAcrossFilesUsingTheShippedModel() {
        val packageRoot = packageRoot()
        val samples = demoReadingSamples(packageRoot.resolve("windowsApp/IntelligentReaderDemo.exe").toString())
        assertEquals(listOf("reader-lab-battery.md", "reader-lab-thermal.md"), samples.map { it.fileName.toString() })
        val fixture = folder.root.toPath()
        val database = fixture.resolve("reader.db")
        val library = LocalLibrary(database)
        val (battery, thermal) = samples.map { library.import(it) }
        while (library.processNext()) Unit
        val question = "怎样让传感节点更久不用换电池"
        SemanticSearch.open(database, packageRoot.resolve("windowsApp/app/semantic-model"), fixture.resolve("semantic.db")).use { search ->
            assertTrue(search.indexCurrent(battery.id) > 0)
            assertEquals(listOf(battery.id), search.search(question).map { it.documentId }.distinct())
            assertTrue(search.indexCurrent() > 0)
            val hits = search.search(question)
            assertEquals(battery.id, hits.first().documentId)
            assertTrue(hits.any { it.documentId == thermal.id })
            assertEquals(listOf(battery.id), search.search(question, battery.id).map { it.documentId }.distinct())
        }
    }

    @Test fun recognizesTheShippedImageOnlyPdfWithoutModifyingIt() {
        val source = requireNotNull(demoScanSample(packageRoot().resolve("windowsApp/IntelligentReaderDemo.exe").toString()))
        val bytes = Files.readAllBytes(source)
        Loader.loadPDF(bytes).use { pdf ->
            assertEquals(1, pdf.numberOfPages)
            assertTrue(PDFTextStripper().getText(pdf).isBlank())
        }
        val engine = TesseractOcr.fromEnvironment()
        assertTrue(engine.available, "Configure trusted local Tesseract and tessdata for packaged acceptance")
        val library = LocalLibrary(folder.root.toPath().resolve("reader.db"))
        val scan = library.import(source)
        assertTrue(library.processNext(engine))
        val processed = library.documents().single()
        assertEquals("READY", processed.status)
        assertEquals(null, processed.degradation)
        val hit = library.search("ORCHID", scan.id).first { it.block.text.contains("ORCHID", ignoreCase = true) }
        assertEquals(1, hit.block.page)
        val preview = library.pdfPage(hit.documentId, hit.version, requireNotNull(hit.block.page))
        try {
            assertTrue(preview.width > 0 && preview.height > 0)
        } finally {
            preview.flush()
        }
        assertContentEquals(bytes, Files.readAllBytes(source))
    }
}
