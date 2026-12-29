package reader.windows.sync

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import reader.windows.local.LocalLibrary
import reader.windows.local.Storage
import reader.windows.local.execute
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProgressSyncTest {
    @get:Rule val folder = TemporaryFolder()
    private val root: Path get() = folder.root.toPath()
    private val database: Path get() = root.resolve("reader.db")
    private val device = UUID.randomUUID()
    private val mapper = ObjectMapper()

    @Test fun migratesKeepsReadingStateAndReplaysTheIdenticalPayloadAfterRestart() {
        val library = LocalLibrary(database)
        val document = library.import(root.resolve("secret-file.txt").apply { writeText("Private source\n\nAnother block") })
        assertTrue(library.processNext())
        library.savePosition(document.id, document.version, 0)
        library.saveNote(document.id, document.version, 0, "Private note")
        Storage(database).write { db ->
            listOf("progress_outbox", "remote_progress", "progress_checkpoint").forEach { db.execute("DROP TABLE $it") }
            db.execute("PRAGMA user_version = 1")
        }
        val remote = Stub()
        val sync = ProgressSync(database, "gateway/session-1", device, remote)
        assertFailsWith<IllegalArgumentException> { sync.queue(document.id, 0) }
        sync.pull()
        val queued = sync.queue(document.id, 0)
        assertEquals("QUEUED", queued.status)
        assertEquals(0, remote.requests.size)
        remote.loseResponse = true
        assertFailsWith<IOException> { sync.push(queued.id) }
        val restarted = ProgressSync(database, "gateway/session-1", device, remote)
        assertEquals("QUEUED", restarted.outbox().single().status)
        remote.loseResponse = false
        assertEquals("ACKED", restarted.push(queued.id).status)
        assertEquals(listOf(queued.id, queued.id), remote.requests.map { it.first })
        assertEquals(1, remote.requests.map { it.second }.distinct().size)
        val body = remote.requests.first().second
        assertTrue(listOf("secret-file", "Private source", "Private note", document.id).none(body::contains))
        val payload = mapper.readTree(body).at("/operations/0/payload")
        assertEquals(setOf("documentVersionHash", "progressPercent"), payload.fieldNames().asSequence().toSet())
        assertEquals(50, payload.path("progressPercent").intValue())
        assertEquals("Private note", library.notes(document.id).single().text)
        assertEquals(0, library.position(document.id)?.ordinal)
        assertTrue(ProgressSync(database, "gateway/session-2", device, remote).outbox().isEmpty())
    }

    @Test fun blocksConflictsAndNeverSendsAQueuedVersionThatIsNoLongerCurrent() {
        val library = LocalLibrary(database)
        val source = root.resolve("doc.txt").apply { writeText("First\n\nSecond") }
        val document = library.import(source)
        assertTrue(library.processNext())
        library.savePosition(document.id, document.version, 0)
        val remote = Stub()
        val sync = ProgressSync(database, "gateway/session", device, remote)
        sync.pull()
        val original = sync.queue(document.id, 0)
        remote.conflict = true
        assertEquals("BLOCKED", sync.push(original.id).status)
        assertEquals("REVISION_CONFLICT", sync.push(original.id).error)
        assertEquals(1, remote.requests.size)
        assertEquals("DISCARDED", sync.discard(original.id).status)
        remote.batch = ProgressBatch(Checkpoint(1, 3, "page-3"),
            listOf(RemoteProgress(progressEntity(document.version), 3, document.version, 100, false)))
        sync.pull()
        assertEquals(100, sync.observed().single().percent)
        assertEquals(0, library.position(document.id)?.ordinal)
        assertFailsWith<IllegalArgumentException> { sync.queue(document.id, 0) }
        val queued = sync.queue(document.id, 3)
        source.writeText("New version")
        library.import(source, document.id)
        assertFailsWith<IllegalArgumentException> { sync.push(queued.id) }
        assertEquals(1, remote.requests.size)
        assertTrue(library.position(document.id)?.stale == true)
    }

    @Test fun checksServerSessionBeforeTransferAndKeepsPullCursorOnEpochChange() {
        assertFailsWith<IllegalArgumentException> {
            ProgressHttp(URI("https://example.invalid"), "t".repeat(43), UUID.randomUUID(), device)
        }
        val session = UUID.randomUUID()
        val requests = mutableListOf<String>()
        var matching = false
        var epoch = 1
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/") { exchange ->
            requests += exchange.requestURI.toString()
            val body = when (exchange.requestURI.path) {
                "/api/v1/session/current" -> """{"sessionId":"${if (matching) session else UUID.randomUUID()}","deviceId":"$device"}"""
                "/api/v1/sync/pull" -> """{"syncEpoch":$epoch,"serverRevision":0,"nextCursor":"epoch-$epoch&cursor","changes":[]}"""
                else -> "{}"
            }.encodeToByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val remote = ProgressHttp(URI("http://127.0.0.1:${server.address.port}"), "t".repeat(43), session, device)
            val sync = ProgressSync(database, remote.scope, device, remote)
            assertFailsWith<IllegalStateException> { sync.pull() }
            assertEquals(listOf("/api/v1/session/current"), requests.toList())
            matching = true
            sync.pull()
            epoch = 2
            assertFailsWith<IllegalStateException> { sync.pull() }
            assertFailsWith<IllegalStateException> { sync.pull() }
            assertEquals(2, requests.count { it.endsWith("cursor=epoch-1%26cursor") })
            assertFalse(requests.any { it.endsWith("cursor=epoch-2%26cursor") })
        } finally {
            server.stop(0)
        }
    }

    @Test fun preservesLocalReadingStateAndDoesNotRecreateObservedRemoteDeletion() {
        val library = LocalLibrary(database)
        val document = library.import(root.resolve("doc.txt").apply { writeText("First\n\nSecond") })
        assertTrue(library.processNext())
        library.savePosition(document.id, document.version, 0)
        library.saveNote(document.id, document.version, 0, "Local note")
        val entity = progressEntity(document.version)
        val remote = Stub()
        remote.batch = ProgressBatch(Checkpoint(1, 1, "first"),
            listOf(RemoteProgress(entity, 1, document.version, 100, false)))
        val sync = ProgressSync(database, "gateway/session", device, remote)
        sync.pull()
        val queued = sync.queue(document.id, 1)

        remote.batch = ProgressBatch(Checkpoint(1, 2, "deleted"),
            listOf(RemoteProgress(entity, 2, null, null, true)))
        sync.pull()
        val restarted = ProgressSync(database, "gateway/session", device, remote)
        assertEquals(RemoteProgress(entity, 2, document.version, null, true), restarted.observed().single())
        assertEquals("SYNC_REMOTE_PROGRESS_DELETED", restarted.push(queued.id).error)
        assertEquals("BLOCKED", restarted.outbox().single().status)
        assertEquals("DISCARDED", restarted.discard(queued.id).status)
        val rejected = assertFailsWith<IllegalArgumentException> { restarted.queue(document.id, 2) }
        assertEquals("SYNC_REMOTE_PROGRESS_DELETED", rejected.message)
        assertTrue(remote.requests.isEmpty())
        assertEquals(0, library.position(document.id)?.ordinal)
        assertEquals("Local note", library.notes(document.id).single().text)
    }

    private class Stub : ProgressRemote {
        var batch = ProgressBatch(Checkpoint(1, 0, "first"), emptyList())
        var loseResponse = false
        var conflict = false
        val requests = mutableListOf<Pair<String, String>>()
        override fun validateSession() = Unit
        override fun pull(cursor: String?) = batch
        override fun push(id: String, body: String): Long {
            requests += id to body
            if (loseResponse) throw IOException("lost response")
            if (conflict) throw SyncRejected("REVISION_CONFLICT", true)
            return 1L
        }
    }
}
