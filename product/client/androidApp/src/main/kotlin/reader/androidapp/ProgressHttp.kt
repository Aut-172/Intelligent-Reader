package reader.androidapp

import reader.core.ShortNoteChangeFeed
import reader.core.ShortNoteFeedChange
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class ProgressCheckpoint(val epoch: Long, val revision: Long, val cursor: String)
internal data class RemoteProgress(val entityId: String, val revision: Long, val version: String?, val percent: Int?, val deleted: Boolean)
internal data class ProgressBatch(val checkpoint: ProgressCheckpoint, val changes: List<RemoteProgress>,
                                  val revisions: List<Long> = changes.map { it.revision })
internal data class ShortNoteFeedBatch(val checkpoint: ProgressCheckpoint, val changes: List<ShortNoteFeedChange>,
                                       val revisions: List<Long>)
internal class ProgressHttpRejected(val code: String, val conflict: Boolean) : IllegalStateException(code)
private data class PullPage(val checkpoint: ProgressCheckpoint, val entries: List<Map<String, Any?>>,
                            val revisions: List<Long>)

internal class ProgressHttp(origin: URI, private val credential: () -> String?,
                            private val session: UUID, private val device: UUID) {
    private val base: String
    val scope: String get() = "$base/$session/$device"

    init {
        require(origin.port in 1..65535 && origin.toASCIIString() == "http://127.0.0.1:${origin.port}") {
            "SYNC_LOOPBACK_GATEWAY_REQUIRED"
        }
        base = origin.toASCIIString()
    }

    fun validateSession() {
        val reply = send("session/current")
        check(reply.string("sessionId") == session.toString() && reply.string("deviceId") == device.toString()) {
            "SYNC_SESSION_MISMATCH"
        }
    }

    fun pull(cursor: String? = null): ProgressBatch {
        val page = pullPage(cursor)
        return ProgressBatch(page.checkpoint, page.entries.filter { it.string("entityType") == "READING_PROGRESS" }
            .map { it.progress(page.checkpoint.revision) }, page.revisions)
    }

    fun pullShortNoteFeedPage(cursor: String? = null): ShortNoteFeedBatch {
        val page = pullPage(cursor)
        val changes = page.entries.filter {
            it.string("entityType") in setOf("SHORT_NOTE", "SHORT_NOTE_CONFLICT")
        }.mapNotNull { entry ->
            val entity = entry.string("entityId")
            check(runCatching { UUID.fromString(entity).toString() == entity }.getOrDefault(false)) {
                "SYNC_INVALID_RESPONSE"
            }
            val deleted = entry["deleted"] as? Boolean ?: error("SYNC_INVALID_RESPONSE")
            check(!deleted || entry["payload"] == null) { "SYNC_INVALID_RESPONSE" }
            val payload = if (deleted) emptyMap() else entry["payload"].objectValue().feedPayload()
            runCatching {
                ShortNoteChangeFeed.parse(entry.number("revision", 1), entry.string("entityType"), entity,
                    deleted, payload)
            }.getOrElse { throw IllegalStateException("SYNC_INVALID_RESPONSE", it) }
        }
        return ShortNoteFeedBatch(page.checkpoint, changes, page.revisions)
    }

    private fun pullPage(cursor: String?): PullPage {
        require(cursor == null || cursor.length in 1..2048) { "SYNC_INVALID_CURSOR" }
        val target = "sync/pull?limit=100" + (cursor?.let { "&cursor=${URLEncoder.encode(it, "UTF-8")}" } ?: "")
        val reply = send(target)
        val checkpoint = ProgressCheckpoint(reply.number("syncEpoch", 1), reply.number("serverRevision", 0),
            reply.string("nextCursor").also { check(it.length in 1..2048) { "SYNC_INVALID_RESPONSE" } })
        val changes = reply.list("changes")
        check(changes.size <= 100) { "SYNC_INVALID_RESPONSE" }
        val entries = changes.map { it.objectValue() }
        val revisions = entries.map { it.number("revision", 1) }
        check(revisions.all { it <= checkpoint.revision } &&
            revisions.zipWithNext().all { (previous, current) -> current > previous && current - previous == 1L }) {
            "SYNC_INVALID_RESPONSE"
        }
        if (cursor == null) {
            check(if (checkpoint.revision == 0L) revisions.isEmpty() else revisions.firstOrNull() == 1L) {
                "SYNC_INVALID_RESPONSE"
            }
        }
        return PullPage(checkpoint, entries, revisions)
    }

    fun push(id: String, body: String): Long {
        require(id.matches(Regex("[A-Za-z0-9_-]{8,128}"))) { "SYNC_INVALID_OPERATION_ID" }
        val bytes = body.toByteArray(Charsets.UTF_8)
        require(bytes.size in 1..64_000) { "SYNC_INVALID_REQUEST" }
        validatePush(id, bytes)
        val reply = send("sync/push", bytes, id)
        val operations = reply.list("operationResults")
        check(operations.size == 1 && operations[0].objectValue().string("operationId") == id) { "SYNC_INVALID_RESPONSE" }
        return operations[0].objectValue().number("revision", 1).also {
            check(it <= reply.number("confirmedRevision", 1)) { "SYNC_INVALID_RESPONSE" }
        }
    }

    private fun validatePush(id: String, bytes: ByteArray) {
        val request = runCatching { ProgressJson.parse(bytes).objectValue() }.getOrNull()
            ?: throw IllegalArgumentException("SYNC_INVALID_REQUEST")
        require(request.keys == setOf("deviceId", "syncEpoch", "baseRevision", "operations") &&
            request.string("deviceId") == device.toString()) { "SYNC_INVALID_REQUEST" }
        val epoch = request.number("syncEpoch", 1)
        request.number("baseRevision", 0)
        val operations = request.list("operations")
        require(operations.size == 1) { "SYNC_INVALID_REQUEST" }
        val operation = operations.single().objectValue()
        require(operation.keys == setOf("operationId", "entityType", "entityId", "operationType",
            "baseRevision", "syncEpoch", "payloadSchemaVersion", "payload", "clientCreatedAt") &&
            operation.string("operationId") == id && operation.string("entityType") == "READING_PROGRESS" &&
            operation.number("syncEpoch", 1) == epoch && operation.number("payloadSchemaVersion", 1) == 1L &&
            runCatching { UUID.fromString(operation.string("entityId")).toString() == operation.string("entityId") }
                .getOrDefault(false) && operation.string("clientCreatedAt").length in 1..64) { "SYNC_INVALID_REQUEST" }
        operation.number("baseRevision", 0)
        when (operation.string("operationType")) {
            "DELETE" -> require(operation["payload"] == null) { "SYNC_INVALID_REQUEST" }
            "UPSERT" -> {
                val payload = operation["payload"].objectValue()
                require(payload.keys == setOf("documentVersionHash", "progressPercent") &&
                    payload.string("documentVersionHash").matches(Regex("[a-f0-9]{64}")) &&
                    payload.number("progressPercent", 0) <= 100) { "SYNC_INVALID_REQUEST" }
            }
            else -> throw IllegalArgumentException("SYNC_INVALID_REQUEST")
        }
    }

    private fun send(path: String, body: ByteArray? = null, id: String? = null): Map<String, Any?> {
        val token = credential() ?: throw ProgressHttpRejected("AUTH_REQUIRED", false)
        require(token.matches(Regex("[A-Za-z0-9_-]{43}"))) { "INVALID_ACCESS_TOKEN" }
        val target = URI("$base/api/v1/$path").toURL()
        val connection = AtomicReference<HttpURLConnection>()
        val cancelled = AtomicBoolean(false)
        fun ensureActive() {
            if (cancelled.get() || Thread.currentThread().isInterrupted) throw IOException("SYNC_RESPONSE_TIMEOUT")
        }
        val exchange = FutureTask {
            val opened = target.openConnection(Proxy.NO_PROXY) as HttpURLConnection
            try {
                connection.set(opened)
                ensureActive()
                opened.instanceFollowRedirects = false
                opened.connectTimeout = 3_000
                opened.readTimeout = 5_000
                opened.useCaches = false
                opened.requestMethod = if (body == null) "GET" else "POST"
                opened.setRequestProperty("Accept", "application/json")
                opened.setRequestProperty("X-Contract-Version", "1")
                opened.setRequestProperty("Authorization", "Bearer $token")
                if (body != null) {
                    opened.setRequestProperty("Content-Type", "application/json")
                    opened.setRequestProperty("Idempotency-Key", id)
                    opened.doOutput = true
                    opened.setFixedLengthStreamingMode(body.size)
                    ensureActive()
                    opened.outputStream.use { it.write(body) }
                }
                ensureActive()
                val status = opened.responseCode
                val stream = if (status in 200..299) opened.inputStream else opened.errorStream
                val response = stream?.use { input ->
                    val bytes = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count == -1) break
                        check(count <= 450_000 - bytes.size()) { "SYNC_INVALID_RESPONSE" }
                        bytes.write(buffer, 0, count)
                    }
                    bytes.toByteArray()
                } ?: ByteArray(0)
                status to response
            } finally { opened.disconnect() }
        }
        Thread(exchange, "progress-http").apply { isDaemon = true; start() }
        val (status, bytes) = try {
            exchange.get(5, TimeUnit.SECONDS)
        } catch (failure: TimeoutException) {
            cancelled.set(true)
            exchange.cancel(true)
            throw IOException("SYNC_RESPONSE_TIMEOUT", failure)
        } catch (failure: InterruptedException) {
            cancelled.set(true)
            exchange.cancel(true)
            Thread.currentThread().interrupt()
            throw failure
        } catch (failure: ExecutionException) {
            throw (failure.cause ?: failure)
        } finally {
            connection.get()?.disconnect()
        }
        val reply = runCatching { ProgressJson.parse(bytes).objectValue() }.getOrNull()
        if (status != 200) {
            val code = (reply?.get("code") as? String)?.takeIf { it.matches(Regex("[A-Z_]{3,64}")) }
                ?: "SYNC_HTTP_$status"
            throw ProgressHttpRejected(code, status == 409)
        }
        return checkNotNull(reply) { "SYNC_INVALID_RESPONSE" }
    }

    private fun Map<String, Any?>.progress(serverRevision: Long): RemoteProgress {
        val revision = number("revision", 1)
        val entity = string("entityId")
        check(runCatching { UUID.fromString(entity).toString() == entity }.getOrDefault(false) && revision <= serverRevision) {
            "SYNC_INVALID_RESPONSE"
        }
        val deleted = get("deleted") as? Boolean ?: error("SYNC_INVALID_RESPONSE")
        if (deleted) return RemoteProgress(entity, revision, null, null, true)
        val payload = get("payload").objectValue()
        val version = payload.string("documentVersionHash")
        val percent = payload.number("progressPercent", 0)
        check(version.matches(Regex("[a-f0-9]{64}")) && percent <= 100) { "SYNC_INVALID_RESPONSE" }
        return RemoteProgress(entity, revision, version, percent.toInt(), false)
    }
}

