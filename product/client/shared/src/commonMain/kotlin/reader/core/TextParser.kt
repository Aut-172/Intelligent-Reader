package reader.core

data class TextBlock(val ordinal: Int, val heading: String?, val text: String)

object TextParser {
    private val headingLine = Regex("^ {0,3}(#{1,6})[ \\t]+(.+?)\\s*#*\\s*$")
    private val fenceLine = Regex("^ {0,3}(`{3,}|~{3,})(.*)$")
    private const val blockSize = 2_000

    fun parse(text: String, markdown: Boolean): List<TextBlock> {
        val headings = mutableListOf<Pair<Int, String>>()
        val output = mutableListOf<TextBlock>()
        val current = mutableListOf<String>()
        var fence: String? = null

        fun flush() {
            val body = current.joinToString("\n").trim()
            val heading = headings.takeIf { it.isNotEmpty() }?.joinToString(" / ") { it.second }
            var start = 0
            while (start < body.length) {
                var end = minOf(body.length, start + blockSize)
                if (end < body.length && body[end].isLowSurrogate() && body[end - 1].isHighSurrogate()) end--
                output += TextBlock(output.size, heading, body.substring(start, end))
                start = end
            }
            current.clear()
        }

        text.removePrefix("\uFEFF").lineSequence().forEach { line ->
            val marker = if (markdown) fenceLine.matchEntire(line) else null
            val activeFence = fence
            if (activeFence != null) {
                current += line
                if (marker != null && marker.groupValues[1].startsWith(activeFence) && marker.groupValues[2].isBlank()) {
                    fence = null
                }
                return@forEach
            }
            if (marker != null) {
                fence = marker.groupValues[1]
                current += line
                return@forEach
            }
            val match = if (markdown) headingLine.matchEntire(line) else null
            when {
                match != null -> {
                    flush()
                    val depth = match.groupValues[1].length
                    while (headings.lastOrNull()?.first?.let { it >= depth } == true) headings.removeAt(headings.lastIndex)
                    headings += depth to match.groupValues[2].trim()
                    current += line
                }
                line.isBlank() -> flush()
                else -> current += line
            }
        }
        flush()
        return output
    }
}
