package reader.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ShortNoteChangeFeedTest {
    private val hash = "a".repeat(64)
    private val upsert = mapOf<String, Any?>(
        "documentVersionHash" to hash, "text" to "A note",
        "anchorProfile" to "TEXT_V1", "anchorOrdinal" to 2
    )
    private val conflict = upsert + mapOf(
        "originalNoteId" to "note-1", "baseRevision" to 4L,
        "sourceDeviceId" to "device-1", "clientCreatedAt" to "2026-01-01T00:00:00Z",
        "createdAt" to "2026-01-02T00:00:00Z"
    )

    @Test fun parsesV2NoteAndServerAuthoredConflictWithoutSchemaVersion() {
        assertEquals(ShortNoteFeedChange(5, "note-1", false,
            note = ShortNoteUpsert(ShortNoteAnchor(hash, ShortNoteAnchorProfile.TEXT_V1, 2), "A note")),
            ShortNoteChangeFeed.parse(5, "SHORT_NOTE", "note-1", false, upsert))
        assertEquals(ShortNoteFeedChange(6, "conflict-1", false,
            conflict = ShortNoteContract.parseConflict(2, conflict)),
            ShortNoteChangeFeed.parse(6, "SHORT_NOTE_CONFLICT", "conflict-1", false, conflict))
    }

    @Test fun preservesNoteTombstonesAndIgnoresValidLegacyNotes() {
        assertEquals(ShortNoteFeedChange(7, "note-1", true),
            ShortNoteChangeFeed.parse(7, "SHORT_NOTE", "note-1", true, emptyMap()))
        assertNull(ShortNoteChangeFeed.parse(1, "SHORT_NOTE", "old-note", false,
            mapOf("documentVersionHash" to hash, "text" to "Legacy")))
    }

    @Test fun doesNotInspectOtherEntityBodies() {
        val unreadable = object : Map<String, Any?> by emptyMap() {
            override val keys: Set<String> get() = error("body inspected")
            override fun isEmpty(): Boolean = error("body inspected")
        }
        assertNull(ShortNoteChangeFeed.parse(-1, "READING_PROGRESS", "", false, unreadable))
        assertNull(ShortNoteChangeFeed.parse(2, "OTHER", "", true, unreadable))
    }

    @Test fun rejectsMalformedTargetedRecordsRatherThanDroppingThem() {
        val badNotes = listOf(
            upsert - "anchorOrdinal", upsert + ("anchorOrdinal" to -1),
            upsert + ("anchorProfile" to "PDF_V1"), upsert + ("text" to " "),
            upsert + ("extra" to true),
            mapOf("documentVersionHash" to hash, "text" to null),
            mapOf("documentVersionHash" to hash, "text" to "legacy", "extra" to true)
        )
        badNotes.forEach {
            assertEquals("INVALID_NOTE_CHANGE", assertFailsWith<IllegalArgumentException> {
                ShortNoteChangeFeed.parse(5, "SHORT_NOTE", "note-1", false, it)
            }.message)
        }
        listOf(conflict - "createdAt", conflict + ("baseRevision" to -1L),
            conflict + ("unexpected" to true), upsert).forEach {
            assertFailsWith<IllegalArgumentException> {
                ShortNoteChangeFeed.parse(6, "SHORT_NOTE_CONFLICT", "conflict-1", false, it)
            }
        }
        listOf(upsert, mapOf("text" to "stale")).forEach {
            assertFailsWith<IllegalArgumentException> {
                ShortNoteChangeFeed.parse(7, "SHORT_NOTE", "note-1", true, it)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            ShortNoteChangeFeed.parse(7, "SHORT_NOTE_CONFLICT", "conflict-1", true, emptyMap())
        }
        assertFailsWith<IllegalArgumentException> {
            ShortNoteChangeFeed.parse(0, "SHORT_NOTE", "note-1", true, emptyMap())
        }
        assertFailsWith<IllegalArgumentException> {
            ShortNoteChangeFeed.parse(1, "SHORT_NOTE", " ", true, emptyMap())
        }
    }
}
