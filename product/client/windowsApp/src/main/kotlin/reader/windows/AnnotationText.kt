package reader.windows

internal data class PresentedAnnotation(val quote: String?, val body: String, private val prefix: String) {
    fun withBody(replacement: String): String = prefix + replacement
}

private val annotationMarker = Regex("\nRange: ([0-9]+)–([0-9]+)\n\n")

internal fun presentAnnotation(text: String): PresentedAnnotation {
    val quotePrefix = "Quote: "
    if (!text.startsWith(quotePrefix)) return PresentedAnnotation(null, text, "")
    for (marker in annotationMarker.findAll(text)) {
        val quote = text.substring(quotePrefix.length, marker.range.first)
        val start = marker.groupValues[1].toIntOrNull() ?: continue
        val end = marker.groupValues[2].toIntOrNull() ?: continue
        if (start >= end || end - start != quote.length) continue
        val prefix = text.substring(0, marker.range.last + 1)
        return PresentedAnnotation(quote, text.substring(prefix.length), prefix)
    }
    return PresentedAnnotation(null, text, "")
}
