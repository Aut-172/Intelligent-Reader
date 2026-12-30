package reader.windows.ai

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import reader.windows.local.Block
import reader.windows.local.Document
import reader.windows.local.LocalLibrary
import reader.windows.local.SearchHit
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal data class Evidence(
    val documentId: String, val version: String, val ordinal: Int, val start: Int, val text: String,
    val evidenceId: String = UUID.randomUUID().toString(), val locator: String = UUID.randomUUID().toString()
) {
    fun belongsTo(document: Document): Boolean = documentId == document.id && version == document.version

    fun matches(block: Block): Boolean = block.ordinal == ordinal && text.isNotEmpty() &&
        block.text.regionMatches(start, text, 0, text.length)
}

internal enum class CitationStatus { VERIFIED, STALE, INVALID }
internal data class Citation(val reference: String, val status: CitationStatus, val evidence: Evidence?)
internal data class Answer(val text: String, val citations: List<Citation>) {
    fun openableEvidence(document: Document): Evidence? = citations.firstNotNullOfOrNull { citation ->
        citation.evidence?.takeIf { citation.status == CitationStatus.VERIFIED && it.belongsTo(document) }
    }
}

internal class DemoRag(private val library: LocalLibrary, private val gateway: Gateway,
    private val semanticFallback: (String, String?) -> List<SearchHit> = { _, _ -> emptyList() }) {
    fun ask(documentId: String, searchPhrase: String, question: String,
        onAccepted: (String) -> Unit = {}, approve: (Evidence) -> Boolean): Answer? =
        askWithScope(documentId, searchPhrase, question, 1, onAccepted) { approve(it.single()) }

    fun askAcross(searchPhrase: String, question: String,
        onAccepted: (String) -> Unit = {}, approve: (List<Evidence>) -> Boolean): Answer? =
        askWithScope(null, searchPhrase, question, 3, onAccepted, approve)

    private fun askWithScope(documentId: String?, searchPhrase: String, question: String, maxSnippets: Int,
        onAccepted: (String) -> Unit, approve: (List<Evidence>) -> Boolean): Answer? {
        require(question.isNotBlank() && question.length <= 600) { "INVALID_QUESTION" }
        val hits = library.search(searchPhrase, documentId, 100).ifEmpty { semanticFallback(searchPhrase, documentId) }
        val evidence = hits.asSequence().mapNotNull { hit ->
            val source = hit.block.text
            if (source.length <= 16) return@mapNotNull null
            val center = source.indexOf(searchPhrase.trim(), ignoreCase = true).coerceAtLeast(0)
            var start = (center - 40).coerceAtLeast(0)
            val size = minOf(240, 600 / maxSnippets, source.length - 1)
            start = minOf(start, source.length - size)
            if (source[start].isLowSurrogate()) start--
            var end = start + size
            if (end < source.length && source[end].isLowSurrogate()) end--
            val snippet = source.substring(start, end)
            if (snippet.isBlank() || "://" in snippet || Regex("[A-Za-z]:[\\\\/]").containsMatchIn(snippet)) null
            else Evidence(hit.documentId, hit.version, hit.block.ordinal, start, snippet)
        }.distinctBy { it.version }.take(maxSnippets).toList()
        if (evidence.isEmpty() || !approve(evidence)) return null
        check(evidence.all { verify(it) == CitationStatus.VERIFIED }) { "EVIDENCE_CHANGED_BEFORE_SEND" }
        val answer = gateway.answer(question, evidence, onAccepted)
        val output = answer.path("answer").textValue()
        val references = answer.path("citationRefs")
        check(answer.path("schemaVersion").textValue() == "1" && output != null && output.length in 1..4_000 &&
            references.isArray && references.size() <= 10) { "INVALID_ANSWER_SCHEMA" }
        val byId = evidence.associateBy { it.evidenceId }
        val citations = references.map { node ->
            val cited = byId[node.textValue()]
            if (cited != null) Citation(cited.evidenceId, verify(cited), cited)
            else Citation("unrecognized", CitationStatus.INVALID, null)
        }.distinct()
        return Answer(output, citations)
    }

    private fun verify(evidence: Evidence): CitationStatus {
        val block = library.currentBlock(evidence.documentId, evidence.version, evidence.ordinal) ?: return CitationStatus.STALE
        return if (evidence.matches(block)) CitationStatus.VERIFIED
        else CitationStatus.INVALID
    }
}

internal class Gateway(server: URI, private val token: String, loopbackOnly: Boolean = false, private val live: Boolean = false) {
    private val mapper = ObjectMapper()
    private val client: HttpClient
    private val endpoint: URI

