package reader.androidapp

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import reader.core.ReadingProgressContract

class ReadingDraftDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fixtureId = "reading-draft-${UUID.randomUUID()}"
    private val databaseName = "$fixtureId.db"
    private val storageRoot = File(context.cacheDir, fixtureId)

    private fun library() = LocalLibrary(context, databaseName, storageRoot)

    @After fun cleanFixture() {
        context.deleteDatabase(databaseName)
        storageRoot.deleteRecursively()
    }

    @Test fun explicitDraftPersistsWithoutChangingReadingPositionAndCanCancel() {
        val draftId = library().use { library ->
            val importId = library.stageImport("sample.md", true) { "# First\n\nSecond".byteInputStream() }
            library.processImport(importId) { false }
            val document = library.documents().single()
            library.saveReadingPosition(document, 0)
            assertThrows(UserFacingFailure::class.java) {
                library.stageReadingDraft(document.copy(fingerprint = "stale"), 1)
            }
            assertThrows(UserFacingFailure::class.java) { library.stageReadingDraft(document, 99) }
            val id = library.stageReadingDraft(document, 1)
            assertEquals(id, library.stageReadingDraft(document, 1))
            assertEquals(0, library.readingPosition(document))
            id
        }
        library().use { reopened ->
            val document = reopened.documents().single()
            assertEquals(ReadingDraft(draftId, document.id, document.fingerprint, document.title, 1),
                reopened.readingDrafts().single())
            assertEquals(0, reopened.readingPosition(document))
            assertTrue(reopened.cancelReadingDraft(draftId))
            assertFalse(reopened.cancelReadingDraft(draftId))
            assertTrue(reopened.readingDrafts().isEmpty())
        }
    }

    @Test fun draftLimitRefusesNewEntryWithoutEvictingExistingEntries() {
        library().use { library ->
            val text = (0..50).joinToString("\n\n") { "Paragraph $it" }
            val importId = library.stageImport("many.txt", false) { text.byteInputStream() }
            library.processImport(importId) { false }
            val document = library.documents().single()
            repeat(50) { library.stageReadingDraft(document, it) }
            val first = library.readingDrafts().last().id
            assertEquals(first, library.stageReadingDraft(document, 0))
            assertThrows(UserFacingFailure::class.java) { library.stageReadingDraft(document, 50) }
            assertEquals(50, library.readingDrafts().size)
            assertTrue(library.cancelReadingDraft(first))
            library.stageReadingDraft(document, 50)
            assertEquals(50, library.readingDrafts().size)
        }
    }

    @Test fun v4ToV6KeepsExportNotesPositionAndDocument() {
        val documentId = UUID.randomUUID().toString()
        val exportId = UUID.randomUUID().toString()
        val document = LocalDocument(documentId, "Existing", false, "existing-fingerprint")
        File(storageRoot, "documents").apply { assertTrue(mkdirs()) }
        File(storageRoot, "documents/$documentId.txt").writeText("Existing text")
        context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { previous ->
            previous.execSQL("CREATE TABLE documents (id TEXT PRIMARY KEY, title TEXT NOT NULL, markdown INTEGER NOT NULL, fingerprint TEXT NOT NULL, created_at INTEGER NOT NULL)")
            previous.execSQL("CREATE TABLE notes (id TEXT PRIMARY KEY, document_id TEXT NOT NULL REFERENCES documents(id), ordinal INTEGER NOT NULL, body TEXT NOT NULL, created_at INTEGER NOT NULL)")
            previous.execSQL("CREATE TABLE reading_positions (document_id TEXT NOT NULL PRIMARY KEY REFERENCES documents(id), fingerprint TEXT NOT NULL, ordinal INTEGER NOT NULL CHECK (ordinal >= 0))")
            previous.execSQL("CREATE TABLE import_tasks (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, markdown INTEGER NOT NULL, created_at INTEGER NOT NULL, error TEXT)")
            previous.execSQL("CREATE TABLE export_tasks (id TEXT NOT NULL PRIMARY KEY, note_count INTEGER NOT NULL, state TEXT NOT NULL, destination TEXT, created_at INTEGER NOT NULL)")
            previous.execSQL("CREATE UNIQUE INDEX export_target_active ON export_tasks(destination) WHERE destination IS NOT NULL AND state IN ('ready', 'writing')")
            previous.execSQL("INSERT INTO documents VALUES (?, 'Existing', 0, 'existing-fingerprint', 1)", arrayOf(documentId))
            previous.execSQL("INSERT INTO notes VALUES ('note', ?, 0, 'Fixture note', 1)", arrayOf(documentId))
            previous.execSQL("INSERT INTO reading_positions VALUES (?, 'existing-fingerprint', 0)", arrayOf(documentId))
            previous.execSQL("INSERT INTO export_tasks VALUES (?, 1, 'awaiting_target', NULL, 2)", arrayOf(exportId))
            previous.version = 4
        }
        library().use { upgraded ->
            assertEquals(6, upgraded.writableDatabase.version)
            assertEquals(listOf(document), upgraded.documents())
            assertEquals(listOf(LocalNote(0, "Fixture note")), upgraded.notes(document))
            assertEquals(0, upgraded.readingPosition(document))
            assertEquals(listOf(ExportTask(exportId, 1, EXPORT_AWAITING)), upgraded.exportTasks())
            val draftId = upgraded.stageReadingDraft(document, 0)
            assertEquals(draftId, upgraded.readingDrafts().single().id)
        }
        library().use { reopened ->
            assertEquals(1, reopened.readingDrafts().size)
            assertEquals(listOf(ExportTask(exportId, 1, EXPORT_AWAITING)), reopened.exportTasks())
        }
    }

    @Test fun exactVersionBindingPersistsAndDoesNotMoveDraftsOrReadingPosition() {
        val scope = ProgressBindingScope(UUID.randomUUID(), UUID.randomUUID())
        val other = scope.copy(sessionId = UUID.randomUUID())
        val binding = library().use { library ->
            val imported = library.stageImport("sample.txt", false) { "First\n\nSecond".byteInputStream() }
            library.processImport(imported) { false }
            val document = library.documents().single()
            library.saveReadingPosition(document, 0)
            library.stageReadingDraft(document, 1)
            assertThrows(UserFacingFailure::class.java) { library.bindReadingProgress(document, "0".repeat(64), scope) }
            assertNull(library.readingProgressBinding(document, scope))
            library.bindReadingProgress(document, document.fingerprint, scope)
        }
        library().use { library ->
            val document = library.documents().single()
            assertEquals(binding, library.readingProgressBinding(document, scope))
            assertEquals(binding, library.bindReadingProgress(document, document.fingerprint, scope))
            val draft = library.readingDrafts().single()
            assertEquals(ReadingProgressPreview(ReadingProgressContract.entityId(document.fingerprint),
                document.fingerprint, 100), library.previewBoundReadingDraft(draft.id, document, binding))
            assertNull(library.readingProgressBinding(document, other))
            assertNull(library.readingProgressBinding(document.copy(markdown = true), scope))
            assertThrows(UserFacingFailure::class.java) { library.bindReadingProgress(document, document.fingerprint, other) }
            assertTrue(library.unbindReadingProgress(binding))
            assertThrows(UserFacingFailure::class.java) { library.previewBoundReadingDraft(draft.id, document, binding) }
            val next = library.bindReadingProgress(document, document.fingerprint, other)
            assertFalse(library.unbindReadingProgress(binding))
            assertEquals(next, library.readingProgressBinding(document, other))
            assertEquals(0, library.readingPosition(document))
            assertEquals(1, library.readingDrafts().single().ordinal)
        }
    }

    @Test fun v5ToV6PreservesDraftAndRejectsChangedPrivateBytes() {
        val scope = ProgressBindingScope(UUID.randomUUID(), UUID.randomUUID())
        val id = library().use { library ->
            val imported = library.stageImport("sample.txt", false) { "Original text".byteInputStream() }
            library.processImport(imported) { false }
            val document = library.documents().single()
            library.stageReadingDraft(document, 0)
            library.writableDatabase.execSQL("DROP TABLE reading_progress_bindings")
            library.writableDatabase.version = 5
            document.id
        }
        File(storageRoot, "documents/$id.txt").writeText("Different text")
        library().use { library ->
            val document = library.documents().single()
            assertEquals(6, library.writableDatabase.version)
            assertEquals(id, library.readingDrafts().single().documentId)
            assertThrows(UserFacingFailure::class.java) { library.bindReadingProgress(document, document.fingerprint, scope) }
            assertNull(library.readingProgressBinding(document, scope))
        }
    }
}
