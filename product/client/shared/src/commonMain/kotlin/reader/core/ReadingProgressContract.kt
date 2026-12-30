package reader.core

object ReadingProgressContract {
    private val versionHashPattern = Regex("[0-9a-f]{64}")

    fun entityId(versionHash: String): String {
        require(versionHashPattern.matches(versionHash)) { "INVALID_VERSION_HASH" }
        return platformNameUuidFromBytes("reader-progress-v1:$versionHash".encodeToByteArray())
    }

    fun percent(ordinal: Int, total: Int): Int {
        require(total > 0 && ordinal >= 0 && ordinal < total) { "INVALID_READING_POSITION" }
        return ((ordinal + 1L) * 100 / total).toInt()
    }
}

internal expect fun platformNameUuidFromBytes(bytes: ByteArray): String
