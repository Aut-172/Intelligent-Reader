package reader.androidapp

import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressHttpTest {
    private val session = UUID.randomUUID()
    private val device = UUID.randomUUID()
    private val token = "t".repeat(43)

    @Test fun rejectsNoncanonicalAndNonLoopbackOrigins() {
        for (origin in listOf("https://127.0.0.1:8080", "http://localhost:8080", "http://[::1]:8080",
            "http://127.0.0.1", "http://127.0.0.1:0", "http://127.0.0.1:8080/",
            "http://127.0.0.1:8080/path", "http://127.0.0.1:8080?x=1",
            "http://user@127.0.0.1:8080", "http://127.0.0.1:8080#fragment")) {
            assertEquals("SYNC_LOOPBACK_GATEWAY_REQUIRED", assertThrows(IllegalArgumentException::class.java) {
                ProgressHttp(URI(origin), { token }, session, device)
            }.message)
        }
    }

    @Test fun validatesSessionAndReadsFreshCredentialOnEveryRequest() {
        val credentials = mutableListOf("a".repeat(43), "b".repeat(43))
        gateway(200, """{"sessionId":"$session","deviceId":"$device"}""", credential = { credentials.removeAt(0) }) { remote, request ->
            remote.validateSession()
            assertEquals("Bearer ${"a".repeat(43)}", request().headers["authorization"])
        }
        gateway(200, """{"syncEpoch":1,"serverRevision":0,"nextCursor":"cursor","changes":[]}""",
            credential = { credentials.removeAt(0) }) { remote, request ->
            assertEquals(ProgressCheckpoint(1, 0, "cursor"), remote.pull().checkpoint)
            assertEquals("Bearer ${"b".repeat(43)}", request().headers["authorization"])
        }
    }

    @Test fun pullPreservesAllRevisionsAndOnlyProgressChanges() {
        val entity = UUID.randomUUID()
        val hash = "a".repeat(64)
        val response = """{"syncEpoch":2,"serverRevision":2,"nextCursor":"next","changes":[
            {"revision":1,"entityType":"SHORT_NOTE"},
            {"revision":2,"entityType":"READING_PROGRESS","entityId":"$entity","deleted":false,
             "payload":{"documentVersionHash":"$hash","progressPercent":75}}]}"""
        gateway(200, response) { remote, request ->
            val batch = remote.pull()
            assertEquals(listOf(1L, 2L), batch.revisions)
            assertEquals(listOf(RemoteProgress(entity.toString(), 2, hash, 75, false)), batch.changes)
            assertEquals("GET /api/v1/sync/pull?limit=100 HTTP/1.1", request().line)
            assertEquals("1", request().headers["x-contract-version"])
        }
    }

    @Test fun pushSendsBodyWithIdempotencyKeyAndChecksAcknowledgement() {
        val id = UUID.randomUUID().toString()
        val entity = UUID.randomUUID()
        val body = """{"deviceId":"$device","syncEpoch":1,"baseRevision":0,"operations":[
            {"operationId":"$id","entityType":"READING_PROGRESS","entityId":"$entity",
             "operationType":"UPSERT","baseRevision":0,"syncEpoch":1,"payloadSchemaVersion":1,
             "payload":{"documentVersionHash":"${"a".repeat(64)}","progressPercent":42},
             "clientCreatedAt":"2026-01-01T00:00:00Z"}]}"""
        gateway(200, """{"operationResults":[{"operationId":"$id","revision":3}],"confirmedRevision":3}""") { remote, request ->
            assertEquals(3L, remote.push(id, body))
            assertEquals("POST /api/v1/sync/push HTTP/1.1", request().line)
            assertEquals(id, request().headers["idempotency-key"])
            assertEquals(body, request().body)
        }
    }

    @Test fun rejectsBadRepliesAndNeverFollowsRedirects() {
        for (body in listOf(
            """{"syncEpoch":1,"serverRevision":1,"nextCursor":"next","changes":[]}""",
            """{"syncEpoch":1,"serverRevision":0,"nextCursor":"next","changes":[],"changes":[]}""",
            """{"syncEpoch":1.5,"serverRevision":0,"nextCursor":"next","changes":[]}""",
            """{"syncEpoch":1,"serverRevision":0,"nextCursor":"next","changes":[],}"""
        )) gateway(200, body) { remote, _ ->
            assertEquals("SYNC_INVALID_RESPONSE", assertThrows(IllegalStateException::class.java) { remote.pull() }.message)
        }
        gateway(302, "", mapOf("Location" to "http://example.invalid/")) { remote, _ ->
            assertEquals("SYNC_HTTP_302", assertThrows(ProgressHttpRejected::class.java) { remote.pull() }.code)
        }
        gateway(409, """{"code":"REVISION_CONFLICT"}""") { remote, _ ->
            val failure = assertThrows(ProgressHttpRejected::class.java) { remote.pull() }
            assertEquals("REVISION_CONFLICT", failure.code)
            assertTrue(failure.conflict)
        }
        val remote = ProgressHttp(URI("http://127.0.0.1:45678"), { token }, session, device)
        assertEquals("SYNC_INVALID_REQUEST", assertThrows(IllegalArgumentException::class.java) {
            remote.push(UUID.randomUUID().toString(), "not-json")
        }.message)
    }

    @Test fun responseLimitIsMeasuredInBytesAndMissingCredentialMakesNoRequest() {
        val tooLarge = """{"syncEpoch":1,"serverRevision":0,"nextCursor":"next","changes":[],"padding":"${"中".repeat(150_000)}"}"""
        assertTrue(tooLarge.toByteArray().size > 450_000)
        gateway(200, tooLarge) { remote, _ ->
            assertEquals("SYNC_INVALID_RESPONSE", assertThrows(IllegalStateException::class.java) { remote.pull() }.message)
        }
        val noCredential = ProgressHttp(URI("http://127.0.0.1:45678"), { null }, session, device)
        assertEquals("AUTH_REQUIRED", assertThrows(ProgressHttpRejected::class.java) { noCredential.pull() }.code)
    }

    private data class Request(val line: String, val headers: Map<String, String>, val body: String)

    private fun gateway(status: Int, response: String, headers: Map<String, String> = emptyMap(),
                        credential: () -> String? = { token },
                        check: (ProgressHttp, () -> Request) -> Unit) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 4_000
            val captured = AtomicReference<Request>()
            val failure = AtomicReference<Throwable>()
            val worker = Thread {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 4_000
                        val input = socket.getInputStream()
                        fun line(): String {
                            val bytes = ArrayList<Byte>()
                            while (true) {
                                val next = input.read()
                                if (next == -1 || next == 10) break
                                if (next != 13) bytes.add(next.toByte())
                            }
                            return bytes.toByteArray().toString(Charsets.UTF_8)
                        }
                        val first = line()
                        val requestHeaders = mutableMapOf<String, String>()
                        while (true) {
                            val header = line()
                            if (header.isEmpty()) break
                            val split = header.indexOf(':')
                            requestHeaders[header.substring(0, split).lowercase()] = header.substring(split + 1).trim()
                        }
                        val length = requestHeaders["content-length"]?.toInt() ?: 0
                        val body = ByteArray(length)
                        var received = 0
                        while (received < length) received += input.read(body, received, length - received)
                        captured.set(Request(first, requestHeaders, body.toString(Charsets.UTF_8)))
                        val bytes = response.toByteArray(Charsets.UTF_8)
                        val output = socket.getOutputStream()
                        val extra = headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" }
                        output.write("HTTP/1.1 $status Test\r\nContent-Length: ${bytes.size}\r\n$extra\r\n".toByteArray())
                        runCatching { output.write(bytes); output.flush() }
                    }
                } catch (exception: Throwable) { failure.set(exception) }
            }.apply { isDaemon = true; start() }
            val remote = ProgressHttp(URI("http://127.0.0.1:${server.localPort}"), credential, session, device)
            try { check(remote) { captured.get() ?: error("No request") } }
            finally {
                worker.join(5_000)
                assertFalse(worker.isAlive)
                failure.get()?.let { throw AssertionError("Loopback server failed", it) }
            }
        }
    }
}
