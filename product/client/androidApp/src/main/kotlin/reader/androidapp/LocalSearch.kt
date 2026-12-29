package reader.androidapp

data class SearchBlock(val ordinal: Int, val text: String)
data class SearchHit(val ordinal: Int, val excerpt: String, val offset: Int, val length: Int)

data class DocumentSearchHit(val document: LocalDocument, val hit: SearchHit)
data class DocumentSearchResult(val hits: List<DocumentSearchHit>, val scanned: Int, val incomplete: Boolean)

object LocalSearch {
    fun find(blocks: List<SearchBlock>, query: String, limit: Int = 30): List<SearchHit> {
        val needle = query.trim()
        if (needle.isEmpty() || limit <= 0) return emptyList()
        return blocks.asSequence().mapNotNull { block ->
            val at = block.text.indexOf(needle, ignoreCase = true)
            if (at < 0) null else {
                var start = (at - 36).coerceAtLeast(0)
                var end = (at + needle.length + 64).coerceAtMost(block.text.length)
                if (block.text.splitsSurrogatePairAt(start)) start--
                if (block.text.splitsSurrogatePairAt(end)) end++
                SearchHit(block.ordinal, block.text.substring(start, end).replace('\n', ' '), at, needle.length)
            }
        }.take(limit).toList()
    }
}

private fun String.splitsSurrogatePairAt(offset: Int): Boolean =
    offset > 0 && offset < length && this[offset - 1].isHighSurrogate() && this[offset].isLowSurrogate()
