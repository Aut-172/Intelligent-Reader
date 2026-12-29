package reader.windows.sync

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpTimeoutException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ProgressHttpBoundsTest {
    @Test fun rejectsOversizedUtf8ResponseBeforeParsing() {
        val oversized = """{"syncEpoch":1,"serverRevision":0,"nextCursor":"next","changes":[],"padding":"${"中".repeat(150_000)}"}""".encodeToByteArray()
        assertTrue(oversized.size > 450_000)
        assertTrue(oversized.decodeToString().length < 450_000)
        withGateway(200, oversized) { remote ->
            val failure = assertFailsWith<IllegalStateException> { remote.pull(null) }
            assertEquals("SYNC_INVALID_RESPONSE", failure.message)
        }
    }

    @Test fun preservesGateway503Code() {
        withGateway(503, """{"code":"SYNC_UNAVAILABLE","retryable":false}""".encodeToByteArray()) { remote ->
            val failure = assertFailsWith<SyncRejected> { remote.pull(null) }
            assertEquals("SYNC_UNAVAILABLE", failure.code)
            assertFalse(failure.conflict)
        }
    }

    @Test fun incompleteBodyRespectsTheExchangeDeadline() {
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/sync/pull") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { body ->
                body.write("""{"syncEpoch":1,"serverRevision":0,"nextCursor":"next","changes":[""".encodeToByteArray())
                body.flush()
                received.countDown()
                release.await(10, TimeUnit.SECONDS)
                runCatching { body.write("]}".encodeToByteArray()) }
            }
        }
        server.start()
        val pending = CompletableFuture.supplyAsync {
            val remote = ProgressHttp(URI("http://127.0.0.1:${server.address.port}"), "t".repeat(43),
                UUID.randomUUID(), UUID.randomUUID())
            runCatching { remote.pull(null) }.exceptionOrNull()
        }
        try {
            assertTrue(received.await(3, TimeUnit.SECONDS))
            assertTrue(pending.get(8, TimeUnit.SECONDS) is HttpTimeoutException)
        } finally {
            release.countDown()
            pending.cancel(true)
            server.stop(0)
        }
    }

    private fun withGateway(status: Int, body: ByteArray, check: (ProgressHttp) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/sync/pull") { exchange ->
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { runCatching { it.write(body) } }
        }
        server.start()
        try {
            val remote = ProgressHttp(URI("http://127.0.0.1:${server.address.port}"), "t".repeat(43),
                UUID.randomUUID(), UUID.randomUUID())
            check(remote)
        } finally {
            server.stop(0)
        }
    }
}
