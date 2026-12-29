package reader.androidapp

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalExportDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val testId = "export-test-${UUID.randomUUID()}"
    private val databaseName = "$testId.db"
    private val storageRoot = File(context.cacheDir, testId)

    private fun library() = LocalLibrary(context, databaseName, storageRoot)

    @After fun cleanFixture() {
        context.deleteDatabase(databaseName)
        storageRoot.deleteRecursively()
    }

    @Test fun snapshotSurvivesReopenAndDoesNotIncludeLaterNotes() {
        val id = library().use { library ->
            val imported = library.stageImport("notes.txt", false) { "Some text".byteInputStream() }
            library.processImport(imported) { false }
            val document = library.documents().single()
            library.addNote(document, 0, "First")
            val id = library.stageExport(document.id)
            library.addNote(document, 0, "Second")
            id
        }
        library().use { library ->
            assertEquals(EXPORT_AWAITING, library.exportTasks().single().state)
            assertEquals(1, library.exportTasks().single().count)
            assertEquals("# 阅读笔记\n\n## 段落 0\n\n    First\n\n",
                File(storageRoot, "exports/$id.md").readText())
            assertTrue(library.discardExport(id))
            assertFalse(File(storageRoot, "exports/$id.md").exists())
        }
    }

    @Test fun activeTargetIsUniqueAndInterruptedWriteBecomesDiscardableWithoutRetry() {
        library().use { library ->
            val imported = library.stageImport("notes.txt", false) { "Some text".byteInputStream() }
            library.processImport(imported) { false }
            library.addNote(library.documents().single(), 0, "First")
            val first = library.stageExport(imported)
            val second = library.stageExport(imported)
            val destination = Uri.parse("content://example.invalid/selected-target")
            assertTrue(library.setExportTarget(first, destination))
            assertThrows(UserFacingFailure::class.java) { library.setExportTarget(second, destination) }
            assertFalse(library.discardExport(first))
            library.writableDatabase.execSQL("UPDATE export_tasks SET state = 'writing' WHERE id = ?", arrayOf(first))
            library.reconcileExport(first)
            assertEquals(EXPORT_UNCERTAIN, library.exportTasks().first { it.id == first }.state)
            library.deliverExport(first)
            assertEquals(EXPORT_UNCERTAIN, library.exportTasks().first { it.id == first }.state)
            assertTrue(library.discardExport(first))
            assertTrue(library.setExportTarget(second, destination))
        }
    }
}
