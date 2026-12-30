package reader.windows.sync

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import reader.windows.local.LocalLibrary
import reader.windows.local.Storage
import reader.windows.local.rows
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class RealHttpTwoClientProgressSyncTest {
    @get:Rule val folder = TemporaryFolder()
    private val mapper = ObjectMapper()

    @Test fun twoLocalLibrariesResolveARealHttpRaceAndObserveARealTombstone() {
        val directory = System.getenv("READER_SYNC_FIXTURE_DIR")?.takeIf(String::isNotBlank)
        assumeTrue("Set READER_SYNC_FIXTURE_DIR to opt in to the isolated server fixture", directory != null)
        val fixture = Path.of(directory!!)
        var passed = false
        try {
            val ready = mapper.readTree(Files.readString(fixture.resolve("ready.json")))
            val origin = URI(ready.requiredText("origin"))
            require(origin.scheme == "http" && origin.host == "127.0.0.1" && origin.port in 1..65535 &&
                origin.path in setOf("", "/") && origin.rawQuery == null && origin.rawFragment == null &&
                origin.userInfo == null) { "SYNC_LOOPBACK_GATEWAY_REQUIRED" }
            val firstSession = ready.device("first")
            val secondSession = ready.device("second")
            assertNotEquals(firstSession.device, secondSession.device)
            assertNotEquals(firstSession.session, secondSession.session)

            val root = folder.root.toPath()
            val firstDatabase = root.resolve("first.sqlite")
            val secondDatabase = root.resolve("second.sqlite")
            val firstLibrary = LocalLibrary(firstDatabase)
            val secondLibrary = LocalLibrary(secondDatabase)
            val contents = "First paragraph\n\nSecond paragraph"
            val firstDocument = firstLibrary.import(root.resolve("first.txt").apply { writeText(contents) })
            val secondDocument = secondLibrary.import(root.resolve("second.txt").apply { writeText(contents) })
            assertTrue(firstLibrary.processNext())
            assertTrue(secondLibrary.processNext())
            assertEquals(firstDocument.version, secondDocument.version)
            firstLibrary.savePosition(firstDocument.id, firstDocument.version, 0)
            secondLibrary.savePosition(secondDocument.id, secondDocument.version, 1)

            val firstRemote = ProgressHttp(origin, firstSession.token, firstSession.session, firstSession.device)
            val secondRemote = ProgressHttp(origin, secondSession.token, secondSession.session, secondSession.device)
            val first = ProgressSync(firstDatabase, firstRemote.scope, firstSession.device, firstRemote)
            val second = ProgressSync(secondDatabase, secondRemote.scope, secondSession.device, secondRemote)
            val entity = progressEntity(firstDocument.version)

            assertEquals(0L, first.pull().checkpoint.revision)
            assertEquals(0L, second.pull().checkpoint.revision)
            val stale = first.queue(firstDocument.id, 0)
            val winner = second.queue(secondDocument.id, 0)
            val winnerBody = Storage(secondDatabase).read { database ->
                database.rows("SELECT body FROM progress_outbox WHERE id=?", winner.id) { getString(1) }.single()
            }
            assertEquals("ACKED", second.push(winner.id).status)
            assertEquals(1L, secondRemote.push(winner.id, winnerBody))
            assertEquals(1L, second.pull().checkpoint.revision)
            assertEquals(RemoteProgress(entity, 1, firstDocument.version, 100, false), second.observed().single())

            val blocked = first.push(stale.id)
            assertEquals("BLOCKED", blocked.status)
            assertEquals("REVISION_CONFLICT", blocked.error)
            assertEquals(1L, first.pull().checkpoint.revision)
            assertEquals(100, first.observed().single().percent)
            assertEquals(0, firstLibrary.position(firstDocument.id)?.ordinal)
            val preview = first.resolution(stale.id)
            assertEquals(50, preview.localPercent)
            assertEquals(100, preview.remotePercent)
            val requeued = first.resolve(stale.id, preview)
            assertEquals("QUEUED", requeued.status)
            assertNotEquals(stale.id, requeued.id)
            assertEquals(listOf("DISCARDED", "QUEUED"), first.outbox().map { it.status })
            assertEquals("ACKED", first.push(requeued.id).status)
            assertEquals(2L, second.pull().checkpoint.revision)
            assertEquals(RemoteProgress(entity, 2, firstDocument.version, 50, false), second.observed().single())
            assertEquals(0, firstLibrary.position(firstDocument.id)?.ordinal)
            assertEquals(1, secondLibrary.position(secondDocument.id)?.ordinal)

            deleteProgress(origin, secondSession, entity, first.pull().checkpoint.epoch)
            assertEquals(3L, first.pull().checkpoint.revision)
            assertEquals(3L, second.pull().checkpoint.revision)
            assertEquals(RemoteProgress(entity, 3, firstDocument.version, null, true), first.observed().single())
            assertEquals(first.observed(), second.observed())
            assertEquals("SYNC_REMOTE_PROGRESS_DELETED",
                assertFailsWith<IllegalArgumentException> { first.queue(firstDocument.id, 3) }.message)
            assertEquals("SYNC_REMOTE_PROGRESS_DELETED",
                assertFailsWith<IllegalArgumentException> { second.queue(secondDocument.id, 3) }.message)
            assertEquals(0, firstLibrary.position(firstDocument.id)?.ordinal)
            assertEquals(1, secondLibrary.position(secondDocument.id)?.ordinal)

            val retainedDocument = secondLibrary.import(root.resolve("retained.txt").apply { writeText("Retained progress") })
            assertTrue(secondLibrary.processNext())
            secondLibrary.savePosition(retainedDocument.id, retainedDocument.version, 0)
            val retained = second.queue(retainedDocument.id, 0)
            assertEquals("ACKED", second.push(retained.id).status)
            val retainedProgress = RemoteProgress(progressEntity(retainedDocument.version), 4,
                retainedDocument.version, 100, false)
            assertEquals(4L, first.pull().checkpoint.revision)
            assertEquals(4L, second.pull().checkpoint.revision)
            assertTrue(retainedProgress in first.observed())
            assertTrue(retainedProgress in second.observed())

            val pendingDocument = firstLibrary.import(root.resolve("pending.txt").apply { writeText("Pending progress") })
            assertTrue(firstLibrary.processNext())
            firstLibrary.savePosition(pendingDocument.id, pendingDocument.version, 0)
            val pending = first.queue(pendingDocument.id, 0)

            val acknowledgedBody = Storage(firstDatabase).read { database ->
                database.rows("SELECT body FROM progress_outbox WHERE id=?", requeued.id) { getString(1) }.single()
            }
            revokeDevice(origin, secondSession, firstSession.device, 4)
            assertEquals("AUTH_REQUIRED", assertFailsWith<SyncRejected> { first.push(pending.id) }.code)
            assertEquals("AUTH_REQUIRED", assertFailsWith<SyncRejected> { first.pull() }.code)
            assertEquals("AUTH_REQUIRED", assertFailsWith<SyncRejected> {
                firstRemote.pull(null)
            }.code)
            assertEquals("AUTH_REQUIRED", assertFailsWith<SyncRejected> {
                firstRemote.push(requeued.id, acknowledgedBody)
            }.code)
            assertEquals("ACKED", first.outbox().single { it.id == requeued.id }.status)
            assertEquals("QUEUED", first.outbox().single { it.id == pending.id }.status)
            assertTrue(retainedProgress in first.observed())
            assertEquals(4L, second.pull().checkpoint.revision)
            val surviving = secondRemote.pull(null)
            assertEquals(4L, surviving.checkpoint.revision)
            assertTrue(retainedProgress in surviving.changes)
            assertTrue(retainedProgress in second.observed())
            assertEquals(0, firstLibrary.position(firstDocument.id)?.ordinal)
            assertEquals(1, secondLibrary.position(secondDocument.id)?.ordinal)
            assertEquals(0, secondLibrary.position(retainedDocument.id)?.ordinal)
            val beforeRebase = second.pull().checkpoint
            val observedBeforeRebase = second.observed()
            assertEquals(4L, beforeRebase.revision)
            assertEquals(listOf(RemoteProgress(entity, 3, firstDocument.version, null, true), retainedProgress),
                observedBeforeRebase)
            advanceFixtureEpoch(fixture, beforeRebase.epoch + 1)
            assertEquals("REBASE_REQUIRED", assertFailsWith<SyncRejected> {
                secondRemote.pull(beforeRebase.cursor)
            }.code)
            assertEquals("REBASE_REQUIRED", assertFailsWith<SyncRejected> { second.pull() }.code)
            assertEquals(observedBeforeRebase, second.observed())
            assertEquals(RebaseResult(beforeRebase.epoch + 1, 2), second.rebase())
            assertEquals(observedBeforeRebase, second.observed())
            val rebased = second.pull()
            assertEquals(beforeRebase.epoch + 1, rebased.checkpoint.epoch)
            assertEquals(4L, rebased.checkpoint.revision)
            assertTrue(rebased.changes.isEmpty())
            assertEquals("SYNC_REMOTE_PROGRESS_DELETED",
                assertFailsWith<IllegalArgumentException> { second.queue(secondDocument.id, 3) }.message)
            assertEquals("AUTH_REQUIRED", assertFailsWith<SyncRejected> { first.pull() }.code)
            assertEquals("QUEUED", first.outbox().single { it.id == pending.id }.status)
            assertTrue(retainedProgress in first.observed())
            assertEquals(0, firstLibrary.position(firstDocument.id)?.ordinal)
            assertEquals(1, secondLibrary.position(secondDocument.id)?.ordinal)
            assertEquals(0, secondLibrary.position(retainedDocument.id)?.ordinal)
            passed = true
        } finally {
            val result = Files.writeString(fixture.resolve("done.tmp"), if (passed) "passed" else "failed",
                StandardOpenOption.CREATE_NEW)
            Files.move(result, fixture.resolve("done"), StandardCopyOption.ATOMIC_MOVE)
        }
    }

    private fun advanceFixtureEpoch(fixture: Path, expectedEpoch: Long) {
        val request = Files.writeString(fixture.resolve("advance-epoch.tmp"), "advance",
            StandardOpenOption.CREATE_NEW)
        Files.move(request, fixture.resolve("advance-epoch.request"), StandardCopyOption.ATOMIC_MOVE)
        val response = fixture.resolve("advance-epoch.response")
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (!Files.isRegularFile(response) && System.nanoTime() < deadline) Thread.sleep(100)
        assertTrue(Files.isRegularFile(response), "Fixture did not advance the isolated account epoch")
        assertEquals(expectedEpoch.toString(), Files.readString(response))
    }

    private fun revokeDevice(origin: URI, actor: Device, target: UUID, revision: Long) {
        val request = HttpRequest.newBuilder(origin.resolve("/api/v1/session/revoke-device"))
            .timeout(Duration.ofSeconds(5))
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .header("X-Contract-Version", "1")
            .header("Authorization", "Bearer ${actor.token}")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(mapOf("targetDeviceId" to target.toString()))))
            .build()
        val response = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
            .send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, response.statusCode(), response.body())
        assertEquals(revision, mapper.readTree(response.body()).path("revocationRevision").asLong())
    }

    private fun deleteProgress(origin: URI, peer: Device, entity: String, epoch: Long) {
        val operation = UUID.randomUUID().toString()
        val body = mapper.writeValueAsString(linkedMapOf(
            "deviceId" to peer.device.toString(), "syncEpoch" to epoch, "baseRevision" to 2,
            "operations" to listOf(linkedMapOf(
                "operationId" to operation, "entityType" to "READING_PROGRESS", "entityId" to entity,
                "operationType" to "DELETE", "baseRevision" to 2, "syncEpoch" to epoch,
                "payloadSchemaVersion" to 1, "payload" to null, "clientCreatedAt" to Instant.now().toString()
            ))
        ))
        val request = HttpRequest.newBuilder(origin.resolve("/api/v1/sync/push"))
            .timeout(Duration.ofSeconds(5))
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .header("X-Contract-Version", "1")
            .header("Authorization", "Bearer ${peer.token}")
            .header("Idempotency-Key", operation)
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        val response = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
            .send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, response.statusCode(), response.body())
        assertEquals(3L, mapper.readTree(response.body()).path("confirmedRevision").asLong())
    }

    private fun JsonNode.device(name: String): Device {
        val node = path(name)
        return Device(UUID.fromString(node.requiredText("deviceId")), UUID.fromString(node.requiredText("sessionId")),
            node.requiredText("accessToken"))
    }

    private fun JsonNode.requiredText(name: String): String = path(name).textValue()?.takeIf(String::isNotBlank)
        ?: error("Missing fixture field: $name")

    private data class Device(val device: UUID, val session: UUID, val token: String)
}
