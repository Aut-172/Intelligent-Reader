package reader.androidapp

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.URI
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import reader.core.ReadingProgressContract

class CrossPlatformProgressSyncDeviceTest {
    @Test fun windowsProgressPullDoesNotMoveResumeAndAndroidPushReachesServer() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.ENABLE_SYNC_LAB && args.getString("origin") != null)
        fun argument(name: String) = requireNotNull(args.getString(name)) { "Missing fixture argument: $name" }
        val origin = argument("origin")
        val sampleId = argument("sampleId")
        require(UUID.fromString(sampleId).toString() == sampleId) { "Invalid sample ID" }
        val scope = ProgressCredentialScope.loopbackLab(origin, argument("sessionId"), argument("deviceId"))
        val remote = ProgressHttp(URI(origin), { argument("accessToken") },
            UUID.fromString(scope.sessionId), UUID.fromString(scope.deviceId))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val storageId = "cross-platform-${UUID.randomUUID()}"
        val libraryName = "$storageId.db"
        val sourceRoot = File(context.cacheDir, storageId)
        val credentials = ProgressCredentialStore(context, storageId)
        fun library() = LocalLibrary(context, libraryName, sourceRoot)
        fun outbox() = ProgressOutbox(context, storageId)
        fun coordinator() = ProgressLabCoordinator(library(), outbox(), credentials)
        try {
            remote.validateSession()
            val document = library().use { local ->
                val bytes = "Synthetic reading sample $sampleId\n\nSecond paragraph".encodeToByteArray()
                val imported = local.stageImport("reader-sync-example-$sampleId.txt", false) { bytes.inputStream() }
                local.processImport(imported) { false }
                local.documents().single { it.id == imported }.also { local.saveReadingPosition(it, 0) }
            }
            val entityId = ReadingProgressContract.entityId(document.fingerprint)
            val pulled = remote.pull().changes.single { it.entityId == entityId }
            assertFalse(pulled.deleted)
            assertEquals(document.fingerprint, pulled.version)
            assertEquals(50, pulled.percent)
            library().use { assertEquals(0, it.readingPosition(document)) }

            val queued = coordinator().use { lab ->
                lab.authenticate(scope, argument("accessToken"))
                lab.bind(scope, document)
                assertTrue(lab.previewRemote(scope, document).startsWith("远端进度 50%"))
                library().use { assertEquals(0, it.readingPosition(document)) }
                lab.queue(scope, document, 1)
            }
            assertEquals(entityId, queued.preview.entityId)
            assertEquals(100, queued.preview.progressPercent)
            assertEquals(ProgressOutboxStatus.QUEUED, queued.status)
            assertEquals(50, remote.pull().changes.single { it.entityId == entityId }.percent)
            library().use { assertEquals(0, it.readingPosition(document)) }

            coordinator().use { lab ->
                lab.authenticate(scope, null)
                assertTrue(lab.sendNext(scope).startsWith("远端已确认"))
                assertTrue(lab.previewRemote(scope, document).startsWith("远端进度 100%"))
            }
            outbox().use { assertEquals(ProgressOutboxStatus.ACKED, it.get(scope, queued.operationId)?.status) }
            val pushed = remote.pull().changes.last { it.entityId == entityId }
            assertFalse(pushed.deleted)
            assertEquals(document.fingerprint, pushed.version)
            assertEquals(100, pushed.percent)
            library().use { assertEquals(0, it.readingPosition(document)) }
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
