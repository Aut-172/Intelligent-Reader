package reader.windows

import reader.windows.local.Block

internal data class OutlineEntry(val ordinal: Int, val label: String) {
    override fun toString(): String = label
}

internal data class DocumentOutline(val entries: List<OutlineEntry>, val truncated: Boolean)

internal fun documentOutline(blocks: List<Block>): DocumentOutline {
    val entries = mutableListOf<OutlineEntry>()
    var previousHeading: String? = null
    var previousPage: Int? = null
    for (block in blocks) {
        val label = when {
            block.page != null && block.page != previousPage -> "Page ${block.page} · block ${block.ordinal}"
            block.page == null && !block.heading.isNullOrBlank() && block.heading != previousHeading ->
                "${block.heading.take(100)} · block ${block.ordinal}"
            else -> null
        }
        previousPage = block.page
        previousHeading = block.heading
        if (label == null) continue
        if (entries.size == 500) return DocumentOutline(entries, truncated = true)
        entries += OutlineEntry(block.ordinal, label)
    }
    return DocumentOutline(entries, truncated = false)
}
