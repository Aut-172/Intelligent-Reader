package reader.windows.local

import kotlin.math.abs
import kotlin.math.sqrt

internal class LocalVectorIndex(
    private val dimension: Int,
    private val queryEmbedding: (String) -> DoubleArray,
    private val maxEntries: Int = 1024
) : VectorCandidates {
    private val entries = mutableMapOf<RetrievalAnchor, DoubleArray>()

    init {
        require(dimension in 1..2048 && maxEntries in 1..4096) { "INVALID_VECTOR_BOUNDS" }
    }

    fun put(anchor: RetrievalAnchor, embedding: DoubleArray) {
        require(anchor.documentId.isNotBlank() && anchor.documentId.length <= 256 &&
            anchor.version.isNotBlank() && anchor.version.length <= 256 && anchor.ordinal >= 0) { "INVALID_VECTOR_ANCHOR" }
        val normalized = normalize(embedding)
        synchronized(entries) {
            require(anchor in entries || entries.size < maxEntries) { "VECTOR_CAPACITY_EXCEEDED" }
            entries[anchor] = normalized
        }
    }

    fun remove(anchor: RetrievalAnchor): Boolean = synchronized(entries) { entries.remove(anchor) != null }

    override fun search(query: String, documentId: String?, limit: Int): List<RetrievalAnchor> {
        require(query.length <= 256 && limit in 1..100 &&
            (documentId == null || documentId.isNotBlank() && documentId.length <= 256)) { "INVALID_VECTOR_SEARCH" }
        val normalizedQuery = normalize(queryEmbedding(query))
        val snapshot = synchronized(entries) {
            entries.asSequence().filter { documentId == null || it.key.documentId == documentId }
                .map { it.key to it.value }.toList()
        }
        return snapshot.asSequence()
            .map { (anchor, vector) -> anchor to vector.indices.sumOf { vector[it] * normalizedQuery[it] } }
            .sortedWith(compareByDescending<Pair<RetrievalAnchor, Double>> { it.second }
                .thenBy { it.first.documentId }.thenBy { it.first.version }.thenBy { it.first.ordinal })
            .take(limit).map { it.first }.toList()
    }

    private fun normalize(embedding: DoubleArray): DoubleArray {
        require(embedding.size == dimension && embedding.all { it.isFinite() }) { "INVALID_VECTOR_EMBEDDING" }
        val scale = embedding.maxOf { abs(it) }
        require(scale > 0.0) { "INVALID_VECTOR_NORM" }
        val scaled = DoubleArray(dimension) { embedding[it] / scale }
        val norm = sqrt(scaled.sumOf { it * it })
        return DoubleArray(dimension) { scaled[it] / norm }
    }
}
