package reader.windows

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LivePilotClientTest {
    private val secret = "operator-secret-for-local-test-only-123456"

    @Test fun loopbackReadinessPreviewAndConfirmedRun() {
        val attemptId = UUID.randomUUID().toString()
        val calls = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/internal/pilot") { exchange ->
            val body = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
            assertEquals(secret, exchange.requestHeaders.getFirst("X-Pilot-Operator-Secret"))
            calls += "${exchange.requestMethod} ${exchange.requestURI.path}"
            val response = when (exchange.requestURI.path) {
                "/internal/pilot/readiness" -> """{"code":"PILOT_PREVIEW_AVAILABLE"}"""
                "/internal/pilot/preview" -> """{"attemptId":"${attemptId}","request":{"model":"gpt-6-sol"}}"""
                "/internal/pilot/run" -> {
                    val sent = com.fasterxml.jackson.databind.ObjectMapper().readTree(body)
                    assertEquals(attemptId, sent.path("attemptId").asText())
                    assertEquals("APPROVE ONE LIVE SYNTHETIC REQUEST", sent.path("acknowledgement").asText())
                    assertEquals(2, sent.size())
                    """{"status":"COMPLETED","answer":"Five","citationRefs":["e1"]}"""
                }
                else -> error("unexpected route")
            }
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val client = LivePilotClient("http://127.0.0.1:${server.address.port}", secret)
            assertEquals("PILOT_PREVIEW_AVAILABLE", client.readiness().path("code").asText())
            assertEquals(attemptId, client.preview().path("attemptId").asText())
            assertEquals("COMPLETED", client.run(attemptId).path("status").asText())
            assertEquals(listOf("GET /internal/pilot/readiness", "POST /internal/pilot/preview",
                "POST /internal/pilot/run"), calls)
        } finally {
            server.stop(0)
        }
    }

    @Test fun rejectsNonLoopbackOrImplicitProxyDestinations() {
        listOf("https://127.0.0.1:8080", "http://localhost:8080", "http://192.168.1.2:8080",
            "http://127.0.0.1:8080/other", "http://127.0.0.1:8080?redirect=1")
            .forEach { assertFailsWith<IllegalArgumentException> { LivePilotClient(it, secret) } }
        assertFailsWith<IllegalArgumentException> { LivePilotClient("http://127.0.0.1:8080", "short") }
        assertTrue(LivePilotClient("http://127.0.0.1:8080", secret).endpoint.endsWith("/internal/pilot"))
    }
}