private fun Map<String, Any?>.feedPayload(): Map<String, Any?> = mapValues { (_, value) ->
    if (value is ProgressJson.Number) value.text.toLongOrNull() ?: value else value
}

private fun Any?.objectValue(): Map<String, Any?> {
    @Suppress("UNCHECKED_CAST")
    return this as? Map<String, Any?> ?: error("SYNC_INVALID_RESPONSE")
}
private fun Map<String, Any?>.string(name: String): String = get(name) as? String ?: error("SYNC_INVALID_RESPONSE")
private fun Map<String, Any?>.list(name: String): List<Any?> = get(name) as? List<*> ?: error("SYNC_INVALID_RESPONSE")
private fun Map<String, Any?>.number(name: String, minimum: Long): Long {
    val value = (get(name) as? ProgressJson.Number)?.text?.toLongOrNull() ?: error("SYNC_INVALID_RESPONSE")
    check(value >= minimum) { "SYNC_INVALID_RESPONSE" }
    return value
}

private class ProgressJson(private val text: String) {
    data class Number(val text: String)
    private var index = 0

    private fun whitespace() { while (index < text.length && text[index] in " \t\r\n") index++ }
    private fun take(char: Char) {
        whitespace()
        check(index < text.length && text[index++] == char) { "SYNC_INVALID_RESPONSE" }
    }

