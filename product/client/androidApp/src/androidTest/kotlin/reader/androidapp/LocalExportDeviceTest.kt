package reader.androidapp

import android.content.Context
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
    private val deliveryTargets = mutableListOf<Uri>()

    private fun library() = LocalLibrary(context, databaseName, storageRoot)
    private fun deliveryTarget(path: String = UUID.randomUUID().toString()): Uri {
        val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
        return Uri.parse("content://$testPackage.export/$path")
    }

    @After fun cleanFixture() {
        deliveryTargets.forEach { context.contentResolver.delete(it, null, null) }
        context.deleteDatabase(databaseName)
        storageRoot.deleteRecursively()
    }

    @Test fun contentProviderDeliveryTruncatesTargetAndDoesNotRepeatAfterReopen() {
        val target = deliveryTarget().also(deliveryTargets::add)
        context.contentResolver.openOutputStream(target, "wt")!!.use { it.write("Old content".repeat(40).toByteArray()) }
        val exportId = library().use { library ->
            val imported = library.stageImport("notes.txt", false) { "Some text".byteInputStream() }
            library.processImport(imported) { false }
            library.addNote(library.documents().single(), 0, "中文笔记")
            library.stageExport(imported).also { assertTrue(library.setExportTarget(it, target)) }
        }
        library().use { it.deliverExport(exportId) }
        assertEquals("# 阅读笔记\n\n## 段落 0\n\n    中文笔记\n\n",
            context.contentResolver.openInputStream(target)!!.bufferedReader().use { it.readText() })
        context.contentResolver.openOutputStream(target, "wt")!!.use { it.write("User changed target".toByteArray()) }
        library().use { reopened ->
            assertEquals(EXPORT_DELIVERED, reopened.exportTasks().single().state)
            reopened.deliverExport(exportId)
            assertEquals(EXPORT_DELIVERED, reopened.exportTasks().single().state)
            assertEquals("User changed target",
                context.contentResolver.openInputStream(target)!!.bufferedReader().use { it.readText() })
            assertTrue(reopened.discardExport(exportId))
        }
    }

    @Test fun providerOpenFailurePreservesSnapshotAndPreventsAutomaticRetry() {
        val exportId = library().use { library ->
            val imported = library.stageImport("notes.txt", false) { "Some text".byteInputStream() }
            library.processImport(imported) { false }
            library.addNote(library.documents().single(), 0, "Keep this")
            library.stageExport(imported).also {
                assertTrue(library.setExportTarget(it, deliveryTarget("reject")))
            }
        }
        library().use { it.deliverExport(exportId) }
        library().use { reopened ->
            assertEquals(EXPORT_UNCERTAIN, reopened.exportTasks().single().state)
            assertTrue(File(storageRoot, "exports/$exportId.md").readText().contains("Keep this"))
            reopened.deliverExport(exportId)
            assertEquals(EXPORT_UNCERTAIN, reopened.exportTasks().single().state)
            assertTrue(reopened.discardExport(exportId))
            assertFalse(File(storageRoot, "exports/$exportId.md").exists())
        }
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

    @Test fun v3ToLatestKeepsLibraryAndPendingImportAndStagesExport() {
        val documentId = UUID.randomUUID().toString()
        val pendingId = UUID.randomUUID().toString()
        val document = LocalDocument(documentId, "Existing", false, "existing-fingerprint")
        val snapshots = File(storageRoot, "documents").apply { assertTrue(mkdirs()) }
        File(snapshots, "$documentId.txt").writeText("Existing text")
        File(snapshots, "$pendingId.txt").writeText("Pending text")
        context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { previous ->
            previous.execSQL("CREATE TABLE documents (id TEXT PRIMARY KEY, title TEXT NOT NULL, markdown INTEGER NOT NULL, fingerprint TEXT NOT NULL, created_at INTEGER NOT NULL)")
            previous.execSQL("CREATE TABLE notes (id TEXT PRIMARY KEY, document_id TEXT NOT NULL REFERENCES documents(id), ordinal INTEGER NOT NULL, body TEXT NOT NULL, created_at INTEGER NOT NULL)")
            previous.execSQL("CREATE TABLE reading_positions (document_id TEXT NOT NULL PRIMARY KEY REFERENCES documents(id), fingerprint TEXT NOT NULL, ordinal INTEGER NOT NULL CHECK (ordinal >= 0))")
            previous.execSQL("CREATE TABLE import_tasks (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, markdown INTEGER NOT NULL, created_at INTEGER NOT NULL, error TEXT)")
            previous.execSQL("INSERT INTO documents VALUES (?, 'Existing', 0, 'existing-fingerprint', 1)", arrayOf(documentId))
            previous.execSQL("INSERT INTO notes VALUES ('note', ?, 0, 'Fixture note', 1)", arrayOf(documentId))
            previous.execSQL("INSERT INTO reading_positions VALUES (?, 'existing-fingerprint', 0)", arrayOf(documentId))
            previous.execSQL("INSERT INTO import_tasks VALUES (?, 'Pending.txt', 0, 2, NULL)", arrayOf(pendingId))
            previous.version = 3
        }

        val exportId = library().use { upgraded ->
            assertEquals(7, upgraded.writableDatabase.version)
            assertEquals(listOf(document), upgraded.documents())
            assertTrue(upgraded.blocks(document).any { it.text == "Existing text" })
            assertEquals(listOf(LocalNote(0, "Fixture note")), upgraded.notes(document))
            assertEquals(0, upgraded.readingPosition(document))
            assertEquals(pendingId, upgraded.importTasks().single().id)
            assertEquals("Pending.txt", upgraded.importTasks().single().title)
            assertEquals("Pending text", File(snapshots, "$pendingId.txt").readText())
            upgraded.stageExport(documentId)
        }
        library().use { reopened ->
            assertEquals(listOf(document), reopened.documents())
            assertEquals(listOf(LocalNote(0, "Fixture note")), reopened.notes(document))
            assertEquals(0, reopened.readingPosition(document))
            assertEquals(pendingId, reopened.importTasks().single().id)
            assertEquals(ExportTask(exportId, 1, EXPORT_AWAITING), reopened.exportTasks().single())
            assertTrue(File(storageRoot, "exports/$exportId.md").readText().contains("Fixture note"))
        }
    }
}
