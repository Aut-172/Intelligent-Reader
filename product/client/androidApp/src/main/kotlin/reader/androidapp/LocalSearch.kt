package reader.androidapp

data class SearchBlock(val ordinal: Int, val text: String)
data class SearchHit(val ordinal: Int, val excerpt: String)

object LocalSearch {
    fun find(blocks: List<SearchBlock>, query: String, limit: Int = 30): List<SearchHit> {
        val needle = query.trim()
        if (needle.isEmpty() || limit <= 0) return emptyList()
        return blocks.asSequence().mapNotNull { block ->
            val at = block.text.indexOf(needle, ignoreCase = true)
            if (at < 0) null else {
                val start = (at - 36).coerceAtLeast(0)
                val end = (at + needle.length + 64).coerceAtMost(block.text.length)
                SearchHit(block.ordinal, block.text.substring(start, end).replace('\n', ' '))
            }
        }.take(limit).toList()
    }
}
