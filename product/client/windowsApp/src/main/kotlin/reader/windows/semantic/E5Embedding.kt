package reader.windows.semantic

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.LongBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.math.sqrt

internal class E5Embedding(modelDirectory: Path) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment()
    private val tokenizer: HuggingFaceTokenizer
    private val session: OrtSession

    init {
        val model = modelDirectory.resolve("model.onnx")
        val vocabulary = modelDirectory.resolve("tokenizer.json")
        require(sha256(model) == MODEL_SHA256 && sha256(vocabulary) == TOKENIZER_SHA256) {
            "SEMANTIC_MODEL_MISSING_OR_CHANGED"
        }
        tokenizer = HuggingFaceTokenizer.newInstance(vocabulary)
        try {
            session = environment.createSession(model.toString(), OrtSession.SessionOptions())
            check("input_ids" in session.inputNames && "attention_mask" in session.inputNames) {
                "SEMANTIC_MODEL_INPUTS"
            }
        } catch (failure: Throwable) {
            tokenizer.close()
            throw failure
        }
    }

    fun query(text: String): FloatArray = embed("query: $text")
    fun passage(text: String): FloatArray = embed("passage: $text")

    private fun embed(text: String): FloatArray {
        val encoding = tokenizer.encode(text)
        val ids = encoding.ids.let { raw ->
            if (raw.size <= MAX_TOKENS) raw else raw.copyOf(MAX_TOKENS).apply { this[lastIndex] = raw.last() }
        }
        val inputs = mutableMapOf<String, OnnxTensor>()
        try {
            inputs["input_ids"] = tensor(ids)
            inputs["attention_mask"] = tensor(LongArray(ids.size) { 1L })
            if ("token_type_ids" in session.inputNames) inputs["token_type_ids"] = tensor(LongArray(ids.size))
            session.run(inputs).use { result ->
                val tokens = (result[0].value as Array<*>)[0] as Array<*>
                val pooled = FloatArray(DIMENSION)
                for (index in ids.indices) {
                    val vector = tokens[index] as FloatArray
                    check(vector.size == DIMENSION) { "SEMANTIC_MODEL_DIMENSION" }
                    for (dimension in pooled.indices) pooled[dimension] += vector[dimension]
                }
                val magnitude = sqrt(pooled.sumOf { it.toDouble() * it })
                check(magnitude > 0.0 && magnitude.isFinite()) { "SEMANTIC_MODEL_OUTPUT" }
                return FloatArray(DIMENSION) { pooled[it] / magnitude.toFloat() }
            }
        } finally {
            inputs.values.forEach(OnnxTensor::close)
        }
    }

    private fun tensor(values: LongArray): OnnxTensor = OnnxTensor.createTensor(
        environment, LongBuffer.wrap(values), longArrayOf(1, values.size.toLong())
    )

    override fun close() {
        session.close()
        tokenizer.close()
    }

    companion object {
        const val DIMENSION = 384
        const val MODEL_ID = "intfloat/multilingual-e5-small@614241f622f53c4eeff9890bdc4f31cfecc418b3/onnx/model_O4.onnx"
        private const val MAX_TOKENS = 512
        private const val MODEL_SHA256 = "4654c156f3e4171abc9c716cdb771bf9116455d15ac1aab364aeeede0e3205b0"
        private const val TOKENIZER_SHA256 = "0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39"

        private fun sha256(path: Path): String {
            require(Files.isRegularFile(path)) { "SEMANTIC_MODEL_MISSING_OR_CHANGED" }
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path).use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return HexFormat.of().formatHex(digest.digest())
        }
    }
}
