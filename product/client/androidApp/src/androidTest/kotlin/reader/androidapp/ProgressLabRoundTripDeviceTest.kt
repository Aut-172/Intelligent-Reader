package reader.androidapp

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.URI
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class ProgressLabRoundTripDeviceTest {
    @Test fun syntheticReadingProgressReachesTheOtherTestSession() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.ENABLE_SYNC_LAB && args.getString("origin") != null)
        fun argument(name: String) = requireNotNull(args.getString(name)) { "Missing fixture argument: $name" }
        val origin = argument("origin")
        val scope = ProgressCredentialScope.loopbackLab(origin, argument("sessionId"), argument("deviceId"))
        val reader = ProgressHttp(URI(origin), { argument("observerAccessToken") },
            UUID.fromString(argument("observerSessionId")), UUID.fromString(argument("observerDeviceId")))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = "progress-it-${UUID.randomUUID()}"
        val libraryName = "$id.db"
        val sourceRoot = File(context.cacheDir, id)
        val credentials = ProgressCredentialStore(context, id)
        var operation: ProgressOutboxItem? = null
        fun library() = LocalLibrary(context, libraryName, sourceRoot)
        fun outbox() = ProgressOutbox(context, id)
        fun coordinator() = ProgressLabCoordinator(library(), outbox(), credentials)
        try {
            reader.validateSession()
            val ordinaryDocument = library().use { library ->
                val imported = library.stageImport("Test.txt", false) { "Synthetic $id\n\nSecond paragraph".byteInputStream() }
                library.processImport(imported) { false }
                library.documents().single()
            }
            val document = coordinator().use { it.createSample() }
            coordinator().use { lab ->
                lab.authenticate(scope, argument("accessToken"))
                org.junit.Assert.assertThrows(UserFacingFailure::class.java) { lab.bind(scope, ordinaryDocument) }
                lab.bind(scope, document)
                operation = lab.queue(scope, document, 0)
                assertEquals(50, operation?.preview?.progressPercent)
                assertTrue(reader.pull().changes.none { it.entityId == operation?.preview?.entityId })
            }
            coordinator().use { lab ->
                lab.authenticate(scope, null)
                assertTrue(lab.sendNext(scope).startsWith("远端已确认"))
            }
            val queued = requireNotNull(operation)
            outbox().use { outbox -> assertEquals(ProgressOutboxStatus.ACKED, outbox.get(scope, queued.operationId)?.status) }
            val seen = reader.pull().changes.single { it.entityId == queued.preview.entityId }
            assertEquals(document.fingerprint, seen.version)
            assertEquals(50, seen.percent)
        } finally {
            credentials.delete()
            context.deleteDatabase(libraryName)
            sourceRoot.resolve("documents").listFiles()?.forEach { it.delete() }
            sourceRoot.resolve("documents").delete()
            sourceRoot.delete()
            context.deleteDatabase("progress-outbox-$id.db")
        }
    }
}
