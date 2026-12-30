package reader.androidapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import reader.core.ShortNoteAnchor
import reader.core.ShortNoteAnchorProfile
import reader.core.ShortNoteFeedChange
import reader.core.ShortNoteUpsert

class ShortNoteInboxPageTest {
    private val note = ShortNoteFeedChange(2, "note", false, note = ShortNoteUpsert(
        ShortNoteAnchor("a".repeat(64), ShortNoteAnchorProfile.TEXT_V1, 1), "memo",
    ))

    private fun page(server: Long, cursor: String, revisions: List<Long>,
                     changes: List<ShortNoteFeedChange> = emptyList(), epoch: Long = 3) =
        ShortNoteFeedBatch(ProgressCheckpoint(epoch, server, cursor), changes, revisions)

    @Test fun tracksEntireFeedIncludingFilteredRevisions() {
        val first = validateShortNotePage(null, page(4, "first", listOf(1, 2), listOf(note)))
        assertEquals(ShortNoteInboxCheckpoint(3, 4, 2, "first"), first)
        val second = validateShortNotePage(first, page(4, "second", listOf(3, 4)))
        assertEquals(4, second.consumedRevision)
        assertEquals(second, validateShortNotePage(second, page(4, "second", emptyList())))
    }

    @Test fun rejectsGapsRollbackEpochChangesAndFalseCompletion() {
        val first = validateShortNotePage(null, page(4, "first", listOf(1, 2), listOf(note)))
        for (bad in listOf(
            page(4, "second", listOf(4)),
            page(4, "second", listOf(2, 3)),
            page(3, "second", listOf(3)),
            page(4, "second", listOf(3), epoch = 4),
            page(4, "first", listOf(3)),
            page(4, "second", emptyList()),
            page(4, "second", listOf(3), listOf(note)),
        )) assertEquals("SYNC_INVALID_RESPONSE", assertThrows(IllegalStateException::class.java) {
            validateShortNotePage(first, bad)
        }.message)
    }
}
