package reader.windows.sync

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NotePullHttpTest {
    private val mapper = ObjectMapper()
    private val session = UUID.randomUUID()
    private val device = UUID.randomUUID()
    private val noteId = UUID.randomUUID().toString()
    private val conflictId = UUID.randomUUID().toString()
    private val hash = "a".repeat(64)
    private val anchored = mapOf("documentVersionHash" to hash, "text" to "Fixture note",
        "anchorProfile" to "TEXT_V1", "anchorOrdinal" to 2)

    @Test fun pagesKeepFeedPositionAcrossLegacyAndNonNoteChanges() {
        val requests = AtomicInteger()
        withGateway({ cursor ->
            requests.incrementAndGet()
            when (cursor) {
                null -> batch(5, "page-1", listOf(
                    change(1, "READING_PROGRESS", payload = listOf("not inspected")),
                    change(2, "SHORT_NOTE", payload = mapOf("documentVersionHash" to hash, "text" to "legacy")),
                    change(3, "SHORT_NOTE", payload = anchored)))
                "page-1" -> batch(5, "page-2", listOf(
                    change(4, "SHORT_NOTE", deleted = true, payload = emptyMap<String, Any>()),
                    change(5, "SHORT_NOTE_CONFLICT", entityId = conflictId, payload = anchored + mapOf(
                        "originalNoteId" to noteId, "baseRevision" to 3, "sourceDeviceId" to device.toString(),
                        "clientCreatedAt" to "2026-01-01T00:00:00Z", "createdAt" to "2026-01-01T00:00:01Z"))))
                else -> error("Unexpected cursor: $cursor")
            }
        }) { remote ->
            val first = remote.pullNotes()
            assertEquals(3L, first.checkpoint.consumedRevision)
            assertEquals(5L, first.checkpoint.serverRevision)
            assertEquals(listOf(3L), first.changes.map { it.revision })
            assertEquals("Fixture note", first.changes.single().note?.text)
            assertFalse(first.changes.single().deleted)
            val second = remote.pullNotes(first.checkpoint)
            assertEquals(5L, second.checkpoint.consumedRevision)
            assertEquals(listOf(4L, 5L), second.changes.map { it.revision })
            assertTrue(second.changes.first().deleted)
            assertNull(second.changes.first().note)
            assertNotNull(second.changes.last().conflict)
            assertEquals(noteId, second.changes.last().conflict?.originalNoteId)
            assertEquals(2, requests.get())
        }
    }

    @Test fun rejectsMalformedPagesWithoutReturningCheckpoint() {
        val invalid = listOf(
            batch(2, "next", listOf(change(2, "SHORT_NOTE", payload = anchored))),
            batch(2, "next", listOf(change(1, "SHORT_NOTE", payload = anchored), change(1, "SHORT_NOTE", payload = anchored))),
            batch(1, "next", listOf(change(1, "SHORT_NOTE", payload = anchored + ("unknown" to true)))),
            batch(1, "next", listOf(change(1, "SHORT_NOTE", payload = mapOf("documentVersionHash" to hash,
                "text" to " ")))),
            batch(1, "next", listOf(change(1, "SHORT_NOTE_CONFLICT", payload = anchored))),
            batch(1, "next", listOf(change(1, "SHORT_NOTE", deleted = true, payload = anchored))),
            batch(1, "next", listOf(change(1, "SHORT_NOTE", payload = listOf("not an object")))),
            batch(1, "next", listOf(change(1, "SHORT_NOTE", payload = anchored).minus("deleted"))),
            batch(1, "next", listOf(change(1, "SHORT_NOTE", payload = anchored).plus("entityId" to "bad"))),
            batch(101, "next", (1..101).map { change(it, "READING_PROGRESS") }),
            batch(1, "next", emptyList())
        )
        invalid.forEach { body ->
            withGateway({ body }) { remote ->
                assertEquals("SYNC_INVALID_RESPONSE", assertFailsWith<IllegalStateException> { remote.pullNotes() }.message)
            }
        }
    }

    @Test fun refusesScopeAndEpochSwitchesBeforeContinuing() {
        withGateway({ cursor ->
            if (cursor == null) batch(2, "same", listOf(change(1, "SHORT_NOTE", payload = anchored)))
            else batch(2, "same", listOf(change(2, "SHORT_NOTE", payload = anchored)))
        }) { remote ->
            val first = remote.pullNotes()
            assertEquals("SYNC_INVALID_RESPONSE", assertFailsWith<IllegalStateException> {
                remote.pullNotes(first.checkpoint)
            }.message)
            assertEquals("SYNC_SCOPE_MISMATCH", assertFailsWith<IllegalStateException> {
                remote.pullNotes(first.checkpoint.copy(scope = "another account"))
            }.message)
        }
        withGateway({ cursor ->
            if (cursor == null) batch(2, "first", listOf(change(1, "SHORT_NOTE", payload = anchored)))
            else batch(2, "second", listOf(change(2, "SHORT_NOTE", payload = anchored)), epoch = 2)
        }) { remote ->
            assertEquals("SYNC_REBASE_REQUIRED", assertFailsWith<IllegalStateException> {
                remote.pullNotes(remote.pullNotes().checkpoint)
            }.message)
        }
    }

    @Test fun requiresMatchingSessionBeforeAnyPull() {
        withGateway({ batch(0, "zero", emptyList()) }, validSession = false) { remote ->
            assertEquals("SYNC_SESSION_MISMATCH", assertFailsWith<IllegalStateException> { remote.pullNotes() }.message)
        }
    }

    @Test fun emptyHeadIsAValidReadOnlyPage() {
        withGateway({ batch(0, "zero", emptyList()) }) { remote ->
            val page = remote.pullNotes()
            assertEquals(0L, page.checkpoint.consumedRevision)
            assertTrue(page.changes.isEmpty())
        }
    }

    private fun change(revision: Int, type: String, entityId: String = noteId, deleted: Boolean = false,
                       payload: Any = emptyMap<String, Any>()): Map<String, Any> = mapOf(
        "revision" to revision, "entityType" to type, "entityId" to entityId,
        "deleted" to deleted, "payload" to payload)

    private fun batch(revision: Int, cursor: String, changes: List<Map<String, Any>>, epoch: Int = 1): String =
        mapper.writeValueAsString(mapOf("syncEpoch" to epoch, "serverRevision" to revision,
            "nextCursor" to cursor, "changes" to changes))

    private fun withGateway(page: (String?) -> String, validSession: Boolean = true, check: (ProgressHttp) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/session/current") { exchange ->
            assertEquals("GET", exchange.requestMethod)
            val body = mapper.writeValueAsBytes(mapOf("sessionId" to (if (validSession) session else UUID.randomUUID()),
                "deviceId" to device))
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/api/v1/sync/pull") { exchange ->
            assertEquals("GET", exchange.requestMethod)
            assertEquals("Bearer ${"t".repeat(43)}", exchange.requestHeaders.getFirst("Authorization"))
            assertEquals("1", exchange.requestHeaders.getFirst("X-Contract-Version"))
            assertTrue(exchange.requestURI.rawQuery.startsWith("limit=100"))
            val cursor = exchange.requestURI.rawQuery.substringAfter("&cursor=", "").ifEmpty { null }
            val body = page(cursor).encodeToByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            check(ProgressHttp(URI("http://127.0.0.1:${server.address.port}"), "t".repeat(43), session, device))
        } finally {
            server.stop(0)
        }
    }
}
