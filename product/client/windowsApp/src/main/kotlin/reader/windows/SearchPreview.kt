package reader.windows

internal fun literalSearchMatch(source: String, phrase: String): IntRange? {
    val query = phrase.trim()
    if (query.isEmpty()) return null
    val first = query.codePointAt(0)
    val last = query.codePointBefore(query.length)
    var from = 0
    while (from <= source.length - query.length) {
        val start = source.indexOf(query, from, ignoreCase = true)
        if (start < 0) return null
        val end = start + query.length
        if ((start == 0 || !sameSearchWord(source.codePointBefore(start), first)) &&
            (end == source.length || !sameSearchWord(last, source.codePointAt(end)))) {
            return start until end
        }
        from = start + 1
    }
    return null
}

internal fun searchMatch(source: String, phrase: String): IntRange? {
    literalSearchMatch(source, phrase)?.let { return it }
    val words = phrase.trim().split(Regex("\\s+"))
    if (words.size < 2) return null
    val pattern = words.joinToString("\\s+") { Regex.escape(it) }.toRegex(RegexOption.IGNORE_CASE)
    val first = words.first().codePointAt(0)
    val last = words.last().codePointBefore(words.last().length)
    return pattern.findAll(source).firstOrNull { match ->
        val start = match.range.first
        val end = match.range.last + 1
        (start == 0 || !sameSearchWord(source.codePointBefore(start), first)) &&
            (end == source.length || !sameSearchWord(last, source.codePointAt(end)))
    }?.range
}

private fun sameSearchWord(left: Int, right: Int): Boolean = searchWordPart(left) && searchWordPart(right)

private fun searchWordPart(codePoint: Int): Boolean = Character.UnicodeScript.of(codePoint) != Character.UnicodeScript.HAN &&
    (Character.isLetterOrDigit(codePoint) || when (Character.getType(codePoint)) {
        Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt(),
        Character.PRIVATE_USE.toInt() -> true
        else -> false
    })

internal fun searchPreview(source: String, phrase: String): String {
    val match = searchMatch(source, phrase)
    var start = ((match?.first ?: 0) - 24).coerceAtLeast(0)
    if (start > 0 && source[start].isLowSurrogate()) start--
    var end = (start + 85).coerceAtMost(source.length)
    if (end < source.length && source[end].isLowSurrogate()) end--
    val preview = source.substring(start, end).replace(Regex("\\s+"), " ").trim()
    return (if (start > 0) "…" else "") + preview + (if (end < source.length) "…" else "")
}
