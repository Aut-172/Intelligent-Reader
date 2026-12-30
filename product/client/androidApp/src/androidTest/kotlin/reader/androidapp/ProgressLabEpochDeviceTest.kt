package reader.androidapp

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.URI
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class ProgressLabEpochDeviceTest {
    @Test fun queuedProgressIsBlockedAfterEpochChangesAcrossInstrumentationRuns() {
        assumeTrue(BuildConfig.ENABLE_SYNC_LAB)
        val args = InstrumentationRegistry.getArguments()
        fun argument(name: String) = requireNotNull(args.getString(name)) { "Missing fixture argument: $name" }
        val runId = argument("faultRunId")
        require(UUID.fromString(runId).toString() == runId) { "Invalid faultRunId" }
        val phase = argument("faultPhase")
        require(phase == "prepare" || phase == "verify") { "Invalid faultPhase" }

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val storageId = "progress-epoch-$runId"
        val libraryName = "$storageId.db"
        val sourceRoot = File(context.filesDir, storageId)
        val credentials = ProgressCredentialStore(context, storageId)
        fun library() = LocalLibrary(context, libraryName, sourceRoot)
        fun outbox() = ProgressOutbox(context, storageId)
        fun coordinator() = ProgressLabCoordinator(library(), outbox(), credentials)
        fun cleanUp() {
            try {
                credentials.delete()
            } finally {
                try {
                    context.deleteDatabase(libraryName)
                } finally {
                    try {
                        check(sourceRoot.deleteRecursively()) { "Cannot remove isolated sample files" }
                    } finally {
                        context.deleteDatabase("progress-outbox-$storageId.db")
                    }
                }
            }
        }

        var prepared = false
        try {
            val origin = argument("origin")
            val scope = ProgressCredentialScope.loopbackLab(origin, argument("sessionId"), argument("deviceId"))
            val observer = ProgressHttp(URI(origin), { argument("observerAccessToken") },
                UUID.fromString(argument("observerSessionId")), UUID.fromString(argument("observerDeviceId")))
            observer.validateSession()

            if (phase == "prepare") {
                assertFalse(context.getDatabasePath(libraryName).exists())
                assertFalse(context.getDatabasePath("progress-outbox-$storageId.db").exists())
                assertFalse(sourceRoot.exists())
                val document = coordinator().use { lab ->
                    lab.authenticate(scope, argument("accessToken"))
                    lab.createSample().also { lab.bind(scope, it) }
                }
                library().use { it.saveReadingPosition(document, 0) }
                val first = coordinator().use { lab ->
                    lab.authenticate(scope, null)
                    lab.queue(scope, document, 0).also { assertEquals(50, it.preview.progressPercent) }
                }
                coordinator().use { lab -> assertTrue(lab.sendNext(scope).startsWith("远端已确认")) }
                outbox().use { assertEquals(ProgressOutboxStatus.ACKED, it.get(scope, first.operationId)?.status) }
                val queued = coordinator().use { it.queue(scope, document, 1) }
                assertEquals(100, queued.preview.progressPercent)
                assertEquals(ProgressOutboxStatus.QUEUED, queued.status)
                assertNull(queued.confirmedRevision)
                outbox().use { assertEquals(listOf(queued), it.pending(scope)) }
                assertEquals(50, observer.pull().changes.single { it.entityId == queued.preview.entityId }.percent)
                library().use { assertEquals(0, it.readingPosition(document)) }
                prepared = true
            } else {
                val queued = outbox().use { store ->
                    store.pending(scope).single().also {
                        assertEquals(ProgressOutboxStatus.QUEUED, it.status)
                        assertEquals(100, it.preview.progressPercent)
                        assertNull(it.confirmedRevision)
                        assertNull(it.errorCode)
                    }
                }
                val document = library().use { local ->
                    local.documents().single { it.id == queued.documentId }.also {
                        assertEquals(it.fingerprint, queued.preview.documentVersionHash)
                        assertEquals(0, local.readingPosition(it))
                    }
                }
                val before = observer.pull()
                assertTrue("Fixture must bump the epoch between phases", before.checkpoint.epoch > queued.syncEpoch)
                assertEquals(50, before.changes.single { it.entityId == queued.preview.entityId }.percent)
                coordinator().use { lab ->
                    lab.authenticate(scope, null)
                    assertTrue(lab.previewRemote(scope, document).startsWith("远端进度 50%"))
                    assertTrue(lab.sendNext(scope).contains("未发送"))
                }
                outbox().use { store ->
                    val blocked = store.get(scope, queued.operationId)
                    assertEquals(queued.copy(status = ProgressOutboxStatus.BLOCKED, errorCode = "REBASE_REQUIRED"), blocked)
                    assertNull(blocked?.confirmedRevision)
                    assertEquals(listOf(blocked), store.pending(scope))
                }
                val after = observer.pull()
                assertEquals(before.checkpoint.epoch, after.checkpoint.epoch)
                assertEquals(before.checkpoint.revision, after.checkpoint.revision)
                assertEquals(50, after.changes.single { it.entityId == queued.preview.entityId }.percent)
                library().use { assertEquals(0, it.readingPosition(document)) }
                coordinator().use { assertEquals("没有可发送的测试操作", it.sendNext(scope)) }
                outbox().use { assertEquals(ProgressOutboxStatus.BLOCKED, it.get(scope, queued.operationId)?.status) }
            }
        } finally {
            if (phase == "verify" || !prepared) cleanUp()
        }
    }
}
