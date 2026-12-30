package reader.windows.ai

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import reader.windows.local.LocalLibrary
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DemoRagTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun desktopGatewayRejectsNonLoopbackBeforeSending() {
        val failure = assertFailsWith<IllegalArgumentException> {
            Gateway(URI.create("https://example.invalid"), "x".repeat(43), loopbackOnly = true)
        }
        assertEquals("DEMO_DESKTOP_GATEWAY_MUST_BE_LOOPBACK", failure.message)
    }

    @Test fun deniesBeforeNetworkAndVerifiesAfterStreamFailure() {
        val mapper = ObjectMapper()
        val calls = AtomicInteger()
        val library = LocalLibrary(folder.root.toPath().resolve("reader.db"))
        val source = folder.root.toPath().resolve("private-name.txt").apply { writeText("A private document showing the local evidence workflow.") }
        val document = library.import(source)
        assertTrue(library.processNext())
        val endpoint = "/api/v1/ai/queries"
        val queryId = "dfae49ea-790b-4afc-bc0c-30ce3b049af2"
        var excerptIds = emptyList<String>()
        var requestBody = ""
        var replaceBeforeResult = false
        val stub = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        stub.createContext(endpoint) { exchange ->
            calls.incrementAndGet()
            if (exchange.requestHeaders.getFirst("X-Contract-Version") != "1") {
                exchange.respond(400, "")
                return@createContext
            }
            when (exchange.requestURI.path) {
                endpoint -> {
                    requestBody = exchange.requestBody.readBytes().decodeToString()
                    excerptIds = mapper.readTree(requestBody).at("/evidencePackage/snippets").map { it.path("evidenceId").asText() }
                    exchange.respond(202, """{"queryId":"$queryId","resultUrl":"http://example.invalid/"}""")
                }
                "$endpoint/$queryId/events" -> exchange.respond(503, "")
                "$endpoint/$queryId" -> {
                    if (replaceBeforeResult) {
                        source.writeText("Changed while the query was running.")
                        library.import(source, document.id)
                    }
                    exchange.respond(200, """{"queryId":"$queryId","status":"completed",
                        "answerSchema":{"schemaVersion":"1","answer":"Demo","citationRefs":${mapper.writeValueAsString(excerptIds + "fake")}}}""")
                }
                else -> exchange.respond(404, "")
            }
        }
        stub.start()
        try {
            val rag = DemoRag(library, Gateway(URI.create("http://127.0.0.1:${stub.address.port}"), "x".repeat(43), loopbackOnly = true))
            assertNull(rag.ask(document.id, "evidence", "What is this?") { false })
            assertEquals(0, calls.get())
            assertEquals("EVIDENCE_CHANGED_BEFORE_SEND", assertFailsWith<IllegalStateException> {
                rag.ask(document.id, "evidence", "What is this?") {
                    source.writeText("A replacement while confirming.")
                    library.import(source, document.id)
                    true
                }
            }.message)
            assertEquals(0, calls.get())
            library.import(source.apply { writeText("A private document showing the local evidence workflow.") }, document.id)
            val answer = rag.ask(document.id, "evidence", "What is this?") { true }!!
            assertEquals(3, calls.get())
            assertEquals(listOf(CitationStatus.VERIFIED, CitationStatus.INVALID), answer.citations.map { it.status })
            assertTrue("private-name.txt" !in requestBody && document.id !in requestBody && "workflow." !in requestBody)
            val otherSource = folder.root.toPath().resolve("second-secret.txt").apply {
                writeText("Different evidence that should be cited independently in an across-files answer.")
            }
            val other = library.import(otherSource)
            while (library.processNext()) Unit
            assertNull(rag.askAcross("evidence", "Compare sources?") { excerpts ->
                assertEquals(setOf(document.id, other.id), excerpts.map { it.documentId }.toSet())
                false
            })
            assertEquals(3, calls.get())
            val across = rag.askAcross("evidence", "Compare sources?") { true }!!
            assertEquals(listOf(CitationStatus.VERIFIED, CitationStatus.VERIFIED, CitationStatus.INVALID),
                across.citations.map { it.status })
            assertEquals(setOf(document.id, other.id), across.citations.mapNotNull { it.evidence?.documentId }.toSet())
            assertTrue(listOf(source.fileName.toString(), otherSource.fileName.toString(), document.id, other.id)
                .none { it in requestBody })
            replaceBeforeResult = true
            val stale = rag.ask(document.id, "evidence", "What is this?") { true }!!
            assertEquals(CitationStatus.STALE, stale.citations.first().status)
        } finally {
            stub.stop(0)
        }
    }

    @Test fun fallsBackToPollingWhenTheEventStreamStaysOpen() {
        SlowStream().use { stub ->
            assertEquals("Demo", stub.answer().path("answer").textValue())
            assertEquals(1, stub.polls.get())
            assertTrue(stub.disconnected.await(2, TimeUnit.SECONDS))
        }
    }

    @Test fun interruptingTheAnswerClosesTheEventStreamWithoutPolling() {
        SlowStream().use { stub ->
            val outcome = CompletableFuture<Pair<Throwable?, Boolean>>()
            val caller = Thread.ofVirtual().start {
                val failure = runCatching { stub.answer() }.exceptionOrNull()
                outcome.complete(failure to Thread.currentThread().isInterrupted)
            }
            try {
                assertTrue(stub.streaming.await(5, TimeUnit.SECONDS))
                caller.interrupt()
                val (failure, interrupted) = outcome.get(2, TimeUnit.SECONDS)
                assertIs<InterruptedException>(failure)
                assertTrue(stub.disconnected.await(2, TimeUnit.SECONDS))
                assertTrue(interrupted)
                assertEquals(0, stub.polls.get())
            assertEquals(0, stub.cancels.get())
            } finally {
                caller.interrupt()
                caller.join(5_000)
            }
        }
    }

    @Test fun explicitlyCancelsAnAcceptedQueryWhileTheCallerWaits() {
        SlowStream().use { stub ->
            val accepted = CompletableFuture<String>()
            val outcome = CompletableFuture<Throwable?>()
            val caller = Thread.ofVirtual().start {
                outcome.complete(runCatching { stub.answer { accepted.complete(it) } }.exceptionOrNull())
            }
            try {
                val id = accepted.get(5, TimeUnit.SECONDS)
                assertTrue(stub.streaming.await(5, TimeUnit.SECONDS))
                assertEquals("cancelled", stub.gateway().cancel(id))
                assertEquals("AI_QUERY_CANCELLED", outcome.get(5, TimeUnit.SECONDS)?.message)
                assertEquals(1, stub.cancels.get())
                assertEquals(1, stub.polls.get())
            } finally {
                caller.interrupt()
                caller.join(5_000)
            }
        }
    }

    @Test fun reportsCompletedRatherThanClaimingCancellation() {
        SlowStream(alreadyCompleted = true).use { stub ->
            assertEquals("INVALID_AI_QUERY_ID", assertFailsWith<IllegalArgumentException> {
                stub.gateway().cancel("1-1-1-1-1")
            }.message)
            assertEquals(0, stub.cancels.get())
            assertEquals("completed", stub.gateway().cancel(stub.queryId))
            assertEquals(1, stub.cancels.get())
        }
    }

    @Test fun doesNotConfirmCancellationFromAMismatchedResponse() {
        SlowStream(mismatch = true).use { stub ->
            assertEquals("AI_CANCEL_MISMATCH", assertFailsWith<IllegalStateException> {
                stub.gateway().cancel(stub.queryId)
            }.message)
            assertEquals(1, stub.cancels.get())
        }
    }

    private class SlowStream(private val alreadyCompleted: Boolean = false, private val mismatch: Boolean = false) : AutoCloseable {
        private val endpoint = "/api/v1/ai/queries"
        val queryId = "dfae49ea-790b-4afc-bc0c-30ce3b049af2"
        val streaming = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val polls = AtomicInteger()
        val cancels = AtomicInteger()
        private val cancelled = AtomicBoolean()
        private val workers = Executors.newVirtualThreadPerTaskExecutor()
        private val stub = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        init {
            stub.executor = workers
            stub.createContext(endpoint) { exchange ->
                exchange.use {
                    when (exchange.requestURI.path) {
                        endpoint -> {
                            exchange.requestBody.readAllBytes()
                            exchange.respond(202, """{"queryId":"$queryId"}""")
                        }
                        "$endpoint/$queryId/events" -> stream(exchange)
                        "$endpoint/$queryId/cancel" -> cancel(exchange)
                        "$endpoint/$queryId" -> {
                            polls.incrementAndGet()
                            if (cancelled.get()) exchange.respond(200, """{"queryId":"$queryId","status":"cancelled"}""")
                            else exchange.respond(200, """{"queryId":"$queryId","status":"completed",
                                "answerSchema":{"answer":"Demo"}}""")
                        }
                        else -> exchange.respond(404, "")
                    }
                }
            }
            stub.start()
        }

        fun gateway() = Gateway(URI.create("http://127.0.0.1:${stub.address.port}"), "x".repeat(43))

        fun answer(onAccepted: (String) -> Unit = {}) = gateway()
            .answer("Synthetic question", Evidence("local", "test-version", 0, 0, "Synthetic evidence"), onAccepted)

        private fun cancel(exchange: HttpExchange) {
            cancels.incrementAndGet()
            val headers = exchange.requestHeaders
            if (exchange.requestMethod != "POST" || headers.getFirst("Authorization") != "Bearer ${"x".repeat(43)}" ||
                headers.getFirst("X-Contract-Version") != "1" ||
                headers.getFirst("Idempotency-Key").isNullOrBlank() || exchange.requestBody.read() != -1) {
                exchange.respond(400, "")
                return
            }
            val status = if (alreadyCompleted) "completed" else "cancelled"
            val resultId = if (mismatch) "00000000-0000-0000-0000-000000000000" else queryId
            cancelled.set(!alreadyCompleted)
            exchange.respond(200, """{"queryId":"$resultId","status":"$status","cancelRequested":${!alreadyCompleted},
                "finalAlreadyAvailable":$alreadyCompleted}""")
        }

        private fun stream(exchange: HttpExchange) {
            exchange.responseHeaders.set("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            val heartbeat = ": processing\n\n".encodeToByteArray()
            try {
                repeat(400) {
                    if (cancelled.get()) return
                    exchange.responseBody.write(heartbeat)
                    exchange.responseBody.flush()
                    streaming.countDown()
                    Thread.sleep(25)
                }
            } catch (_: IOException) {
                disconnected.countDown()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        override fun close() {
            stub.stop(0)
            workers.shutdownNow()
        }
    }
}

private fun HttpExchange.respond(status: Int, body: String) {
    val bytes = body.encodeToByteArray()
    sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}
