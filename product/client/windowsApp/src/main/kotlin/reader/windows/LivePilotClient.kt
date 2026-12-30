package reader.windows

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.nio.charset.StandardCharsets

internal class LivePilotClient(
    gatewayUrl: String = System.getenv("READER_GATEWAY_URL") ?: "http://127.0.0.1:8080",
    private val secret: String = System.getenv("READER_PILOT_OPERATOR_SECRET") ?: ""
) {
    private val mapper = ObjectMapper()
    private val base: URI = URI.create(gatewayUrl).also {
        require(it.scheme == "http" && it.host == "127.0.0.1" && it.port in 1..65535 &&
            (it.path.isNullOrEmpty() || it.path == "/") && it.rawQuery == null &&
            it.rawFragment == null && it.rawUserInfo == null) { "试点网关仅允许本机 HTTP 127.0.0.1" }
    }

    init {
        require(secret.length >= 32 && secret.all { it.code in 33..126 }) { "缺少本机试点操作者密钥" }
    }

    val endpoint: String get() = "${base.scheme}://${base.host}:${base.port}/internal/pilot"

    fun readiness(): JsonNode = request("GET", "readiness")

    fun preview(): JsonNode = request("POST", "preview")

    fun run(attemptId: String): JsonNode {
        require(Regex("[0-9a-fA-F-]{36}").matches(attemptId)) { "无效试点编号" }
        val body = mapper.writeValueAsBytes(mapOf(
            "attemptId" to attemptId,
            "acknowledgement" to "APPROVE ONE LIVE SYNTHETIC REQUEST"
        ))
        return request("POST", "run", body)
    }

    private fun request(method: String, route: String, body: ByteArray? = null): JsonNode {
        val connection = URI.create("${endpoint}/${route}").toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.requestMethod = method
        connection.connectTimeout = 5_000
        connection.readTimeout = 90_000
        connection.setRequestProperty("X-Pilot-Operator-Secret", secret)
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("Cache-Control", "no-store")
        try {
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            if (code !in 200..299 && code != 503) throw IllegalStateException("本机试点网关返回状态 ${code}")
            val stream = if (code == 503) connection.errorStream else connection.inputStream
            val response = (stream ?: throw IllegalStateException("试点响应为空")).use { it.readNBytes(64_001) }
            require(response.size <= 64_000) { "试点响应过大" }
            return mapper.readTree(String(response, StandardCharsets.UTF_8))
                ?: throw IllegalStateException("试点响应为空")
        } finally {
            connection.disconnect()
        }
    }
}
