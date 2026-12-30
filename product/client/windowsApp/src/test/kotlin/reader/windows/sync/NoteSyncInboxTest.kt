package reader.windows.sync

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import reader.core.ShortNoteAnchor
import reader.core.ShortNoteAnchorProfile
import reader.core.ShortNoteConflict
import reader.core.ShortNoteFeedChange
import reader.core.ShortNoteUpsert
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NoteSyncInboxTest {
    @get:Rule val folder = TemporaryFolder()
    private val scope = "loopback/session/device"
    private val hash = "a".repeat(64)
    private val noteId = UUID.randomUUID().toString()
    private val conflictId = UUID.randomUUID().toString()
    private val note = ShortNoteUpsert(ShortNoteAnchor(hash, ShortNoteAnchorProfile.MARKDOWN_V1, 2), "Private note")
    private val path get() = folder.root.toPath().resolve("inbox.db")

    @Test fun persistsPagesIncludingConflictProvenanceAndTombstonesWithoutLocalAttachment() {
        val inbox = NoteSyncInbox(path, scope)
        val first = page(5, 3, "page-1", listOf(ShortNoteFeedChange(3, noteId, false, note = note)))
        inbox.apply(null, first)
        assertEquals(3L, NoteSyncInbox(path, scope).checkpoint()?.consumedRevision)
        assertEquals(5L, inbox.checkpoint()?.serverRevision)

        val conflict = ShortNoteConflict(noteId, 3, UUID.randomUUID().toString(),
            "2026-01-01T00:00:00Z", "2026-01-01T00:00:01Z", note.copy(text = "Retained copy"))
        val tombstone = ShortNoteFeedChange(4, noteId, true)
        val copy = ShortNoteFeedChange(5, conflictId, false, conflict = conflict)
        val second = page(5, 5, "page-2", listOf(tombstone, copy))
        inbox.apply(first.checkpoint, second)

        val restarted = NoteSyncInbox(path, scope)
        assertEquals(second.checkpoint, restarted.checkpoint())
        assertEquals(listOf(copy, tombstone), restarted.entries())
        assertEquals(listOf(copy), restarted.entries(onlyConflicts = true))
        assertEquals(listOf(copy), restarted.entries(limit = 1))
        assertTrue(NoteSyncInbox(path, "another/session").entries().isEmpty())
        assertNull(NoteSyncInbox(path, "another/session").checkpoint())
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { database ->
            database.prepareStatement("SELECT note_text,version_hash FROM note_inbox_entry WHERE entity_id=?").use { statement ->
                statement.setString(1, noteId)
                statement.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    assertNull(rows.getString(1))
                    assertNull(rows.getString(2))
                }
            }
            database.createStatement().use { statement ->
                statement.executeQuery("SELECT name FROM sqlite_master WHERE type='table'").use { rows ->
                    val tables = buildSet { while (rows.next()) add(rows.getString(1)) }
                    assertEquals(setOf("note_inbox_checkpoint", "note_inbox_entry"), tables)
                }
            }
        }
    }

    @Test fun rejectsStalePagesEpochChangesAndInvalidLimitsWithoutMovingCursor() {
        val inbox = NoteSyncInbox(path, scope)
        val first = page(3, 1, "first", listOf(ShortNoteFeedChange(1, noteId, false, note = note)))
        inbox.apply(null, first)
        val later = page(3, 2, "later", emptyList())
        inbox.apply(first.checkpoint, later)
        assertEquals("SYNC_CHECKPOINT_MOVED", assertFailsWith<IllegalStateException> {
            inbox.apply(first.checkpoint, page(3, 3, "stale", listOf(ShortNoteFeedChange(3, noteId, true))))
        }.message)
        assertEquals("SYNC_REBASE_REQUIRED", assertFailsWith<IllegalStateException> {
            inbox.apply(later.checkpoint, page(3, 3, "epoch", emptyList(), epoch = 2))
        }.message)
        assertEquals("SYNC_SCOPE_MISMATCH", assertFailsWith<IllegalStateException> {
            val foreign = page(3, 3, "foreign", emptyList())
            inbox.apply(later.checkpoint, foreign.copy(checkpoint = foreign.checkpoint.copy(scope = "foreign")))
        }.message)
        assertEquals("SYNC_INVALID_RESPONSE", assertFailsWith<IllegalStateException> {
            inbox.apply(later.checkpoint, page(3, 3, "later", listOf(ShortNoteFeedChange(3, noteId, true))))
        }.message)
        assertFailsWith<IllegalArgumentException> { inbox.entries(limit = 0) }
        assertFailsWith<IllegalArgumentException> { inbox.entries(limit = 1001) }
        assertEquals(later.checkpoint, NoteSyncInbox(path, scope).checkpoint())
        assertEquals(note, inbox.entries().single().note)
    }

    @Test fun noteAndConflictWithSameEntityIdKeepIndependentRevisions() {
        val inbox = NoteSyncInbox(path, scope)
        val original = ShortNoteFeedChange(1, noteId, false, note = note)
        val conflict = ShortNoteFeedChange(2, noteId, false, conflict = ShortNoteConflict(
            noteId, 1, UUID.randomUUID().toString(), "2026-01-01T00:00:00Z",
            "2026-01-01T00:00:01Z", note.copy(text = "Conflict copy")))
        val first = page(3, 2, "first", listOf(original, conflict))
        inbox.apply(null, first)
        inbox.apply(first.checkpoint, page(3, 3, "second", listOf(ShortNoteFeedChange(3, noteId, true))))

        val reopened = NoteSyncInbox(path, scope)
        assertEquals(listOf(3L, 2L), reopened.entries().map { it.revision })
        assertEquals(listOf(conflict), reopened.entries(onlyConflicts = true))
        assertEquals(3L, reopened.entries().first().revision)
        assertTrue(reopened.entries().first().deleted)
    }

    @Test fun rollsBackEveryEntryAndCheckpointWhenPersistenceFailsMidPage() {
        val inbox = NoteSyncInbox(path, scope)
        val blockedId = UUID.randomUUID().toString()
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { database ->
            database.createStatement().use { statement ->
                statement.execute("""CREATE TRIGGER block_second BEFORE INSERT ON note_inbox_entry
                    WHEN NEW.entity_id='$blockedId' BEGIN SELECT RAISE(ABORT, 'blocked'); END""")
            }
        }
        assertFailsWith<java.sql.SQLException> {
            inbox.apply(null, page(2, 2, "next", listOf(
                ShortNoteFeedChange(1, noteId, false, note = note),
                ShortNoteFeedChange(2, blockedId, true))))
        }
        assertNull(inbox.checkpoint())
        assertTrue(inbox.entries().isEmpty())
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { database ->
            database.createStatement().use { it.execute("DROP TRIGGER block_second") }
        }
        val retry = page(2, 2, "next", listOf(ShortNoteFeedChange(1, noteId, false, note = note),
            ShortNoteFeedChange(2, blockedId, true)))
        inbox.apply(null, retry)
        assertEquals(retry.checkpoint, inbox.checkpoint())
        assertFalse(inbox.entries().isEmpty())
    }

    private fun page(head: Long, consumed: Long, cursor: String, changes: List<ShortNoteFeedChange>,
                     epoch: Long = 1): NotePullPage = NotePullPage(
        NotePullCheckpoint(scope, epoch, head, consumed, cursor), changes)
}
