package reader.windows.sync

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

internal class ProgressHttp(origin: URI, private val token: String, private val session: UUID, private val device: UUID) : ProgressRemote {
    private val mapper = ObjectMapper()
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build()
    private val origin: URI
    val scope: String get() = "$origin/$session/$device"

    init {
        require(origin.scheme == "http" && origin.host == "127.0.0.1" && origin.userInfo == null &&
            origin.path in setOf("", "/") && origin.query == null && origin.fragment == null && origin.port in -1..65535) {
            "SYNC_LOOPBACK_GATEWAY_REQUIRED"
        }
        require(token.matches(Regex("[A-Za-z0-9_-]{43}"))) { "INVALID_ACCESS_TOKEN" }
        this.origin = URI("http", null, "127.0.0.1", origin.port.takeUnless { it == 80 } ?: -1, null, null, null)
    }

    override fun validateSession() {
        val response = send(request("session/current").GET().build())
        check(response.path("sessionId").asText() == session.toString() && response.path("deviceId").asText() == device.toString()) {
            "SYNC_SESSION_MISMATCH"
        }
    }

    override fun pull(cursor: String?): ProgressBatch {
        val target = "sync/pull?limit=100" + (cursor?.let { "&cursor=${URLEncoder.encode(it, Charsets.UTF_8)}" } ?: "")
        val response = send(request(target).GET().build())
        val checkpoint = Checkpoint(response.number("syncEpoch", 1), response.number("serverRevision", 0),
            response.path("nextCursor").textValue()?.takeIf { it.length in 1..2048 } ?: error("SYNC_INVALID_RESPONSE"))
        val changes = response.path("changes")
        check(changes.isArray && changes.size() <= 100) { "SYNC_INVALID_RESPONSE" }
        val progress = changes.filter { it.path("entityType").asText() == "READING_PROGRESS" }.map { it.toProgress(checkpoint.revision) }
        return ProgressBatch(checkpoint, progress, changes.map { it.number("revision", 1) })
    }

    override fun push(id: String, body: String): Long {
        val response = send(request("sync/push").header("Idempotency-Key", id).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build())
        val operations = response.path("operationResults")
        check(operations.isArray && operations.size() == 1 && operations[0].path("operationId").asText() == id) { "SYNC_INVALID_RESPONSE" }
        return operations[0].number("revision", 1).also { check(it <= response.number("confirmedRevision", 1)) { "SYNC_INVALID_RESPONSE" } }
    }

    private fun JsonNode.toProgress(serverRevision: Long): RemoteProgress {
        val revision = number("revision", 1)
        val entity = UUID.fromString(path("entityId").asText()).toString()
        val deleted = path("deleted")
        check(revision <= serverRevision && deleted.isBoolean) { "SYNC_INVALID_RESPONSE" }
        if (deleted.booleanValue()) return RemoteProgress(entity, revision, null, null, true)
        val payload = path("payload")
        val version = payload.path("documentVersionHash").asText()
        val percent = payload.number("progressPercent", 0)
        check(version.matches(Regex("[a-f0-9]{64}")) && percent <= 100) { "SYNC_INVALID_RESPONSE" }
        return RemoteProgress(entity, revision, version, percent.toInt(), false)
    }

    private fun JsonNode.number(field: String, minimum: Long): Long = path(field).let {
        check(it.isIntegralNumber && it.canConvertToLong() && it.longValue() >= minimum) { "SYNC_INVALID_RESPONSE" }
        it.longValue()
    }

    private fun request(path: String) = HttpRequest.newBuilder(origin.resolve("/api/v1/$path")).timeout(Duration.ofSeconds(5))
        .header("Accept", "application/json").header("X-Contract-Version", "1").header("Authorization", "Bearer $token")

    private fun send(request: HttpRequest): JsonNode {
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        check(response.body().length <= 450_000) { "SYNC_INVALID_RESPONSE" }
        val payload = runCatching { mapper.readTree(response.body()) }.getOrNull()
        if (response.statusCode() != 200) {
            val code = payload?.path("code")?.asText()?.takeIf { it.matches(Regex("[A-Z_]{3,64}")) }
                ?: "SYNC_HTTP_${response.statusCode()}"
            throw SyncRejected(code, response.statusCode() == 409)
        }
        return checkNotNull(payload?.takeIf(JsonNode::isObject)) { "SYNC_INVALID_RESPONSE" }
    }
}