    private fun value(depth: Int): Any? {
        check(depth <= 24) { "SYNC_INVALID_RESPONSE" }
        whitespace()
        check(index < text.length) { "SYNC_INVALID_RESPONSE" }
        return when (text[index]) {
            '{' -> {
                take('{')
                val result = linkedMapOf<String, Any?>()
                whitespace()
                if (text.getOrNull(index) != '}') while (true) {
                    val key = string()
                    take(':')
                    val entry = value(depth + 1)
                    check(!result.containsKey(key)) { "SYNC_INVALID_RESPONSE" }
                    result[key] = entry
                    whitespace()
                    if (text.getOrNull(index) != ',') break
                    index++
                }
                take('}')
                result
            }
            '[' -> {
                take('[')
                val result = mutableListOf<Any?>()
                whitespace()
                if (text.getOrNull(index) != ']') while (true) {
                    result.add(value(depth + 1))
                    whitespace()
                    if (text.getOrNull(index) != ',') break
                    index++
                }
                take(']')
                result
            }
            '"' -> string()
            't', 'f', 'n' -> {
                val literal = when (text[index]) { 't' -> "true"; 'f' -> "false"; else -> "null" }
                check(text.startsWith(literal, index)) { "SYNC_INVALID_RESPONSE" }
                index += literal.length
                when (literal) { "true" -> true; "false" -> false; else -> null }
            }
            else -> number()
        }
    }

