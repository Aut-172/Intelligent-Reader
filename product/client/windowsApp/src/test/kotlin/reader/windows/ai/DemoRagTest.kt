package reader.windows.ai

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import reader.windows.local.LocalLibrary
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DemoRagTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun deniesBeforeNetworkAndVerifiesAfterStreamFailure() {
        val mapper = ObjectMapper()
        val calls = AtomicInteger()
        val library = LocalLibrary(folder.root.toPath().resolve("reader.db"))
        val source = folder.root.toPath().resolve("private-name.txt").apply { writeText("A private document showing the local evidence workflow.") }
        val document = library.import(source)
        assertTrue(library.processNext())
        val endpoint = "/api/v1/ai/queries"
        val queryId = "dfae49ea-790b-4afc-bc0c-30ce3b049af2"
        var excerptId = ""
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
                    excerptId = mapper.readTree(requestBody).at("/evidencePackage/snippets/0/evidenceId").asText()
                    exchange.respond(202, """{"queryId":"$queryId","resultUrl":"http://example.invalid/"}""")
                }
                "$endpoint/$queryId/events" -> exchange.respond(503, "")
                "$endpoint/$queryId" -> {
                    if (replaceBeforeResult) {
                        source.writeText("Changed while the query was running.")
                        library.import(source, document.id)
                    }
                    exchange.respond(200, """{"queryId":"$queryId","status":"completed",
                        "answerSchema":{"schemaVersion":"1","answer":"Demo","citationRefs":["$excerptId","fake"]}}""")
                }
                else -> exchange.respond(404, "")
            }
        }
        stub.start()
        try {
            val rag = DemoRag(library, Gateway(URI.create("http://127.0.0.1:${stub.address.port}"), "x".repeat(43)))
            assertNull(rag.ask(document.id, "evidence", "What is this?") { false })
            assertEquals(0, calls.get())
            val answer = rag.ask(document.id, "evidence", "What is this?") { true }!!
            assertEquals(3, calls.get())
            assertEquals(listOf(CitationStatus.VERIFIED, CitationStatus.INVALID), answer.citations.map { it.status })
            assertTrue("private-name.txt" !in requestBody && document.id !in requestBody && "workflow." !in requestBody)
            replaceBeforeResult = true
            val stale = rag.ask(document.id, "evidence", "What is this?") { true }!!
            assertEquals(CitationStatus.STALE, stale.citations.first().status)
        } finally {
            stub.stop(0)
        }
    }

    private fun HttpExchange.respond(status: Int, body: String) {
        val bytes = body.encodeToByteArray()
        sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
