package reader.windows.sync

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import reader.core.ShortNoteChangeFeed
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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
        val revisions = changes.map { it.number("revision", 1) }
        check(revisions.all { it <= checkpoint.revision } &&
            revisions.zipWithNext().all { (previous, current) -> current - 1 == previous }) { "SYNC_INVALID_RESPONSE" }
        if (cursor == null) {
            check(if (checkpoint.revision == 0L) revisions.isEmpty() else revisions.firstOrNull() == 1L) {
                "SYNC_INVALID_RESPONSE"
            }
        }
        val progress = changes.filter { it.path("entityType").asText() == "READING_PROGRESS" }.map { it.toProgress(checkpoint.revision) }
        return ProgressBatch(checkpoint, progress, revisions)
    }

    internal fun pullNotes(previous: NotePullCheckpoint? = null): NotePullPage {
        check(previous == null || previous.scope == scope) { "SYNC_SCOPE_MISMATCH" }
        validateSession()
        val cursor = previous?.cursor
        val target = "sync/pull?limit=100" + (cursor?.let { "&cursor=${URLEncoder.encode(it, Charsets.UTF_8)}" } ?: "")
        val response = send(request(target).GET().build())
        val epoch = response.number("syncEpoch", 1)
        val serverRevision = response.number("serverRevision", 0)
        val nextCursor = response.path("nextCursor").textValue()?.takeIf { it.length in 1..2048 }
            ?: error("SYNC_INVALID_RESPONSE")
        check(previous == null || (epoch == previous.epoch && serverRevision >= previous.serverRevision)) {
            "SYNC_REBASE_REQUIRED"
        }
        val changes = response.path("changes")
        check(changes.isArray && changes.size() <= 100) { "SYNC_INVALID_RESPONSE" }
        var consumed = previous?.consumedRevision ?: 0L
        val notes = changes.map { change ->
            val revision = change.number("revision", 1)
            check(revision <= serverRevision && revision - 1 == consumed) { "SYNC_INVALID_RESPONSE" }
            consumed = revision
            val entityType = change.path("entityType").textValue()?.takeIf { it.isNotBlank() }
                ?: error("SYNC_INVALID_RESPONSE")
            val entityId = change.path("entityId").textValue()
                ?.let { runCatching { UUID.fromString(it).toString() }.getOrNull() }
                ?: error("SYNC_INVALID_RESPONSE")
            val deleted = change.path("deleted")
            check(deleted.isBoolean) { "SYNC_INVALID_RESPONSE" }
            if (entityType != "SHORT_NOTE" && entityType != "SHORT_NOTE_CONFLICT") return@map null
            val payload = change.path("payload")
            check(payload.isObject) { "SYNC_INVALID_RESPONSE" }
            try {
                val fields: Map<String, Any?> = mapper.convertValue(payload, object : TypeReference<Map<String, Any?>>() {})
                ShortNoteChangeFeed.parse(revision, entityType, entityId, deleted.booleanValue(), fields)
            } catch (exception: IllegalArgumentException) {
                throw IllegalStateException("SYNC_INVALID_RESPONSE", exception)
            }
        }.filterNotNull()
        check(if (changes.size() == 0) consumed == serverRevision else nextCursor != cursor) { "SYNC_INVALID_RESPONSE" }
        return NotePullPage(NotePullCheckpoint(scope, epoch, serverRevision, consumed, nextCursor), notes)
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
        val started = System.nanoTime()
        val pending = client.sendAsync(request, HttpResponse.BodyHandler { BoundedBody() })
        val response = try {
            val remaining = request.timeout().orElseThrow().toNanos() - (System.nanoTime() - started)
            if (remaining <= 0) throw TimeoutException()
            pending.get(remaining, TimeUnit.NANOSECONDS)
        } catch (exception: InterruptedException) {
            pending.cancel(true)
            throw exception
        } catch (exception: TimeoutException) {
            pending.cancel(true)
            throw HttpTimeoutException("SYNC_RESPONSE_TIMEOUT")
        } catch (exception: ExecutionException) {
            if (generateSequence(exception.cause) { it.cause }.any { it is ResponseTooLarge }) {
                error("SYNC_INVALID_RESPONSE")
            }
            when (val cause = exception.cause) {
                is IOException -> throw cause
                is RuntimeException -> throw cause
                else -> throw IOException("SYNC_HTTP_EXCHANGE_FAILED", cause)
            }
        }
        val payload = runCatching { mapper.readTree(response.body()) }.getOrNull()
        if (response.statusCode() != 200) {
            val code = payload?.path("code")?.asText()?.takeIf { it.matches(Regex("[A-Z_]{3,64}")) }
                ?: "SYNC_HTTP_${response.statusCode()}"
            throw SyncRejected(code, response.statusCode() == 409)
        }
        return checkNotNull(payload?.takeIf(JsonNode::isObject)) { "SYNC_INVALID_RESPONSE" }
    }

    private class BoundedBody : HttpResponse.BodySubscriber<ByteArray> {
        private val bytes = ByteArrayOutputStream()
        private val result = CompletableFuture<ByteArray>()
        private lateinit var subscription: Flow.Subscription

        override fun getBody(): CompletionStage<ByteArray> = result

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            subscription.request(1)
        }

        override fun onNext(buffers: List<ByteBuffer>) {
            if (result.isDone) return
            for (buffer in buffers) {
                if (buffer.remaining() > MAX_RESPONSE_BYTES - bytes.size()) {
                    result.completeExceptionally(ResponseTooLarge())
                    subscription.cancel()
                    return
                }
                val chunk = ByteArray(buffer.remaining())
                buffer.get(chunk)
                bytes.write(chunk)
            }
            subscription.request(1)
        }

        override fun onError(error: Throwable) { result.completeExceptionally(error) }
        override fun onComplete() { result.complete(bytes.toByteArray()) }
    }

    private class ResponseTooLarge : IOException("SYNC_INVALID_RESPONSE")

    private companion object {
        const val MAX_RESPONSE_BYTES = 450_000
    }
}
