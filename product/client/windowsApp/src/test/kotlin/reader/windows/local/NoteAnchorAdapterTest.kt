package reader.windows.local

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import reader.core.ShortNoteAnchorProfile
import reader.core.ShortNoteContract
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NoteAnchorAdapterTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun stagesOnlyTheExactCurrentIndexedNoteAndStoredFormat() {
        val database = folder.root.toPath().resolve("reader.db")
        val library = LocalLibrary(database)
        val source = folder.root.toPath().resolve("chapters.md").apply { writeText("# Title\n\nFirst\n\nSecond") }
        val document = library.import(source)
        val adapter = NoteAnchorAdapter(database)
        assertNull(adapter.stageLocalNote(document.id, Note("missing", document.version, 0, "draft", false)))
        assertTrue(library.processNext())
        val note = library.saveNote(document.id, document.version, 1, "A short note")
        Storage(database).write { db -> db.execute("UPDATE document SET title='chapters.txt' WHERE id=?", document.id) }
        val staged = adapter.stageLocalNote(document.id, note)!!
        assertEquals(note.id, staged.localNoteId)
        assertEquals(document.version, staged.upsert.anchor.documentVersionHash)
        assertEquals(ShortNoteAnchorProfile.MARKDOWN_V1, staged.upsert.anchor.anchorProfile)
        assertEquals(1, staged.upsert.anchor.anchorOrdinal)
        assertNull(adapter.stageLocalNote(document.id, note.copy(text = "not saved")))
        assertNull(adapter.stageLocalNote(document.id, note.copy(ordinal = 0)))
        assertNull(adapter.stageLocalNote(document.id, note.copy(stale = true)))
        assertNull(adapter.stageLocalNote("wrong-document", note))
        assertEquals(listOf(note), library.notes(document.id))

        source.writeText("Replacement")
        library.import(source, document.id, document.version)
        assertNull(adapter.stageLocalNote(document.id, note))
        assertNull(adapter.matchRemoteUpsert(document.id, 2, staged.upsert.payload()))
        assertEquals(note.copy(stale = true), library.notes(document.id).single())
    }

    @Test fun remotePreviewRequiresV2ExactHashProfileAndExistingOrdinalWithoutAttaching() {
        val database = folder.root.toPath().resolve("reader.db")
        val library = LocalLibrary(database)
        val document = library.import(folder.root.toPath().resolve("plain.txt").apply { writeText("First\n\nSecond") })
        val adapter = NoteAnchorAdapter(database)
        val payload = mapOf<String, Any?>(
            "documentVersionHash" to document.version, "text" to "remote",
            "anchorProfile" to "TEXT_V1", "anchorOrdinal" to 1)
        assertNull(adapter.matchRemoteUpsert(document.id, 2, payload))
        assertTrue(library.processNext())
        assertEquals("Second", adapter.matchRemoteUpsert(document.id, 2, payload)?.block?.text)
        assertNull(adapter.matchRemoteUpsert(document.id, 1, payload))
        assertNull(adapter.matchRemoteUpsert("other-document", 2, payload))
        assertNull(adapter.matchRemoteUpsert(document.id, 2, payload + ("documentVersionHash" to "a".repeat(64))))
        assertNull(adapter.matchRemoteUpsert(document.id, 2, payload + ("anchorProfile" to "MARKDOWN_V1")))
        assertNull(adapter.matchRemoteUpsert(document.id, 2, payload + ("anchorOrdinal" to 2)))
        assertNull(adapter.matchRemoteUpsert(document.id, 2, payload + ("anchorOrdinal" to -1)))
        assertNull(adapter.matchRemoteUpsert(document.id, 2, payload + ("text" to "x".repeat(501))))
        assertNull(adapter.matchRemoteUpsert(document.id, 2, payload + ("extra" to "unexpected")))

        val conflict = payload + mapOf(
            "originalNoteId" to "remote-id", "baseRevision" to 1L, "sourceDeviceId" to "device",
            "clientCreatedAt" to "2026-12-30T00:00:00Z", "createdAt" to "2026-12-30T00:00:01Z")
        val matchedConflict = adapter.matchRemoteConflict(document.id, ShortNoteContract.SCHEMA_VERSION, conflict)!!
        assertEquals("Second", matchedConflict.block.text)
        assertEquals("remote-id", matchedConflict.conflict.originalNoteId)
        assertEquals(1L, matchedConflict.conflict.baseRevision)
        assertEquals("device", matchedConflict.conflict.sourceDeviceId)
        assertNull(adapter.matchRemoteConflict(document.id, 1, conflict))
        assertNull(adapter.matchRemoteConflict(document.id, 2, conflict - "baseRevision"))
        assertTrue(library.notes(document.id).isEmpty())

        val local = library.saveNote(document.id, document.version, 0, "local")
        Storage(database).write { db -> db.execute("UPDATE version SET format='PDF' WHERE hash=?", document.version) }
        assertNull(adapter.matchRemoteUpsert(document.id, 2, payload))
        assertNull(adapter.matchRemoteConflict(document.id, 2, conflict))
        assertNull(adapter.stageLocalNote(document.id, local))
        assertEquals(listOf(local), library.notes(document.id))
    }
}
