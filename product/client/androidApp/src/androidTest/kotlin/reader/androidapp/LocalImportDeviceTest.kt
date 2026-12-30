package reader.androidapp

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalImportDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val testId = "import-test-${UUID.randomUUID()}"
    private val databaseName = "$testId.db"
    private val storageRoot = File(context.cacheDir, testId)

    private fun library() = LocalLibrary(context, databaseName, storageRoot)

    @After fun cleanFixture() {
        context.deleteDatabase(databaseName)
        storageRoot.deleteRecursively()
    }

    @Test fun queueSurvivesReopenAndPublishesExactlyOnceAfterInterruption() {
        val id = library().use { library ->
            library.stageImport("example.md", true) { "# Test\n\nFirst paragraph".byteInputStream() }
        }
        library().use { library ->
            assertEquals(id, library.importTasks().single().id)
            assertTrue(library.documents().isEmpty())
            library.processImport(id) { true }
            assertEquals(id, library.importTasks().single().id)
            assertTrue(library.documents().isEmpty())
        }
        library().use { library ->
            library.processImport(id) { false }
            library.processImport(id) { false }
            val document = library.documents().single()
            assertEquals(id, document.id)
            assertTrue(library.blocks(document).any { it.text == "First paragraph" })
            assertTrue(library.importTasks().isEmpty())
            assertFalse(library.discardImport(id))
            library.collectUnreferencedSnapshots()
            assertTrue(File(storageRoot, "documents/$id.txt").isFile)
        }
    }

    @Test fun cancellationWinsBeforeCommitAndFailureCanBeRequeued() {
        library().use { library ->
            val cancelled = library.stageImport("cancel.txt", false) { "Cancel me".byteInputStream() }
            val retry = library.stageImport("retry.txt", false) { "Retry me".byteInputStream() }
            library.failImport(retry, "Synthetic I/O failure")
            library.processImport(retry) { false }
            assertTrue(library.documents().isEmpty())
            assertTrue(library.discardImport(cancelled))
            library.processImport(cancelled) { false }
            assertFalse(File(storageRoot, "documents/$cancelled.txt").exists())
            assertEquals("Synthetic I/O failure", library.importTasks().single().error)
            assertTrue(library.importTasks().single().canRetry)
            assertTrue(library.retryImport(retry))
            assertFalse(library.retryImport(retry))
            library.processImport(retry) { false }
            assertEquals(retry, library.documents().single().id)
        }
    }

    @Test fun missingOrCorruptSnapshotStaysInQueueWithoutPublishing() {
        val (missing, corrupt) = library().use { library ->
            val missing = library.stageImport("missing.txt", false) { "original".byteInputStream() }
            assertTrue(File(storageRoot, "documents/$missing.txt").delete())
            val missingFailure = runCatching { library.processImport(missing) { false } }.exceptionOrNull()
            assertTrue(missingFailure is FileNotFoundException)
            library.failImport(missing, importProcessingError(missingFailure as IOException)!!)

            val corrupt = library.stageImport("corrupt.txt", false) { byteArrayOf(0xC3.toByte()).inputStream() }
            val corruptFailure = runCatching { library.processImport(corrupt) { false } }.exceptionOrNull()
            assertTrue(corruptFailure is UserFacingFailure)
            library.failImport(corrupt, corruptFailure!!.message!!)
            missing to corrupt
        }
        library().use { library ->
            library.processImport(missing) { false }
            library.processImport(corrupt) { false }
            assertTrue(library.documents().isEmpty())
            val tasks = library.importTasks().associateBy { it.id }
            assertEquals("本地副本丢失或不可读；请丢弃任务并重新导入", tasks[missing]?.error)
            assertEquals("文件不是有效的 UTF-8 文本", tasks[corrupt]?.error)
            assertFalse(tasks[missing]!!.canRetry)
            assertFalse(tasks[corrupt]!!.canRetry)
            assertFalse(library.retryImport(missing))
            assertFalse(library.retryImport(corrupt))
            assertEquals(2, library.importTasks().size)
        }
    }

    @Test fun failedTaskCannotBeRetriedAfterItsSnapshotDisappears() {
        library().use { library ->
            val id = library.stageImport("transient.txt", false) { "text".byteInputStream() }
            library.failImport(id, "Synthetic I/O failure")
            assertTrue(library.importTasks().single().canRetry)
            assertTrue(File(storageRoot, "documents/$id.txt").delete())
            assertFalse(library.importTasks().single().canRetry)
            assertFalse(library.retryImport(id))
            assertEquals("Synthetic I/O failure", library.importTasks().single().error)
        }
    }

    @Test fun v1ToLatestKeepsDocumentAndNoteAndCreatesBothNewTables() = verifyUpgrade(1)

    @Test fun v2ToLatestKeepsDocumentNoteAndPosition() = verifyUpgrade(2)

    @Test fun v3ToLatestKeepsImportTasks() = verifyUpgrade(3)

    private fun verifyUpgrade(oldVersion: Int) {
        val document = LocalDocument("existing", "Existing", false, "test-fingerprint")
        context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { previous ->
            previous.execSQL("CREATE TABLE documents (id TEXT PRIMARY KEY, title TEXT NOT NULL, markdown INTEGER NOT NULL, fingerprint TEXT NOT NULL, created_at INTEGER NOT NULL)")
            previous.execSQL("CREATE TABLE notes (id TEXT PRIMARY KEY, document_id TEXT NOT NULL REFERENCES documents(id), ordinal INTEGER NOT NULL, body TEXT NOT NULL, created_at INTEGER NOT NULL)")
            previous.execSQL("INSERT INTO documents VALUES ('existing', 'Existing', 0, 'test-fingerprint', 1)")
            previous.execSQL("INSERT INTO notes VALUES ('note', 'existing', 2, 'Fixture note', 1)")
            if (oldVersion >= 2) {
                previous.execSQL("CREATE TABLE reading_positions (document_id TEXT NOT NULL PRIMARY KEY REFERENCES documents(id), fingerprint TEXT NOT NULL, ordinal INTEGER NOT NULL CHECK (ordinal >= 0))")
                previous.execSQL("INSERT INTO reading_positions VALUES ('existing', 'test-fingerprint', 2)")
            }
            if (oldVersion == 3) previous.execSQL("CREATE TABLE import_tasks (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, markdown INTEGER NOT NULL, created_at INTEGER NOT NULL, error TEXT)")
            previous.version = oldVersion
        }
        library().use { library ->
            assertEquals(6, library.writableDatabase.version)
            assertEquals(document, library.documents().single())
            assertEquals(LocalNote(2, "Fixture note"), library.notes(document).single())
            assertEquals(if (oldVersion >= 2) 2 else null, library.readingPosition(document))
            assertTrue(library.importTasks().isEmpty())
            assertTrue(library.exportTasks().isEmpty())
        }
    }
}
