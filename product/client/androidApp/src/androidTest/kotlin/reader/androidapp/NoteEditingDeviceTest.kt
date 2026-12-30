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

    @Test fun deleteRejectsWrongDocumentParagraphIdAndStaleBody() {
        library().use { library ->
            val first = library.stageImport("first.txt", false) { "First".byteInputStream() }
            library.processImport(first) { false }
            val second = library.stageImport("second.md", true) { "# Second".byteInputStream() }
            library.processImport(second) { false }
            val document = library.documents().single { it.id == first }
            val otherDocument = library.documents().single { it.id == second }
            library.addNote(document, 0, "Original")
            library.addNote(otherDocument, 0, "Other document")
            val original = library.editableNotes(document, 0).single()

            assertFalse(library.deleteNote(otherDocument, original))
            assertFalse(library.deleteNote(document, original.copy(id = "missing")))
            assertFalse(library.deleteNote(document, original.copy(ordinal = 1)))
            assertFalse(library.deleteNote(document, original.copy(body = "Wrong body")))
            assertFalse(library.deleteNote(document.copy(fingerprint = "stale"), original))
            assertTrue(library.updateNote(document, original, "Changed"))
            assertFalse(library.deleteNote(document, original))
            assertEquals("Changed", library.editableNotes(document, 0).single().body)
            assertEquals("Other document", library.editableNotes(otherDocument, 0).single().body)

            val current = library.editableNotes(document, 0).single()
            assertTrue(library.deleteNote(document, current))
            assertFalse(library.deleteNote(document, current))
            assertTrue(library.notes(document).isEmpty())
            assertEquals("Other document", library.notes(otherDocument).single().body)
        }
    }

    @Test fun deletePreservesStagedSnapshotAndSourceButExcludesNoteFromNewExports() {
        library().use { library ->
            for (markdown in listOf(false, true)) {
                val title = if (markdown) "notes.md" else "notes.txt"
                val source = if (markdown) "# First\n\nSecond" else "First\n\nSecond"
                val imported = library.stageImport(title, markdown) { source.byteInputStream() }
                library.processImport(imported) { false }
                val document = library.documents().single { it.id == imported }
                library.addNote(document, 0, "Remove me")
                library.addNote(document, 1, "Keep me")
                val note = library.editableNotes(document, 0).single()
                val before = library.stageExport(document.id)
                val snapshot = File(storageRoot, "exports/$before.md")
                val stagedBytes = snapshot.readBytes()
                val sourceFile = File(storageRoot, "documents/$imported.txt")
                val sourceBytes = sourceFile.readBytes()

                assertTrue(library.deleteNote(document, note))
                assertTrue(stagedBytes.contentEquals(snapshot.readBytes()))
                assertTrue(sourceBytes.contentEquals(sourceFile.readBytes()))
                assertEquals(2, library.exportTasks().single { it.id == before }.count)
                val after = library.stageExport(document.id)
                val fresh = File(storageRoot, "exports/$after.md").readText()
                assertEquals(1, library.exportTasks().single { it.id == after }.count)
                assertFalse(fresh.contains("Remove me"))
                assertTrue(fresh.contains("Keep me"))
                assertTrue(snapshot.readText().contains("Remove me"))
                assertEquals(listOf(LocalNote(1, "Keep me")), library.notes(document))
            }
        }
    }
}
