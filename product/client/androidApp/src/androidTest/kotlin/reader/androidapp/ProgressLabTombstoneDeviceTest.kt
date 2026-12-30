package reader.androidapp

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.URI
import java.time.Instant
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class ProgressLabTombstoneDeviceTest {
    @Test fun peerDeletionBlocksQueuedProgressWithoutChangingLocalReading() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.ENABLE_SYNC_LAB && args.getString("origin") != null)
        fun argument(name: String) = requireNotNull(args.getString(name)) { "Missing fixture argument: $name" }
        val origin = argument("origin")
        val scope = ProgressCredentialScope.loopbackLab(origin, argument("sessionId"), argument("deviceId"))
        val peerSession = UUID.fromString(argument("observerSessionId"))
        val peerDevice = UUID.fromString(argument("observerDeviceId"))
        require(peerSession.toString() != scope.sessionId && peerDevice.toString() != scope.deviceId)
        val peer = ProgressHttp(URI(origin), { argument("observerAccessToken") }, peerSession, peerDevice)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val storageId = "tombstone-it-${UUID.randomUUID()}"
        val libraryName = "$storageId.db"
        val sourceRoot = File(context.cacheDir, storageId)
        val credentials = ProgressCredentialStore(context, storageId)
        fun library() = LocalLibrary(context, libraryName, sourceRoot)
        fun outbox() = ProgressOutbox(context, storageId)
        fun coordinator() = ProgressLabCoordinator(library(), outbox(), credentials)
        try {
            peer.validateSession()
            val document = coordinator().use { it.createSample() }
            library().use { local ->
                local.saveReadingPosition(document, 0)
                local.addNote(document, 0, "Local note survives remote deletion")
            }
            val first = coordinator().use { lab ->
                lab.authenticate(scope, argument("accessToken"))
                lab.bind(scope, document)
                lab.queue(scope, document, 0).also {
                    assertEquals(50, it.preview.progressPercent)
                    assertTrue(lab.sendNext(scope).startsWith("远端已确认"))
                }
            }
            outbox().use { assertEquals(ProgressOutboxStatus.ACKED, it.get(scope, first.operationId)?.status) }
            val committed = peer.pull().changes.single { it.entityId == first.preview.entityId }
            assertFalse(committed.deleted)
            assertEquals(document.fingerprint, committed.version)
            assertEquals(50, committed.percent)

            val queued = coordinator().use { it.queue(scope, document, 1) }
            assertEquals(first.preview.entityId, queued.preview.entityId)
            assertEquals(100, queued.preview.progressPercent)
            assertEquals(ProgressOutboxStatus.QUEUED, queued.status)
            assertEquals(committed.revision, peer.pull().changes.last { it.entityId == queued.preview.entityId }.revision)
            val draftsBefore = library().use { it.readingDrafts() }
            assertEquals(listOf(0, 1), draftsBefore.map { it.ordinal }.sorted())
            val checkpoint = peer.pull().checkpoint
            val deleteId = UUID.randomUUID().toString()
            val deletion = JSONObject().apply {
                put("deviceId", peerDevice.toString())
                put("syncEpoch", checkpoint.epoch)
                put("baseRevision", checkpoint.revision)
                put("operations", JSONArray().put(JSONObject().apply {
                    put("operationId", deleteId)
                    put("entityType", "READING_PROGRESS")
                    put("entityId", queued.preview.entityId)
                    put("operationType", "DELETE")
                    put("baseRevision", committed.revision)
                    put("syncEpoch", checkpoint.epoch)
                    put("payloadSchemaVersion", 1)
                    put("payload", JSONObject.NULL)
                    put("clientCreatedAt", Instant.now().toString())
                }))
            }
            val deletedRevision = peer.push(deleteId, deletion.toString())
            assertTrue(deletedRevision > committed.revision)
            val deleted = peer.pull().changes.last { it.entityId == queued.preview.entityId }
            assertTrue(deleted.deleted)
            assertEquals(deletedRevision, deleted.revision)

            coordinator().use { lab ->
                assertTrue(lab.sendNext(scope).startsWith("远端拒绝该操作"))
                assertEquals("远端版本进度已删除；本机阅读位置未改变", lab.previewRemote(scope, document))
                val failure = assertThrows(UserFacingFailure::class.java) { lab.queue(scope, document, 1) }
                assertEquals("远端版本进度已删除；不重新创建", failure.message)
            }
            outbox().use { local ->
                val blocked = requireNotNull(local.get(scope, queued.operationId))
                assertEquals(ProgressOutboxStatus.BLOCKED, blocked.status)
                assertEquals("REVISION_CONFLICT", blocked.errorCode)
                assertEquals(listOf(queued.operationId), local.pending(scope).map { it.operationId })
            }
            val latest = peer.pull().changes.last { it.entityId == queued.preview.entityId }
            assertTrue(latest.deleted)
            assertEquals(deletedRevision, latest.revision)
            library().use { local ->
                assertEquals(listOf(document), local.documents())
                assertEquals(0, local.readingPosition(document))
                assertEquals(listOf(LocalNote(0, "Local note survives remote deletion")), local.notes(document))
                assertEquals(draftsBefore, local.readingDrafts())
            }
        } finally {
            credentials.delete()
            context.deleteDatabase(libraryName)
            sourceRoot.resolve("documents").listFiles()?.forEach { it.delete() }
            sourceRoot.resolve("documents").delete()
            sourceRoot.delete()
            context.deleteDatabase("progress-outbox-$storageId.db")
        }
    }
}
