package reader.windows.sync

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import reader.windows.local.LocalLibrary
import reader.windows.local.Storage
import reader.windows.local.rows
import java.io.IOException
import java.util.UUID
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LostAcknowledgementReplayTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun committedPushWithLostAcknowledgementReplaysPersistedOperationAfterReopen() {
        exerciseLostAcknowledgement(replayConflicts = false)
    }

    @Test fun conflictingReplayKeepsTheCommittedButUnconfirmedOperationBlocked() {
        exerciseLostAcknowledgement(replayConflicts = true)
    }

    private fun exerciseLostAcknowledgement(replayConflicts: Boolean) {
        val database = folder.root.toPath().resolve("reader.sqlite")
        val library = LocalLibrary(database)
        val document = library.import(folder.root.toPath().resolve("doc.txt").apply {
            writeText("First paragraph\n\nSecond paragraph")
        })
        assertTrue(library.processNext())
        library.savePosition(document.id, document.version, 0)

        val device = UUID.randomUUID()
        val scope = "fake/${UUID.randomUUID()}/$device"
        val server = CommittedThenLostServer(replayConflicts)
        val initial = ProgressSync(database, scope, device, server)
        assertEquals(0L, initial.pull().checkpoint.revision)
        val queued = initial.queue(document.id, 0)
        val persistedBody = Storage(database).read { connection ->
            connection.rows("SELECT body FROM progress_outbox WHERE id=?", queued.id) { getString(1) }.single()
        }
        val operation = ObjectMapper().readTree(persistedBody).at("/operations/0")
        assertEquals(queued.id, operation.path("operationId").asText())
        assertEquals(document.version, operation.at("/payload/documentVersionHash").asText())
        assertEquals(50, operation.at("/payload/progressPercent").intValue())

        assertFailsWith<IOException> { initial.push(queued.id) }
        assertEquals(1L, server.revision)
        assertEquals(queued.id to persistedBody, server.requests.single())
        assertEquals(queued, initial.outbox().single())

        val reopened = ProgressSync(database, scope, device, server)
        assertEquals(queued, reopened.outbox().single())
        val replayed = reopened.push(queued.id)
        assertEquals(listOf(queued.id to persistedBody, queued.id to persistedBody), server.requests)
        assertEquals(1L, server.revision)
        assertEquals(0, library.position(document.id)?.ordinal)

        if (replayConflicts) {
            assertEquals("BLOCKED", replayed.status)
            assertEquals("REVISION_CONFLICT", replayed.error)
            assertNull(replayed.confirmed)
            assertEquals(replayed, reopened.outbox().single())
            assertEquals(replayed, reopened.push(queued.id))
        } else {
            assertEquals("ACKED", replayed.status)
            assertEquals(1L, replayed.confirmed)
            assertNull(replayed.error)
            assertEquals(replayed, reopened.outbox().single())
            assertEquals(replayed, reopened.push(queued.id))
        }
        assertEquals(2, server.requests.size)
    }

    private class CommittedThenLostServer(private val replayConflicts: Boolean) : ProgressRemote {
        private val mapper = ObjectMapper()
        private val committed = mutableMapOf<String, String>()
        val requests = mutableListOf<Pair<String, String>>()
        val revision: Long get() = committed.size.toLong()

        override fun validateSession() = Unit

        override fun pull(cursor: String?) = ProgressBatch(Checkpoint(1, 0, "initial"), emptyList())

        override fun push(id: String, body: String): Long {
            requests += id to body
            val request = mapper.readTree(body)
            assertEquals(id, request.at("/operations/0/operationId").asText())
            assertEquals(1L, request.path("syncEpoch").longValue())
            assertEquals(0L, request.path("baseRevision").longValue())
            assertEquals(0L, request.at("/operations/0/baseRevision").longValue())
            val prior = committed[id]
            if (prior != null) {
                assertEquals(prior, body)
                if (replayConflicts) throw SyncRejected("REVISION_CONFLICT", true)
                return 1L
            }
            assertTrue(committed.isEmpty())
            committed[id] = body
            throw IOException("response lost after server commit")
        }
    }
}