    init {
        require(!loopbackOnly || server.scheme == "http" && server.host == "127.0.0.1") { "DEMO_DESKTOP_GATEWAY_MUST_BE_LOOPBACK" }
        require(server.host != null && (server.scheme == "https" || server.scheme == "http" && server.host == "127.0.0.1") &&
            server.userInfo == null && server.fragment == null && server.query == null && server.path in setOf("", "/")) { "INVALID_GATEWAY_ORIGIN" }
        require(token.matches(Regex("[A-Za-z0-9_-]{43}"))) { "INVALID_ACCESS_TOKEN" }
        endpoint = server.resolve("/api/v1/ai/queries")
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER)
            .apply { if (loopbackOnly) proxy(HttpClient.Builder.NO_PROXY) }.build()
    }

    fun answer(question: String, evidence: Evidence, onAccepted: (String) -> Unit = {}): JsonNode =
        answer(question, listOf(evidence), onAccepted)

    fun answer(question: String, evidence: List<Evidence>, onAccepted: (String) -> Unit = {}): JsonNode {
        require(evidence.size in 1..3 && evidence.sumOf { it.text.length } <= 600) { "EVIDENCE_LIMIT" }
        val key = UUID.randomUUID().toString()
        val versions = evidence.map { it.version }.distinct()
        val policy = if (live) "packy-document-v1" else "demo-v1"
        val provider = if (live) "packy" else "demo"
        val body = mapOf(
            "query" to question, "taskType" to "question_answering", "outputSchemaVersion" to "1", "clientRequestId" to key,
            "evidencePackage" to mapOf(
                "schemaVersion" to "1", "policyVersion" to policy, "documentVersionRefs" to versions,
                "snippets" to evidence.map { mapOf("evidenceId" to it.evidenceId, "documentVersionRef" to it.version,
                    "text" to it.text, "locatorRef" to it.locator) },
                "consentProof" to mapOf("granted" to true, "revoked" to false, "purpose" to "ai_query", "provider" to provider,
                    "policyVersion" to policy, "documentVersionRefs" to versions, "expiresAt" to Instant.now().plusSeconds(120).toString())
            )
        )
        val created = client.send(request(endpoint, "application/json").header("Idempotency-Key", key)
            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body))).build(),
            HttpResponse.BodyHandlers.ofString())
        check(created.statusCode() == 202) { "AI_CREATE_FAILED_${created.statusCode()}" }
        val id = UUID.fromString(mapper.readTree(created.body()).path("queryId").asText()).toString()
        val result = URI.create("$endpoint/$id")
        onAccepted(id)
        val stream = client.sendAsync(request(URI.create("$result/events"), "text/event-stream").GET().build(), HttpResponse.BodyHandlers.discarding())
        try {
            stream.get(3, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
        } catch (_: ExecutionException) {
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        } finally {
            if (!stream.isDone) stream.cancel(true)
        }
        val pollAttempts = if (live) 55 else 12
        repeat(pollAttempts) { attempt ->
            val response = client.send(request(result, "application/json").GET().build(), HttpResponse.BodyHandlers.ofString())
            check(response.statusCode() == 200) { "AI_RESULT_FAILED_${response.statusCode()}" }
            val snapshot = mapper.readTree(response.body())
            check(snapshot.path("queryId").asText() == id) { "AI_RESULT_MISMATCH" }
            when (snapshot.path("status").textValue()) {
                "completed" -> return snapshot.path("answerSchema").also { answer ->
                    check(!live || answer.path("modelProfileRef").asText() == "gpt-6-sol" &&
                        answer.path("promptVersion").asText() == policy) { "AI_MODEL_MISMATCH" }
                }
                "pending", "running" -> if (attempt < pollAttempts - 1) {
                    val seconds = response.headers().firstValue("Retry-After").orElse("1").toLongOrNull()?.coerceIn(1, 3) ?: 1
                    Thread.sleep(seconds * 1000)
                }
                "cancelled" -> error("AI_QUERY_CANCELLED")
                "failed" -> error("AI_QUERY_NOT_COMPLETED")
                else -> error("INVALID_AI_STATUS")
            }
        }
        error("AI_POLL_TIMEOUT")
    }

    fun cancel(queryId: String): String {
        val id = runCatching { UUID.fromString(queryId).toString() }.getOrNull()
        require(id != null && id.equals(queryId, ignoreCase = true)) { "INVALID_AI_QUERY_ID" }
        val cancel = request(URI.create("$endpoint/$id/cancel"), "application/json")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .POST(HttpRequest.BodyPublishers.noBody()).build()
        val result = try {
            val response = client.send(cancel, HttpResponse.BodyHandlers.ofString())
            check(response.statusCode() == 200) { "AI_CANCEL_FAILED_${response.statusCode()}" }
            mapper.readTree(response.body())
        } catch (_: IOException) {
            error("AI_CANCEL_UNCONFIRMED")
        }
        check(result != null && result.path("queryId").textValue() == id) { "AI_CANCEL_MISMATCH" }
        val status = result.path("status").textValue()
        val requested = result.path("cancelRequested")
        val available = result.path("finalAlreadyAvailable")
        check(status != null && status in setOf("cancelled", "completed", "failed") && requested.isBoolean && available.isBoolean &&
            requested.booleanValue() == (status == "cancelled") && available.booleanValue() == (status == "completed")) {
            "INVALID_AI_CANCEL_RESULT"
        }
        return status
    }

    private fun request(uri: URI, accept: String) = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5))
        .header("Accept", accept).header("X-Contract-Version", "1").header("Authorization", "Bearer $token")
}
