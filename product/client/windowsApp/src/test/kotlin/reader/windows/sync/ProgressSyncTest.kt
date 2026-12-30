package reader.windows.sync

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import reader.windows.local.LocalLibrary
import reader.windows.local.Storage
import reader.windows.local.execute
import reader.windows.local.rows
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
            listOf(RemoteProgress(progressEntity(document.version), 3, document.version, 100, false)), listOf(1, 2, 3))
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

    @Test fun inspectsBlockedProgressLocallyWithoutChangingTheQueueOrReadingPosition() {
        val library = LocalLibrary(database)
        val source = root.resolve("doc.txt").apply { writeText("First\n\nSecond") }
        val document = library.import(source)
        assertTrue(library.processNext())
        library.savePosition(document.id, document.version, 0)
        val remote = Stub()
        val scope = "gateway/session"
        val sync = ProgressSync(database, scope, device, remote)
        sync.pull()
        val queued = sync.queue(document.id, 0)
        assertNull(sync.inspect(queued.id).lastObserved)

        remote.conflict = true
        val blocked = sync.push(queued.id)
        val observed = RemoteProgress(progressEntity(document.version), 1, document.version, 100, false)
        remote.batch = ProgressBatch(Checkpoint(1, 1, "page-1"), listOf(observed))
        sync.pull()
        remote.validationFailure = IllegalStateException("must not call remote")
        remote.onPull = { error("must not pull") }

        assertEquals(ProgressInspection(blocked, 50, 0, true, observed), sync.inspect(queued.id))
        assertTrue(sync.activeDiagnostics().single().guidance.contains("REVISION_CONFLICT"))
        assertTrue(sync.activeDiagnostics().single().guidance.contains("resolve ${queued.id}"))
        val anotherScope = ProgressSync(database, "gateway/other-session", device, remote)
        assertEquals("SYNC_OPERATION_NOT_FOUND", assertFailsWith<IllegalArgumentException> {
            anotherScope.inspect(queued.id)
        }.message)
        assertEquals(blocked, sync.outbox().single())
        assertEquals(0, library.position(document.id)?.ordinal)
        source.writeText("Replacement version")
        library.import(source, document.id)
        assertFalse(sync.inspect(queued.id).currentLocalVersion)
        assertTrue(sync.activeDiagnostics().single().guidance.contains("SYNC_LOCAL_VERSION_CHANGED"))
        assertEquals(1, remote.requests.size)
    }

    @Test fun diagnosesStaleQueuedVersionsLocallyWithoutDiscardingOrSending() {
        val library = LocalLibrary(database)
        val source = root.resolve("doc.txt").apply { writeText("First\n\nSecond") }
        val document = library.import(source)
        assertTrue(library.processNext())
        library.savePosition(document.id, document.version, 0)
        val remote = Stub()
        val sync = ProgressSync(database, "gateway/session", device, remote)
        sync.pull()
        val queued = sync.queue(document.id, 0)
        remote.validationFailure = IllegalStateException("must not call remote")
        assertTrue(sync.activeDiagnostics().single().guidance.contains("QUEUED"))

        source.writeText("Replacement version")
        library.import(source, document.id)
        val diagnostic = sync.activeDiagnostics().single()
        assertEquals(queued, diagnostic.inspection.operation)
        assertFalse(diagnostic.inspection.currentLocalVersion)
        assertTrue(diagnostic.guidance.contains("SYNC_LOCAL_VERSION_CHANGED"))
        assertTrue(diagnostic.guidance.contains("discard explicitly"))
        assertEquals(listOf(queued), sync.outbox())
        assertTrue(remote.requests.isEmpty())
    }

    @Test fun explicitlyResolvesOnlyToANewLocalOperationWithoutSendingOrChangingPosition() {
        val library = LocalLibrary(database)
        val document = library.import(root.resolve("doc.txt").apply { writeText("First\n\nSecond") })
        assertTrue(library.processNext())
        library.savePosition(document.id, document.version, 0)
        val remote = Stub()
        val sync = ProgressSync(database, "gateway/session", device, remote)
        sync.pull()
        val old = sync.queue(document.id, 0)
        remote.conflict = true
        assertEquals("BLOCKED", sync.push(old.id).status)
        remote.batch = ProgressBatch(Checkpoint(1, 1, "page-1"),
            listOf(RemoteProgress(progressEntity(document.version), 1, document.version, 100, false)))
        sync.pull()
        remote.validationFailure = IllegalStateException("no HTTP allowed")
        remote.onPull = { error("no pull allowed") }

        val preview = sync.resolution(old.id)
        assertEquals(50, preview.localPercent)
        assertEquals(100, preview.remotePercent)
        val fresh = sync.resolve(old.id, preview)
        assertEquals("QUEUED", fresh.status)
        assertTrue(old.id != fresh.id)
        assertEquals(listOf("DISCARDED", "QUEUED"), sync.outbox().map { it.status })
        assertEquals(1, remote.requests.size)
        assertEquals(0, library.position(document.id)?.ordinal)
        val body = mapper.readTree(Storage(database).read { db ->
            db.rows("SELECT body FROM progress_outbox WHERE id=?", fresh.id) { getString(1) }.single()
        })
        assertEquals(fresh.id, body.at("/operations/0/operationId").asText())
        assertEquals(1, body.at("/operations/0/baseRevision").intValue())
        assertEquals(1, body.path("baseRevision").intValue())
        assertEquals(50, body.at("/operations/0/payload/progressPercent").intValue())
        assertEquals("SYNC_NOT_REVISION_CONFLICT", assertFailsWith<IllegalArgumentException> {
            sync.resolve(old.id, preview)
        }.message)
    }

    @Test fun refusesResolutionWithoutNewerValidObservationOrOnSnapshotDrift() {
        val library = LocalLibrary(database)
        val document = library.import(root.resolve("doc.txt").apply { writeText("First\n\nSecond") })
        assertTrue(library.processNext())
        library.savePosition(document.id, document.version, 0)
        val remote = Stub()
        val sync = ProgressSync(database, "gateway/session", device, remote)
        sync.pull()
        val old = sync.queue(document.id, 0)
        assertEquals("SYNC_NOT_REVISION_CONFLICT", assertFailsWith<IllegalArgumentException> {
            sync.resolution(old.id)
        }.message)
        remote.conflict = true
        sync.push(old.id)
        assertEquals("SYNC_NEWER_PROGRESS_REQUIRED", assertFailsWith<IllegalArgumentException> {
            sync.resolution(old.id)
        }.message)
        remote.batch = ProgressBatch(Checkpoint(1, 1, "page-1"),
            listOf(RemoteProgress(progressEntity(document.version), 1, document.version, 80, false)))
        sync.pull()
        val preview = sync.resolution(old.id)
        library.savePosition(document.id, document.version, 1)
        assertEquals("SYNC_RESOLUTION_CHANGED", assertFailsWith<IllegalArgumentException> {
            sync.resolve(old.id, preview)
        }.message)
        library.savePosition(document.id, document.version, 0)
        Storage(database).write { db ->
            db.execute("UPDATE remote_progress SET revision=2 WHERE scope=?", "gateway/session")
        }
        assertEquals("SYNC_RESOLUTION_CHANGED", assertFailsWith<IllegalArgumentException> {
            sync.resolve(old.id, preview)
        }.message)
        Storage(database).write { db ->
            db.execute("UPDATE remote_progress SET revision=1,deleted=1 WHERE scope=?", "gateway/session")
        }
        assertEquals("SYNC_REMOTE_PROGRESS_DELETED", assertFailsWith<IllegalArgumentException> {
            sync.resolution(old.id)
        }.message)
        Storage(database).write { db ->
            db.execute("UPDATE remote_progress SET deleted=0 WHERE scope=?", "gateway/session")
            db.execute("UPDATE progress_checkpoint SET epoch=2 WHERE scope=?", "gateway/session")
        }
        assertEquals("SYNC_EPOCH_CHANGED", assertFailsWith<IllegalArgumentException> {
            sync.resolution(old.id)
        }.message)
        assertEquals(listOf("BLOCKED"), sync.outbox().map { it.status })
        assertEquals(1, remote.requests.size)
    }

    @Test fun refusesActiveSiblingAndRollsBackIfNewQueueInsertFails() {
        val library = LocalLibrary(database)
        val document = library.import(root.resolve("doc.txt").apply { writeText("First\n\nSecond") })
        assertTrue(library.processNext())
        library.savePosition(document.id, document.version, 0)
        val remote = Stub()
        val sync = ProgressSync(database, "gateway/session", device, remote)
        sync.pull()
        val old = sync.queue(document.id, 0)
        remote.conflict = true
        sync.push(old.id)
        remote.batch = ProgressBatch(Checkpoint(1, 1, "page-1"),
            listOf(RemoteProgress(progressEntity(document.version), 1, document.version, 80, false)))
        sync.pull()
        Storage(database).write { db ->
            db.execute("""INSERT INTO progress_outbox(id,scope,document_id,version_hash,entity_id,status,body)
                VALUES('sibling','gateway/session',?,?,?,'QUEUED','{}')""",
                document.id, document.version, UUID.randomUUID().toString())
        }
        assertEquals("SYNC_OPERATION_ALREADY_ACTIVE", assertFailsWith<IllegalArgumentException> {
            sync.resolution(old.id)
        }.message)
        Storage(database).write { db -> db.execute("DELETE FROM progress_outbox WHERE id='sibling'") }
        val preview = sync.resolution(old.id)
        Storage(database).write { db ->
            db.execute("""CREATE TRIGGER fail_requeue BEFORE INSERT ON progress_outbox
                BEGIN SELECT RAISE(ABORT, 'fail requeue'); END""")
        }
        assertFailsWith<java.sql.SQLException> { sync.resolve(old.id, preview) }
        assertEquals(listOf("BLOCKED"), sync.outbox().map { it.status })
        assertEquals(1, remote.requests.size)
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

    @Test fun preservesTheQueueAndLocalStateWhileTheGatewayClosesSync() {
        val library = LocalLibrary(database)
        val document = library.import(root.resolve("doc.txt").apply { writeText("First\n\nSecond") })
        assertTrue(library.processNext())
        library.savePosition(document.id, document.version, 0)
        library.saveNote(document.id, document.version, 0, "Local note")
        val session = UUID.randomUUID()
        val unavailable = AtomicBoolean()
        val requests = ConcurrentLinkedQueue<String>()
        val entity = progressEntity(document.version)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/") { exchange ->
            exchange.use {
                requests += exchange.requestURI.toString()
                exchange.requestBody.readAllBytes()
                val (status, body) = when {
                    exchange.requestURI.path == "/api/v1/session/current" ->
                        200 to """{"sessionId":"$session","deviceId":"$device"}"""
                    unavailable.get() -> 503 to """{"code":"SYNC_UNAVAILABLE","retryable":false}"""
                    else -> 200 to """{"syncEpoch":1,"serverRevision":1,"nextCursor":"before-recovery","changes":[
                        {"revision":1,"entityType":"READING_PROGRESS","entityId":"$entity","deleted":false,
                         "payload":{"documentVersionHash":"${document.version}","progressPercent":80}}]}"""
                }
                val bytes = body.encodeToByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
        server.start()
        try {
            val remote = ProgressHttp(URI("http://127.0.0.1:${server.address.port}"), "t".repeat(43), session, device)
            val sync = ProgressSync(database, remote.scope, device, remote)
            sync.pull()
            val queued = sync.queue(document.id, 1)
            val beforeRecovery = sync.observed()
            unavailable.set(true)
            val push = assertFailsWith<SyncRejected> { sync.push(queued.id) }
            assertEquals("SYNC_UNAVAILABLE", push.code)
            assertFalse(push.conflict)
            assertEquals("SYNC_UNAVAILABLE", assertFailsWith<SyncRejected> { sync.pull() }.code)
            val restarted = ProgressSync(database, remote.scope, device, remote)
            assertEquals(queued, restarted.outbox().single())
            assertEquals(beforeRecovery, restarted.observed())
            assertEquals("SYNC_UNAVAILABLE", assertFailsWith<SyncRejected> { restarted.pull() }.code)
            assertEquals(2, requests.count { it.endsWith("cursor=before-recovery") })
            assertEquals(0, library.position(document.id)?.ordinal)
            assertEquals("Local note", library.notes(document.id).single().text)
        } finally {
            server.stop(0)
        }
    }

    @Test fun replaysAnUnconfirmedHttpPushWithoutSkippingUnseenPullChanges() {
        val library = LocalLibrary(database)
        val document = library.import(root.resolve("doc.txt").apply { writeText("First\n\nSecond") })
        assertTrue(library.processNext())
        library.savePosition(document.id, document.version, 0)
        val session = UUID.randomUUID()
        val otherNote = UUID.randomUUID()
        val pushes = ConcurrentLinkedQueue<Pair<String, String>>()
        val pullQueries = ConcurrentLinkedQueue<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/") { exchange ->
            exchange.use {
                val response = when (exchange.requestURI.path) {
                    "/api/v1/session/current" -> """{"sessionId":"$session","deviceId":"$device"}"""
                    "/api/v1/sync/push" -> {
                        val id = exchange.requestHeaders.getFirst("Idempotency-Key")
                        pushes += id to exchange.requestBody.readAllBytes().decodeToString()
                        val operation = if (pushes.size == 1) UUID.randomUUID().toString() else id
                        """{"operationResults":[{"operationId":"$operation","revision":3}],
                            "confirmedRevision":3,"nextCursor":"push-ack"}"""
                    }
                    "/api/v1/sync/pull" -> {
                        pullQueries += exchange.requestURI.rawQuery
                        if (pullQueries.size == 1) {
                            """{"syncEpoch":1,"serverRevision":1,"nextCursor":"pull-1","changes":[
                                {"revision":1,"entityType":"SHORT_NOTE","entityId":"$otherNote","deleted":false,
                                 "payload":{"documentVersionHash":"${document.version}","text":"Initial synthetic note"}}]}"""
                        } else {
                            """{"syncEpoch":1,"serverRevision":3,"nextCursor":"pull-3","changes":[
                                {"revision":2,"entityType":"SHORT_NOTE","entityId":"$otherNote","deleted":false,
                                 "payload":{"documentVersionHash":"${document.version}","text":"Synthetic note"}},
                                {"revision":3,"entityType":"READING_PROGRESS","entityId":"${progressEntity(document.version)}",
                                 "deleted":false,"payload":{"documentVersionHash":"${document.version}","progressPercent":50}}]}"""
                        }
                    }
                    else -> error("Unexpected sync request")
                }.encodeToByteArray()
                exchange.sendResponseHeaders(200, response.size.toLong())
                exchange.responseBody.use { it.write(response) }
            }
        }
        server.start()
        try {
            fun open(): ProgressSync {
                val remote = ProgressHttp(URI("http://127.0.0.1:${server.address.port}"), "t".repeat(43), session, device)
                return ProgressSync(database, remote.scope, device, remote)
            }
            val initial = open()
            initial.pull()
            val queued = initial.queue(document.id, 0)
            assertEquals("SYNC_INVALID_RESPONSE", assertFailsWith<IllegalStateException> { initial.push(queued.id) }.message)
            val restarted = open()
            assertEquals(queued, restarted.outbox().single())
            assertTrue(restarted.observed().isEmpty())
            val confirmed = restarted.push(queued.id)
            assertEquals("ACKED", confirmed.status)
            assertEquals(3L, confirmed.confirmed)
            assertEquals(confirmed, restarted.push(queued.id))
            assertEquals(listOf(queued.id, queued.id), pushes.map { it.first })
            assertEquals(1, pushes.map { it.second }.distinct().size)
            assertEquals(listOf(2L, 3L), restarted.pull().revisions)
            assertEquals(listOf("limit=100", "limit=100&cursor=pull-1"), pullQueries.toList())
            assertEquals(50, restarted.observed().single().percent)
        } finally {
            server.stop(0)
        }
    }

    @Test fun rejectsMalformedPullPagesWithoutAdvancingTheCheckpoint() {
        val session = UUID.randomUUID()
        val requests = ConcurrentLinkedQueue<String>()
        val page = AtomicReference<List<Long>>(listOf(1))
        val nextCursor = AtomicReference("pull-1")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/") { exchange ->
            exchange.use {
                val body = if (exchange.requestURI.path == "/api/v1/session/current") {
                    """{"sessionId":"$session","deviceId":"$device"}"""
                } else {
                    requests += exchange.requestURI.rawQuery
                    val changes = page.get().joinToString(",") { revision ->
                        """{"revision":$revision,"entityType":"SHORT_NOTE","entityId":"${UUID.randomUUID()}","deleted":true,"payload":{}}"""
                    }
                    """{"syncEpoch":1,"serverRevision":4,"nextCursor":"${nextCursor.get()}","changes":[$changes]}"""
                }.encodeToByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }
        server.start()
        try {
            val remote = ProgressHttp(URI("http://127.0.0.1:${server.address.port}"), "t".repeat(43), session, device)
            val sync = ProgressSync(database, remote.scope, device, remote)
            assertEquals(listOf(1L), sync.pull().revisions)
            nextCursor.set("never-publish")
            for (invalid in listOf(listOf(2L, 4L), listOf(3L, 2L), listOf(2L, 2L), listOf(4L, 5L),
                listOf(1L, 2L), listOf(3L, 4L), emptyList())) {
                page.set(invalid)
                assertEquals("SYNC_INVALID_RESPONSE", assertFailsWith<IllegalStateException> { sync.pull() }.message)
            }
            page.set(listOf(2, 3, 4))
            nextCursor.set("pull-1")
            assertEquals("SYNC_INVALID_RESPONSE", assertFailsWith<IllegalStateException> { sync.pull() }.message)
            nextCursor.set("pull-4")
            val restarted = ProgressSync(database, remote.scope, device, remote)
            assertEquals(listOf(2L, 3L, 4L), restarted.pull().revisions)
            page.set(emptyList())
            assertTrue(restarted.pull().revisions.isEmpty())
            assertEquals(listOf("limit=100") + List(9) { "limit=100&cursor=pull-1" } + "limit=100&cursor=pull-4",
                requests.toList())
            assertTrue(sync.observed().isEmpty())
        } finally {
            server.stop(0)
        }
    }

    @Test fun migratesLegacyCursorByReplayingFromZeroWithoutOverwritingNewerObservations() {
        val scope = "gateway/session"
        val entity = UUID.randomUUID().toString()
        val previous = Checkpoint(5, 3, "unknown-consumed-revision")
        val older = RemoteProgress(entity, 1, "a".repeat(64), 25, false)
        val tombstone = older.copy(revision = 2, percent = null, deleted = true)
        Storage(database).write { connection ->
            connection.execute("ALTER TABLE progress_checkpoint DROP COLUMN consumed_revision")
            connection.execute("PRAGMA user_version = 2")
            connection.execute("INSERT INTO progress_checkpoint VALUES(?,?,?,?)", scope, previous.epoch, previous.revision, previous.cursor)
            connection.execute("INSERT INTO remote_progress VALUES(?,?,?,?,?,?)", scope, entity, 2, older.version, null, 1)
        }
        val remote = Stub()
        val sync = ProgressSync(database, scope, device, remote)
        remote.onPull = { cursor ->
            assertEquals(null, cursor)
            ProgressBatch(Checkpoint(5, 3, "gap"), emptyList(), listOf(2))
        }
        assertEquals("SYNC_INVALID_RESPONSE", assertFailsWith<IllegalStateException> { sync.pull() }.message)
        Storage(database).read { connection ->
            assertEquals(previous.cursor to null, connection.rows("SELECT cursor,consumed_revision FROM progress_checkpoint") {
                getString(1) to getObject(2)
            }.single())
        }
        assertEquals(listOf(tombstone), sync.observed())

        val missed = RemoteProgress(UUID.randomUUID().toString(), 3, "b".repeat(64), 40, false)
        remote.onPull = { cursor ->
            when (cursor) {
                null -> ProgressBatch(Checkpoint(5, 3, "replayed-1"), listOf(older))
                "replayed-1" -> ProgressBatch(Checkpoint(5, 3, "replayed-3"), listOf(tombstone, missed))
                else -> error("unexpected replay cursor: $cursor")
            }
        }
        assertEquals(listOf(1L), sync.pull().revisions)
        assertEquals(listOf(tombstone), sync.observed())
        val restarted = ProgressSync(database, scope, device, remote)
        assertEquals(listOf(2L, 3L), restarted.pull().revisions)
        assertEquals(listOf(tombstone, missed), restarted.observed())
    }

    @Test fun rebasesThroughPagesIncludingNonProgressChangesAndKeepsLocalState() {
        val library = LocalLibrary(database)
        val document = library.import(root.resolve("doc.txt").apply { writeText("First\n\nSecond") })
        assertTrue(library.processNext())
        library.savePosition(document.id, document.version, 0)
        library.saveNote(document.id, document.version, 0, "Local note")
        val session = UUID.randomUUID()
        val entity = progressEntity(document.version)
        val requests = mutableListOf<String>()
        var newEpoch = false
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/") { exchange ->
            val query = exchange.requestURI.rawQuery.orEmpty()
            requests += "${exchange.requestMethod} ${exchange.requestURI}"
            val body = when (exchange.requestURI.path) {
                "/api/v1/session/current" -> """{"sessionId":"$session","deviceId":"$device"}"""
                "/api/v1/sync/pull" -> when {
                    !newEpoch -> """{"syncEpoch":1,"serverRevision":0,"nextCursor":"old","changes":[]}"""
                    query == "limit=100" -> """{"syncEpoch":2,"serverRevision":3,"nextCursor":"note&1","changes":[
                        {"revision":1,"entityType":"NOTE","payload":{"text":"discard this note"}}]}"""
                    query.endsWith("cursor=note%261") -> """{"syncEpoch":2,"serverRevision":3,"nextCursor":"done","changes":[
                        {"revision":2,"entityType":"READING_PROGRESS","entityId":"$entity","deleted":false,
                         "payload":{"documentVersionHash":"${document.version}","progressPercent":80}},
                        {"revision":3,"entityType":"READING_PROGRESS","entityId":"$entity","deleted":true}]}"""
                    else -> """{"syncEpoch":2,"serverRevision":3,"nextCursor":"done","changes":[]}"""
                }
                else -> "{}"
            }.encodeToByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val remote = ProgressHttp(URI("http://127.0.0.1:${server.address.port}"), "t".repeat(43), session, device)
            val sync = ProgressSync(database, remote.scope, device, remote)
            sync.pull()
            val queued = sync.queue(document.id, 0)
            newEpoch = true
            val countBeforeRefusal = requests.size
            assertEquals("SYNC_REBASE_ACTIVE_OUTBOX", assertFailsWith<IllegalStateException> { sync.rebase() }.message)
            assertEquals(countBeforeRefusal, requests.size)
            sync.discard(queued.id)

            assertEquals(RebaseResult(2, 1), sync.rebase())
            val restarted = ProgressSync(database, remote.scope, device, remote)
            assertEquals(RemoteProgress(entity, 3, document.version, null, true), restarted.observed().single())
            assertEquals("DISCARDED", restarted.outbox().single().status)
            assertEquals(0, library.position(document.id)?.ordinal)
            assertEquals("Local note", library.notes(document.id).single().text)
            assertEquals(2L, restarted.pull().checkpoint.epoch)
            assertTrue(requests.last().endsWith("cursor=done"))
            assertTrue(requests.all { it.startsWith("GET ") })
        } finally {
            server.stop(0)
        }
    }

    @Test fun failedReplayDoesNotReplaceTheOldCheckpointOrDeletion() {
        val entity = UUID.randomUUID().toString()
        val tombstone = RemoteProgress(entity, 2, null, null, true)
        val previous = ProgressBatch(Checkpoint(5, 2, "old"), listOf(tombstone), listOf(1, 2))
        val remote = Stub().also { it.batch = previous }
        val sync = ProgressSync(database, "gateway/session", device, remote)
        sync.pull()

        remote.onPull = { cursor ->
            if (cursor == null) ProgressBatch(Checkpoint(6, 2, "page-one"), emptyList(), listOf(1))
            else throw IOException("second page interrupted")
        }
        assertFailsWith<IOException> { sync.rebase() }
        remote.onPull = { ProgressBatch(Checkpoint(6, 2, "gap"), listOf(tombstone)) }
        assertEquals("SYNC_REPLAY_INCOMPLETE", assertFailsWith<IllegalStateException> { sync.rebase() }.message)
        remote.onPull = { ProgressBatch(Checkpoint(6, 2, "bad-restore"), emptyList(), listOf(1, 2)) }
        assertEquals("SYNC_REPLAY_MISSING_DELETION", assertFailsWith<IllegalStateException> { sync.rebase() }.message)
        remote.onPull = { ProgressBatch(Checkpoint(5, 2, "old"), emptyList()) }
        assertEquals("SYNC_NEW_EPOCH_REQUIRED", assertFailsWith<IllegalStateException> { sync.rebase() }.message)

        assertEquals(listOf(tombstone), sync.observed())
        remote.onPull = { cursor ->
            assertEquals("old", cursor)
            previous.copy(changes = emptyList(), revisions = emptyList())
        }
        assertEquals(previous.checkpoint, sync.pull().checkpoint)
    }

    @Test fun interruptedLaterPageKeepsOldSnapshotAndCheckpointUntilFullRetry() {
        val oldEntity = UUID.randomUUID().toString()
        val newEntity = UUID.randomUUID().toString()
        val oldDeletion = RemoteProgress(oldEntity, 2, null, null, true)
        val newProgress = RemoteProgress(newEntity, 1, "new-version", 75, false)
        val previous = ProgressBatch(Checkpoint(5, 2, "old"), listOf(oldDeletion), listOf(1, 2))
        val firstPage = ProgressBatch(Checkpoint(6, 2, "page-one"), listOf(newProgress))
        val lastPage = ProgressBatch(Checkpoint(6, 2, "complete"), listOf(oldDeletion))
        val remote = Stub().also { it.batch = previous }
        val sync = ProgressSync(database, "gateway/session", device, remote)
        sync.pull()
        fun persistedCheckpoint() = Storage(database).read { connection ->
            connection.rows("SELECT epoch,server_revision,cursor FROM progress_checkpoint WHERE scope=?", "gateway/session") {
                Checkpoint(getLong(1), getLong(2), getString(3))
            }.single()
        }

        var interruptLastPage = true
        val cursors = mutableListOf<String?>()
        remote.onPull = { cursor ->
            cursors += cursor
            when (cursor) {
                null -> firstPage
                "page-one" -> if (interruptLastPage) throw IOException("last page interrupted") else lastPage
                else -> error("unexpected replay cursor: $cursor")
            }
        }
        assertFailsWith<IOException> { sync.rebase() }
        assertEquals(listOf(null, "page-one"), cursors)
        assertEquals(previous.checkpoint, persistedCheckpoint())
        assertEquals(listOf(oldDeletion), sync.observed())

        val restarted = ProgressSync(database, "gateway/session", device, remote)
        assertEquals(listOf(oldDeletion), restarted.observed())
        interruptLastPage = false
        assertEquals(RebaseResult(6, 2), restarted.rebase())
        assertEquals(listOf(null, "page-one", null, "page-one"), cursors)
        assertEquals(lastPage.checkpoint, persistedCheckpoint())
        assertEquals(listOf(newProgress, oldDeletion), restarted.observed())
    }

    @Test fun delayedOldEpochAcknowledgementDoesNotChangeTheRebuiltSnapshot() {
        val library = LocalLibrary(database)
        val document = library.import(root.resolve("doc.txt").apply { writeText("Only block") })
        assertTrue(library.processNext())
        library.savePosition(document.id, document.version, 0)
        val remote = Stub()
        val sync = ProgressSync(database, "gateway/session", device, remote)
        sync.pull()
        val queued = sync.queue(document.id, 0)
        remote.beforePushResponse = {
            sync.discard(queued.id)
            remote.batch = ProgressBatch(Checkpoint(2, 1, "rebuilt"), emptyList(), listOf(1))
            sync.rebase()
        }

        assertEquals("ACKED", sync.push(queued.id).status)
        assertTrue(sync.observed().isEmpty())
        remote.batch = remote.batch.copy(revisions = emptyList())
        assertEquals(2L, sync.pull().checkpoint.epoch)
    }

    @Test fun expiredCursorLeavesTheLastCheckpointAndTombstoneUntouched() {
        val entity = UUID.randomUUID().toString()
        val tombstone = RemoteProgress(entity, 2, null, null, true)
        val previous = ProgressBatch(Checkpoint(5, 2, "cursor-before-expiry"), listOf(tombstone), listOf(1, 2))
        val remote = Stub().also { it.batch = previous }
        val sync = ProgressSync(database, "gateway/session", device, remote)
        sync.pull()
        val observedBeforeExpiry = sync.observed()

        remote.pullFailure = SyncRejected("CURSOR_EXPIRED", true)
        val rejected = assertFailsWith<SyncRejected> { sync.pull() }
        assertEquals("CURSOR_EXPIRED", rejected.code)
        assertEquals(observedBeforeExpiry, sync.observed())

        remote.pullFailure = null
        remote.onPull = { cursor ->
            assertEquals("cursor-before-expiry", cursor)
            previous.copy(changes = emptyList(), revisions = emptyList())
        }
        assertEquals(previous.checkpoint, sync.pull().checkpoint)
        assertEquals(observedBeforeExpiry, sync.observed())
    }

    @Test fun recoveryGateRefusalDoesNotStartReplayOrChangeTheLocalSnapshot() {
        val entity = UUID.randomUUID().toString()
        val tombstone = RemoteProgress(entity, 2, null, null, true)
        val previous = ProgressBatch(Checkpoint(5, 2, "before-recovery"), listOf(tombstone), listOf(1, 2))
        val remote = Stub().also { it.batch = previous }
        val sync = ProgressSync(database, "gateway/session", device, remote)
        sync.pull()
        val observedBeforeRecovery = sync.observed()
        var replayStarted = false
        remote.onPull = {
            replayStarted = true
            error("replay must not start while recovery is closed")
        }
        remote.validationFailure = SyncRejected("SYNC_RECOVERY_CLOSED", false)

        val rejected = assertFailsWith<SyncRejected> { sync.rebase() }

        assertEquals("SYNC_RECOVERY_CLOSED", rejected.code)
        assertFalse(replayStarted)
        assertEquals(observedBeforeRecovery, sync.observed())
        remote.validationFailure = null
        remote.onPull = null
        remote.batch = previous.copy(changes = emptyList(), revisions = emptyList())
        assertEquals(previous.checkpoint, sync.pull().checkpoint)
    }

    private class Stub : ProgressRemote {
        var batch = ProgressBatch(Checkpoint(1, 0, "first"), emptyList())
        var loseResponse = false
        var conflict = false
        var pullFailure: RuntimeException? = null
        var validationFailure: RuntimeException? = null
        var onPull: ((String?) -> ProgressBatch)? = null
        var beforePushResponse: () -> Unit = {}
        val requests = mutableListOf<Pair<String, String>>()
        override fun validateSession() {
            validationFailure?.let { throw it }
        }
        override fun pull(cursor: String?): ProgressBatch = pullFailure?.let { throw it } ?: onPull?.invoke(cursor) ?: batch
        override fun push(id: String, body: String): Long {
            requests += id to body
            if (loseResponse) throw IOException("lost response")
            if (conflict) throw SyncRejected("REVISION_CONFLICT", true)
            beforePushResponse()
            return 1L
        }
    }
}
