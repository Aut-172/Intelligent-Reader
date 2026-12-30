package reader.androidapp

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalShortNoteAdapterDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fixtureId = "short-note-${UUID.randomUUID()}"
    private val databaseName = "$fixtureId.db"
    private val storageRoot = File(context.cacheDir, fixtureId)

    @After fun cleanFixture() {
        context.deleteDatabase(databaseName)
        storageRoot.deleteRecursively()
    }

    @Test fun validatesPersistedNoteAndSnapshotWithoutChangingNotes() {
        LocalLibrary(context, databaseName, storageRoot).use { library ->
            val raw = "\uFEFF\uFEFF# First\n\nSecond"
            val id = library.stageImport("example.md", true) { raw.byteInputStream() }
            library.processImport(id) { false }
            val document = library.documents().single()
            assertEquals(null, library.blocks(document)[0].heading)
            assertEquals("\uFEFF# First", library.blocks(document)[0].text)
            library.addNote(document, 1, "Local body")
            val note = library.editableNotes(document, 1).single()
            val upsert = library.shortNoteUpsert(document, note)!!

            assertEquals(1, upsert.anchor.anchorOrdinal)
            assertEquals("Second", library.attachedShortNoteBlock(document, 2, upsert.payload())!!.text)
            assertNull(library.attachedShortNoteBlock(document, 1, upsert.payload()))
            assertNull(library.attachedShortNoteBlock(document.copy(markdown = false), upsert.anchor))
            assertNull(library.attachedShortNoteBlock(document, upsert.anchor.copy(documentVersionHash = "0".repeat(64))))
            assertNull(library.attachedShortNoteBlock(document, upsert.anchor.copy(anchorOrdinal = 9)))
            assertNull(library.shortNoteUpsert(document, note.copy(body = "stale")))
            assertEquals(note, library.currentNote(document, note.id))

            File(storageRoot, "documents/$id.txt").writeText("changed")
            assertNull(library.shortNoteUpsert(document, note))
            assertNull(library.attachedShortNoteBlock(document, upsert.anchor))
            assertEquals(note, library.currentNote(document, note.id))
        }
    }
}
