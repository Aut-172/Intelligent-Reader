package reader.androidapp

internal data class TextSelectionPreview(val body: String, val highlightStart: Int?, val highlightEnd: Int?)

internal fun textSelectionPreview(text: String, hit: SearchHit?, limit: Int): TextSelectionPreview {
    val validHit = hit?.takeIf { it.offset >= 0 && it.length > 0 && it.length <= limit && it.offset <= text.length - it.length }
    if (validHit != null && (validHit.offset > 240 || validHit.offset + validHit.length > limit)) {
        val before = minOf(48, limit - validHit.length)
        var start = (validHit.offset - before).coerceAtLeast(0)
        var end = minOf(text.length, start + limit, validHit.offset + validHit.length + 240)
        if (text.splitsSurrogateAt(start)) start--
        if (text.splitsSurrogateAt(end)) end++
        val body = text.substring(start, end) +
            "\n…当前为搜索命中附近片段（原文第 ${start + 1}–$end 字）；点按段落可从头阅读"
        return TextSelectionPreview(body, validHit.offset - start, validHit.offset - start + validHit.length)
    }
    val visible = text.take(limit)
    val body = visible + if (text.length > limit) "\n…内容过长，显示前 $limit 字；搜索仍覆盖全文" else ""
    return TextSelectionPreview(body, validHit?.offset, validHit?.let { it.offset + it.length })
}

private fun String.splitsSurrogateAt(offset: Int): Boolean =
    offset > 0 && offset < length && this[offset - 1].isHighSurrogate() && this[offset].isLowSurrogate()
