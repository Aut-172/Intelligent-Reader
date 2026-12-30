package reader.androidapp

internal enum class ReaderStyle { HEADING, BOLD, ITALIC, CODE, QUOTE, LIST, LINK, STRIKE }
internal data class ReaderSpan(val start: Int, val end: Int, val style: ReaderStyle)
internal data class ReaderText(val body: String, val spans: List<ReaderSpan>, val sourceOffsets: IntArray) {
    fun sourceRange(start: Int, end: Int): IntRange? {
        if (start !in 0 until sourceOffsets.size || end !in 0 until sourceOffsets.size || start >= end) return null
        val first = sourceOffsets[start]
        val last = sourceOffsets[end]
        return if (first < last) first until last else null
    }
}

internal fun renderReaderText(source: String, markdown: Boolean): ReaderText {
    if (!markdown) return ReaderText(source, emptyList(), IntArray(source.length + 1) { it })
    val output = StringBuilder()
    val spans = mutableListOf<ReaderSpan>()
    val offsets = IntArray(source.length + 1)
    val inline = Regex("(`+)([^`\\n]+?)\\1|!?\\[(.+?)]\\(([^)\\n]+)\\)|(\\*\\*|__|~~|\\*|_)(.+?)\\5")
    var fence: Char? = null
    fun skip(from: Int, to: Int) { for (index in from until to) offsets[index] = output.length }
    fun copy(from: Int, to: Int) {
        for (index in from until to) { offsets[index] = output.length; output.append(source[index]) }
    }
    fun decorate(from: Int, to: Int, marker: String, style: ReaderStyle) {
        skip(from, from + marker.length)
        val start = output.length
        copy(from + marker.length, to - marker.length)
        spans += ReaderSpan(start, output.length, style)
        skip(to - marker.length, to)
    }
    fun line(from: Int, to: Int) {
        val raw = source.substring(from, to)
        val fenceLine = Regex("^ {0,3}(`{3,}|~{3,}).*$").matchEntire(raw)
        if (fenceLine != null) {
            skip(from, to)
            if (fence == null) fence = fenceLine.groupValues[1][0]
            else if (fence == fenceLine.groupValues[1][0]) fence = null
            return
        }
        if (fence != null) {
            val start = output.length
            copy(from, to)
            spans += ReaderSpan(start, output.length, ReaderStyle.CODE)
            return
        }
        val heading = Regex("^ {0,3}#{1,6}[ \\t]+").find(raw)
        val quote = Regex("^ {0,3}>[ \\t]?").find(raw)
        val list = Regex("^ {0,3}(?:[-+*]|\\d+[.)])[ \\t]+").find(raw)
        val prefix = heading ?: quote ?: list
        val start = output.length
        var cursor = from + (prefix?.value?.length ?: 0)
        skip(from, cursor)
        if (list != null) output.append("• ")
        while (cursor < to) {
            val match = inline.find(source, cursor)?.takeIf { it.range.first < to && it.range.last < to }
            if (match == null) { copy(cursor, to); break }
            copy(cursor, match.range.first)
            val end = match.range.last + 1
            when {
                match.groupValues[1].isNotEmpty() -> decorate(match.range.first, end, match.groupValues[1], ReaderStyle.CODE)
                match.groupValues[3].isNotEmpty() -> {
                    val label = match.groupValues[3]
                    val labelStart = match.range.first + match.value.indexOf('[') + 1
                    skip(match.range.first, labelStart)
                    val linkStart = output.length
                    copy(labelStart, labelStart + label.length)
                    spans += ReaderSpan(linkStart, output.length, ReaderStyle.LINK)
                    skip(labelStart + label.length, end)
                }
                else -> {
                    val marker = match.groupValues[5]
                    decorate(match.range.first, end, marker, when (marker) {
                        "**", "__" -> ReaderStyle.BOLD
                        "~~" -> ReaderStyle.STRIKE
                        else -> ReaderStyle.ITALIC
                    })
                }
            }
            cursor = end
        }
        if (prefix != null) spans += ReaderSpan(start, output.length, when {
            heading != null -> ReaderStyle.HEADING
            quote != null -> ReaderStyle.QUOTE
            else -> ReaderStyle.LIST
        })
    }
    var start = 0
    while (start < source.length) {
        val end = source.indexOf('\n', start).takeIf { it >= 0 } ?: source.length
        line(start, end)
        if (end < source.length) copy(end, end + 1)
        start = end + 1
    }
    offsets[source.length] = output.length
    return ReaderText(output.toString(), spans, offsets)
}

internal data class ExcerptAnchor(val fingerprint: String, val ordinal: Int, val start: Int, val excerpt: String) {
    fun range(fingerprint: String, ordinal: Int, text: String): IntRange? =
        if (this.fingerprint == fingerprint && this.ordinal == ordinal && start >= 0 &&
            excerpt.isNotEmpty() && start <= text.length - excerpt.length &&
            text.regionMatches(start, excerpt, 0, excerpt.length)) start until start + excerpt.length else null
}

internal fun selectedExcerpt(text: String, start: Int, end: Int): String? =
    if (start >= 0 && end > start && end <= text.length &&
        !(start > 0 && start < text.length && text[start - 1].isHighSurrogate() && text[start].isLowSurrogate()) &&
        !(end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate())) {
        text.substring(start, end).takeIf { it.isNotBlank() }
    } else null