    private fun string(): String {
        take('"')
        val result = StringBuilder()
        while (index < text.length) {
            val char = text[index++]
            if (char == '"') return result.toString()
            if (char == '\\') {
                check(index < text.length) { "SYNC_INVALID_RESPONSE" }
                when (val escaped = text[index++]) {
                    '"', '\\', '/' -> result.append(escaped)
                    'b' -> result.append('\b')
                    'f' -> result.append('\u000c')
                    'n' -> result.append('\n')
                    'r' -> result.append('\r')
                    't' -> result.append('\t')
                    'u' -> {
                        check(index + 4 <= text.length) { "SYNC_INVALID_RESPONSE" }
                        result.append(text.substring(index, index + 4).toIntOrNull(16)?.toChar()
                            ?: error("SYNC_INVALID_RESPONSE"))
                        index += 4
                    }
                    else -> error("SYNC_INVALID_RESPONSE")
                }
            } else {
                check(char >= ' ') { "SYNC_INVALID_RESPONSE" }
                result.append(char)
            }
        }
        error("SYNC_INVALID_RESPONSE")
    }

    private fun number(): Number {
        val start = index
        if (text[index] == '-') index++
        check(index < text.length) { "SYNC_INVALID_RESPONSE" }
        if (text[index] == '0') index++ else {
            check(text[index] in '1'..'9') { "SYNC_INVALID_RESPONSE" }
            while (index < text.length && text[index] in '0'..'9') index++
        }
        if (text.getOrNull(index) == '.') {
            index++
            val fractional = index
            while (index < text.length && text[index] in '0'..'9') index++
            check(index > fractional) { "SYNC_INVALID_RESPONSE" }
        }
        if (text.getOrNull(index) == 'e' || text.getOrNull(index) == 'E') {
            index++
            if (text.getOrNull(index) == '+' || text.getOrNull(index) == '-') index++
            val exponent = index
            while (index < text.length && text[index] in '0'..'9') index++
            check(index > exponent) { "SYNC_INVALID_RESPONSE" }
        }
        return Number(text.substring(start, index))
    }

    companion object {
        fun parse(bytes: ByteArray): Any? {
            val text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            val parser = ProgressJson(text)
            val value = parser.value(0)
            parser.whitespace()
            check(parser.index == text.length) { "SYNC_INVALID_RESPONSE" }
            return value
        }
    }
}
