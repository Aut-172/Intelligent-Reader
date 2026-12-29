package reader.androidapp

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteEditingDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val testId = "note-edit-test-${UUID.randomUUID()}"
    private val databaseName = "$testId.db"
    private val storageRoot = File(context.cacheDir, testId)

    private fun library() = LocalLibrary(context, databaseName, storageRoot)

    @After fun cleanFixture() {
        context.deleteDatabase(databaseName)
        storageRoot.deleteRecursively()
    }

    @Test fun editKeepsNoteIdentityAndParagraphAnchor() {
        library().use { library ->
            val imported = library.stageImport("notes.txt", false) { "First\n\nSecond".byteInputStream() }
            library.processImport(imported) { false }
            val document = library.documents().single()
            library.addNote(document, 0, "Original")
            library.addNote(document, 1, "Other paragraph")
            val original = library.editableNotes(document, 0).single()

            assertTrue(library.updateNote(document, original, " Updated "))
            assertEquals(original.id, library.editableNotes(document, 0).single().id)
            assertEquals(0, library.editableNotes(document, 0).single().ordinal)
            assertEquals("Updated", library.editableNotes(document, 0).single().body)
            assertEquals("Other paragraph", library.editableNotes(document, 1).single().body)
            assertEquals(listOf(LocalNote(0, "Updated"), LocalNote(1, "Other paragraph")),
                library.notes(document).sortedBy { it.ordinal })
        }
    }

    @Test fun staleEditsAndWrongAnchorsDoNotOverwriteCurrentBody() {
        library().use { library ->
            val imported = library.stageImport("notes.txt", false) { "First".byteInputStream() }
            library.processImport(imported) { false }
            val document = library.documents().single()
            library.addNote(document, 0, "Original")
            val stale = library.editableNotes(document, 0).single()

            assertTrue(library.updateNote(document, stale, "Changed elsewhere"))
            assertFalse(library.updateNote(document, stale, "Stale draft"))
            assertFalse(library.updateNote(document,
                library.editableNotes(document, 0).single().copy(ordinal = 1), "Wrong paragraph"))
            assertEquals("Changed elsewhere", library.editableNotes(document, 0).single().body)
            assertTrue(library.updateNote(document, library.editableNotes(document, 0).single(), "Final"))
            assertEquals(stale.id, library.editableNotes(document, 0).single().id)
            assertEquals(1, library.writableDatabase.delete("notes", "id = ?", arrayOf(stale.id)))
            assertFalse(library.updateNote(document, stale, "Deleted note draft"))
        }
    }

    @Test fun recentNotesAreBoundedAndCurrentNoteRechecksDocumentFingerprint() {
        library().use { library ->
            val imported = library.stageImport("index.txt", false) { "First".byteInputStream() }
            library.processImport(imported) { false }
            val document = library.documents().single()
            repeat(22) { index -> library.addNote(document, index, "Note $index") }

            val recent = library.recentNotes(document)
            assertEquals(20, recent.size)
            assertEquals("Note 21", recent.first().body)
            assertEquals("Note 2", recent.last().body)
            assertEquals(recent.first(), library.currentNote(document, recent.first().id))
            assertNull(library.currentNote(document, "missing"))
            assertNull(library.currentNote(document.copy(fingerprint = "changed"), recent.first().id))
            try {
                library.recentNotes(document.copy(fingerprint = "changed"))
                throw AssertionError("stale document should not expose note index")
            } catch (failure: UserFacingFailure) {
                assertEquals("当前文档已失效，请从文档库重新打开", failure.message)
            }
        }
    }
}
