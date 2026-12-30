package reader.windows.sync

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import reader.windows.local.LocalLibrary
import java.util.UUID
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class TwoClientProgressSyncTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun independentClientsResolveARevisionRaceAndObserveDeletionWithoutMovingLocalPositions() {
        val root = folder.root.toPath()
        val firstLibrary = LocalLibrary(root.resolve("first.sqlite"))
        val secondLibrary = LocalLibrary(root.resolve("second.sqlite"))
        val contents = "First paragraph\n\nSecond paragraph"
        val firstDocument = firstLibrary.import(root.resolve("first.txt").apply { writeText(contents) })
        val secondDocument = secondLibrary.import(root.resolve("second.txt").apply { writeText(contents) })
        assertTrue(firstLibrary.processNext())
        assertTrue(secondLibrary.processNext())
        assertEquals(firstDocument.version, secondDocument.version)
        firstLibrary.savePosition(firstDocument.id, firstDocument.version, 0)
        secondLibrary.savePosition(secondDocument.id, secondDocument.version, 1)

        val fakeGateway = FakeSharedGateway()
        val firstDevice = UUID.randomUUID()
        val secondDevice = UUID.randomUUID()
        val firstSession = UUID.randomUUID()
        val secondSession = UUID.randomUUID()
        assertNotEquals(firstDevice, secondDevice)
        assertNotEquals(firstSession, secondSession)
        val first = ProgressSync(root.resolve("first.sqlite"), "fake/$firstSession/$firstDevice",
            firstDevice, fakeGateway.client(firstDevice))
        val second = ProgressSync(root.resolve("second.sqlite"), "fake/$secondSession/$secondDevice",
            secondDevice, fakeGateway.client(secondDevice))
        val entity = progressEntity(firstDocument.version)

        assertEquals(0L, first.pull().checkpoint.revision)
        assertEquals(0L, second.pull().checkpoint.revision)
        val stale = first.queue(firstDocument.id, 0)
        val winner = second.queue(secondDocument.id, 0)
        assertEquals("ACKED", second.push(winner.id).status)
        assertEquals(RemoteProgress(entity, 1, firstDocument.version, 100, false), fakeGateway.latest(entity))

        val blocked = first.push(stale.id)
        assertEquals("BLOCKED", blocked.status)
        assertEquals("REVISION_CONFLICT", blocked.error)
        assertEquals(1L, fakeGateway.revision)
        assertEquals(1L, first.pull().checkpoint.revision)
        assertEquals(100, first.observed().single().percent)
        assertEquals(0, firstLibrary.position(firstDocument.id)?.ordinal)
        val preview = first.resolution(stale.id)
        assertEquals(50, preview.localPercent)
        assertEquals(100, preview.remotePercent)
        val attemptsBeforeResolve = fakeGateway.pushAttempts
        val requeued = first.resolve(stale.id, preview)
        assertEquals("QUEUED", requeued.status)
        assertNotEquals(stale.id, requeued.id)
        assertEquals(listOf("DISCARDED", "QUEUED"), first.outbox().map { it.status })
        assertEquals(attemptsBeforeResolve, fakeGateway.pushAttempts)
        assertEquals(0, firstLibrary.position(firstDocument.id)?.ordinal)

        assertEquals("ACKED", first.push(requeued.id).status)
        assertEquals(2L, second.pull().checkpoint.revision)
        assertEquals(RemoteProgress(entity, 2, firstDocument.version, 50, false), second.observed().single())
        assertEquals(1, secondLibrary.position(secondDocument.id)?.ordinal)
        assertEquals(0, firstLibrary.position(firstDocument.id)?.ordinal)

        fakeGateway.delete(entity)
        first.pull()
        second.pull()
        assertEquals(RemoteProgress(entity, 3, firstDocument.version, null, true), first.observed().single())
        assertEquals(first.observed(), second.observed())
        assertEquals("SYNC_REMOTE_PROGRESS_DELETED",
            assertFailsWith<IllegalArgumentException> { first.queue(firstDocument.id, 3) }.message)
        assertEquals("SYNC_REMOTE_PROGRESS_DELETED",
            assertFailsWith<IllegalArgumentException> { second.queue(secondDocument.id, 3) }.message)
        assertEquals(0, firstLibrary.position(firstDocument.id)?.ordinal)
        assertEquals(1, secondLibrary.position(secondDocument.id)?.ordinal)
    }

    private class FakeSharedGateway {
        private val mapper = ObjectMapper()
        private val history = mutableListOf<RemoteProgress>()
        val revision: Long get() = history.size.toLong()
        var pushAttempts = 0
            private set

        fun latest(entity: String): RemoteProgress? = history.lastOrNull { it.entityId == entity }

        fun client(device: UUID): ProgressRemote = object : ProgressRemote {
            override fun validateSession() = Unit

            override fun pull(cursor: String?): ProgressBatch {
                val consumed = cursor?.removePrefix("revision-")?.toLong() ?: 0L
                require(consumed in 0..revision)
                return ProgressBatch(Checkpoint(1, revision, "revision-$revision"), history.drop(consumed.toInt()))
            }

            override fun push(id: String, body: String): Long {
                pushAttempts++
                val request = mapper.readTree(body)
                val operation = request.path("operations")[0]
                check(request.path("deviceId").asText() == device.toString())
                check(operation.path("operationId").asText() == id)
                check(request.path("syncEpoch").asLong() == 1L)
                val entity = operation.path("entityId").asText()
                val current = latest(entity)
                if (operation.path("baseRevision").asLong() != (current?.revision ?: 0L) ||
                    current?.deleted == true) throw SyncRejected("REVISION_CONFLICT", true)
                val payload = operation.path("payload")
                history += RemoteProgress(entity, revision + 1, payload.path("documentVersionHash").asText(),
                    payload.path("progressPercent").asInt(), false)
                return revision
            }
        }

        fun delete(entity: String) {
            check(latest(entity) != null)
            history += RemoteProgress(entity, revision + 1, null, null, true)
        }
    }
}
