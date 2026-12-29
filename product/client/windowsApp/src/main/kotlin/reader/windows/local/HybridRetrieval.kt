package reader.windows.local

internal data class RetrievalAnchor(val documentId: String, val version: String, val ordinal: Int)

internal fun interface VectorCandidates {
    fun search(query: String, documentId: String?, limit: Int): List<RetrievalAnchor>
}

internal class HybridRetrieval(
    private val library: LocalLibrary,
    private val vectorCandidates: VectorCandidates? = null
) {
    fun search(query: String, documentId: String? = null, limit: Int = 30): List<SearchHit> {
        require(query.length <= 256 && limit in 1..100) { "INVALID_SEARCH" }
        val lexical = library.search(query, documentId, 100)
        if (vectorCandidates == null) return lexical.take(limit)

        val hits = linkedMapOf<RetrievalAnchor, SearchHit>()
        fun current(anchor: RetrievalAnchor): SearchHit? {
            if (documentId != null && anchor.documentId != documentId) return null
            val block = library.currentBlock(anchor.documentId, anchor.version, anchor.ordinal) ?: return null
            return SearchHit(anchor.documentId, anchor.version, block)
        }
        val lexicalRanks = linkedMapOf<RetrievalAnchor, Int>()
        lexical.forEach { hit ->
            val anchor = RetrievalAnchor(hit.documentId, hit.version, hit.block.ordinal)
            current(anchor)?.let { validated ->
                if (anchor !in lexicalRanks) {
                    lexicalRanks[anchor] = lexicalRanks.size + 1
                    hits[anchor] = validated
                }
            }
        }
        val vectorRanks = linkedMapOf<RetrievalAnchor, Int>()
        vectorCandidates.search(query, documentId, 100).take(100).forEach { anchor ->
            if (anchor !in vectorRanks) {
                current(anchor)?.let { validated ->
                    vectorRanks[anchor] = vectorRanks.size + 1
                    hits[anchor] = validated
                }
            }
        }
        return hits.keys.sortedWith(
            compareByDescending<RetrievalAnchor> { anchor ->
                (lexicalRanks[anchor]?.let { 1.0 / (60 + it) } ?: 0.0) +
                    (vectorRanks[anchor]?.let { 1.0 / (60 + it) } ?: 0.0)
            }.thenBy { lexicalRanks[it] ?: Int.MAX_VALUE }
                .thenBy { vectorRanks[it] ?: Int.MAX_VALUE }
                .thenBy { it.documentId }
                .thenBy { it.version }
                .thenBy { it.ordinal }
        ).take(limit).map { hits.getValue(it) }
    }
}
