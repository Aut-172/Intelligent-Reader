package reader.androidapp

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class ProgressLabRevocationDeviceTest {
    @Test fun revokedWriterKeepsUnconfirmedProgressWithoutChangingPeerState() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.ENABLE_SYNC_LAB && args.getString("origin") != null)
        fun argument(name: String) = requireNotNull(args.getString(name)) { "Missing fixture argument: $name" }
        val origin = argument("origin")
        val scope = ProgressCredentialScope.loopbackLab(origin, argument("sessionId"), argument("deviceId"))
        val peer = ProgressHttp(URI(origin), { argument("observerAccessToken") },
            UUID.fromString(argument("observerSessionId")), UUID.fromString(argument("observerDeviceId")))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = "progress-revoke-it-${UUID.randomUUID()}"
        val libraryName = "$id.db"
        val sourceRoot = File(context.cacheDir, id)
        val credentials = ProgressCredentialStore(context, id)
        fun library() = LocalLibrary(context, libraryName, sourceRoot)
        fun outbox() = ProgressOutbox(context, id)
        fun coordinator() = ProgressLabCoordinator(library(), outbox(), credentials)
        try {
            peer.validateSession()
            val before = peer.pull()
            val document = coordinator().use { it.createSample() }
            library().use { it.saveReadingPosition(document, 1) }
            val queued = coordinator().use { lab ->
                lab.authenticate(scope, argument("accessToken"))
                lab.bind(scope, document)
                lab.queue(scope, document, 0)
            }
            val draft = library().use { it.readingDrafts().single { draft -> draft.documentId == document.id } }
            assertEquals(50, queued.preview.progressPercent)
            assertEquals(ProgressOutboxStatus.QUEUED, queued.status)
            assertNull(queued.confirmedRevision)
            assertEquals(before.changes, peer.pull().changes)

            val connection = URI("$origin/api/v1/session/revoke-device").toURL()
                .openConnection(Proxy.NO_PROXY) as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = 3_000
                connection.readTimeout = 5_000
                connection.setRequestProperty("X-Contract-Version", "1")
                connection.setRequestProperty("Authorization", "Bearer ${argument("observerAccessToken")}")
                connection.setRequestProperty("Idempotency-Key", UUID.randomUUID().toString())
                connection.setRequestProperty("Content-Type", "application/json")
                connection.doOutput = true
                connection.outputStream.use { it.write(JSONObject().put("targetDeviceId", scope.deviceId)
                    .toString().toByteArray(Charsets.UTF_8)) }
                val status = connection.responseCode
                val error = if (status == 200) "" else
                    connection.errorStream?.bufferedReader()?.use { it.readText() } ?: "no error body"
                assertEquals("Revocation response: $error", 200, status)
                assertEquals(before.checkpoint.revision,
                    JSONObject(connection.inputStream.bufferedReader().use { it.readText() }).getLong("revocationRevision"))
            } finally {
                connection.disconnect()
            }

            coordinator().use { lab ->
                val rejected = assertThrows(ProgressHttpRejected::class.java) { lab.sendNext(scope) }
                assertEquals("AUTH_REQUIRED", rejected.code)
                assertFalse(rejected.conflict)
            }
            outbox().use { reopened ->
                val retained = reopened.get(scope, queued.operationId)
                assertEquals(queued, retained)
                assertEquals(listOf(queued), reopened.pending(scope))
                assertNull(retained?.confirmedRevision)
            }
            library().use { reopened ->
                val retainedDocument = reopened.documents().single { it.id == document.id }
                assertEquals(1, reopened.readingPosition(retainedDocument))
                assertEquals(0, draft.ordinal)
                assertEquals(draft, reopened.readingDrafts().single { it.documentId == document.id })
            }
            val after = peer.pull()
            assertEquals(before.checkpoint, after.checkpoint)
            assertEquals(before.changes, after.changes)
            assertTrue(after.changes.none { it.entityId == queued.preview.entityId })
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
