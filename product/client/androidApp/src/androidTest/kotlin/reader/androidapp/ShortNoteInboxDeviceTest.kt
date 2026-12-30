package reader.androidapp

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import reader.core.ShortNoteAnchor
import reader.core.ShortNoteAnchorProfile
import reader.core.ShortNoteConflict
import reader.core.ShortNoteFeedChange
import reader.core.ShortNoteUpsert

class ShortNoteInboxDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val storageId = "test-${UUID.randomUUID()}"
    private val scope = ProgressCredentialScope(
        "https://gateway.example.test", UUID.randomUUID().toString(), UUID.randomUUID().toString(),
    )
    private val other = ProgressCredentialScope(scope.gatewayOrigin, UUID.randomUUID().toString(), scope.deviceId)
    private val noteId = UUID.randomUUID().toString()
    private val conflictId = UUID.randomUUID().toString()
    private val note = ShortNoteUpsert(
        ShortNoteAnchor("a".repeat(64), ShortNoteAnchorProfile.MARKDOWN_V1, 7), "private memo",
    )
    private val conflict = ShortNoteConflict(noteId, 1, scope.deviceId,
        "2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z", note)

    @After fun cleanup() {
        context.deleteDatabase("short-note-inbox-$storageId.db")
    }

    private fun page(server: Long, cursor: String, revisions: List<Long>,
                     changes: List<ShortNoteFeedChange> = emptyList(), epoch: Long = 2) =
        ShortNoteFeedBatch(ProgressCheckpoint(epoch, server, cursor), changes, revisions)

    @Test fun reopensWithConflictAndTombstoneWithoutBindingLocalNotes() {
        val upsert = ShortNoteFeedChange(2, noteId, false, note = note)
        val copy = ShortNoteFeedChange(3, conflictId, false, conflict = conflict)
        val tombstone = ShortNoteFeedChange(4, noteId, true)
        ShortNoteInbox(context, storageId).use { inbox ->
            assertNull(inbox.checkpoint(scope))
            assertEquals(ShortNoteInboxCheckpoint(2, 4, 2, "first"),
                inbox.applyPage(scope, null, page(4, "first", listOf(1, 2), listOf(upsert))))
            assertTrue(inbox.entries(other).isEmpty())
        }
        ShortNoteInbox(context, storageId).use { inbox ->
            assertEquals(listOf(upsert), inbox.entries(scope))
            assertEquals(ShortNoteInboxCheckpoint(2, 4, 4, "second"),
                inbox.applyPage(scope, "first", page(4, "second", listOf(3, 4), listOf(copy, tombstone))))
            assertEquals(listOf(copy, tombstone), inbox.entries(scope))
            assertEquals(conflict, inbox.entries(scope).first().conflict)
            assertNull(inbox.entries(scope).last().note)
            assertThrows(IllegalArgumentException::class.java) {
                inbox.applyPage(scope, "first", page(4, "second", listOf(3, 4), listOf(copy, tombstone)))
            }
        }
        ShortNoteInbox(context, storageId).use { inbox ->
            assertEquals(ShortNoteInboxCheckpoint(2, 4, 4, "second"), inbox.checkpoint(scope))
            assertEquals(listOf(copy, tombstone), inbox.entries(scope))
        }
    }

    @Test fun rejectsInvalidPageAtomicallyAndSeparatesScopes() {
        val upsert = ShortNoteFeedChange(2, noteId, false, note = note)
        ShortNoteInbox(context, storageId).use { inbox ->
            inbox.applyPage(scope, null, page(3, "first", listOf(1, 2), listOf(upsert)))
            assertEquals("SYNC_INVALID_RESPONSE", assertThrows(IllegalStateException::class.java) {
                inbox.applyPage(scope, "first", page(3, "second", listOf(3), listOf(
                    ShortNoteFeedChange(3, conflictId, false, conflict = conflict), upsert,
                )))
            }.message)
            assertEquals(ShortNoteInboxCheckpoint(2, 3, 2, "first"), inbox.checkpoint(scope))
            assertEquals(listOf(upsert), inbox.entries(scope))
            assertEquals(ShortNoteInboxCheckpoint(2, 0, 0, "other"),
                inbox.applyPage(other, null, page(0, "other", emptyList())))
            assertTrue(inbox.entries(other).isEmpty())
            assertEquals("SYNC_INVALID_RESPONSE", assertThrows(IllegalStateException::class.java) {
                inbox.applyPage(scope, "first", page(3, "second", listOf(3), epoch = 3))
            }.message)
        }
    }

    @Test fun conflictAndNoteWithSameEntityIdSurviveTombstone() {
        val copy = ShortNoteFeedChange(1, noteId, false, conflict = conflict)
        val upsert = ShortNoteFeedChange(2, noteId, false, note = note)
        val tombstone = ShortNoteFeedChange(3, noteId, true)
        ShortNoteInbox(context, storageId).use { inbox ->
            inbox.applyPage(scope, null, page(3, "first", listOf(1, 2), listOf(copy, upsert)))
            assertEquals(listOf(copy, upsert), inbox.entries(scope))
            inbox.applyPage(scope, "first", page(3, "second", listOf(3), listOf(tombstone)))
            assertEquals(listOf(copy, tombstone), inbox.entries(scope))
            assertEquals(listOf(copy), inbox.recentConflicts(scope))
        }
    }

    @Test fun conflictLookupReturnsOnlyNewestHundredInScope() {
        val copies = (1L..101L).map { revision ->
            ShortNoteFeedChange(revision, UUID.randomUUID().toString(), false, conflict = conflict)
        }
        ShortNoteInbox(context, storageId).use { inbox ->
            inbox.applyPage(scope, null, page(101, "first", (1L..100L).toList(), copies.take(100)))
            inbox.applyPage(scope, "first", page(101, "second", listOf(101), copies.takeLast(1)))
            assertEquals((101L downTo 2L).toList(), inbox.recentConflicts(scope).map { it.revision })
            assertTrue(inbox.recentConflicts(other).isEmpty())
        }
    }

    @Test fun labCoordinatorViewsSavedCopyAndRequiresCredentialBeforePull() {
        assumeTrue(BuildConfig.ENABLE_SYNC_LAB)
        val labScope = ProgressCredentialScope.loopbackLab(
            "http://127.0.0.1:45678", scope.sessionId, scope.deviceId,
        )
        val copy = ShortNoteFeedChange(1, conflictId, false, conflict = conflict)
        val libraryName = "$storageId-library.db"
        val credentials = ProgressCredentialStore(context, storageId)
        try {
            ProgressLabCoordinator(
                LocalLibrary(context, libraryName, File(context.cacheDir, storageId)),
                ProgressOutbox(context, storageId), credentials, ShortNoteInbox(context, storageId),
            ).use { coordinator ->
                ShortNoteInbox(context, storageId).use { inbox ->
                    inbox.applyPage(labScope, null, page(1, "first", listOf(1), listOf(copy)))
                }
                val display = coordinator.savedConflicts(labScope)
                assertTrue(display.contains("private memo"))
                assertTrue(display.contains(conflict.sourceDeviceId))
                assertTrue(display.contains(conflict.clientCreatedAt))
                assertTrue(display.contains(conflict.note.anchor.documentVersionHash))
                assertEquals("AUTH_REQUIRED", assertThrows(ProgressHttpRejected::class.java) {
                    coordinator.pullNotePage(labScope)
                }.code)
            }
        } finally {
            credentials.delete()
            context.deleteDatabase(libraryName)
            context.deleteDatabase("progress-outbox-$storageId.db")
        }
    }
}
