package reader.windows

import reader.windows.ai.Evidence
import reader.windows.local.Block
import reader.windows.local.Document
import reader.windows.local.Note
import reader.windows.local.Position
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.ImageIcon
import javax.swing.text.DefaultStyledDocument
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants

internal data class ReadingSelection(val ordinal: Int, val quote: String, val start: Int, val end: Int)

internal class ReadingPage(val content: ReaderContent, val styled: DefaultStyledDocument,
                           private val sourceOffsets: Map<Int, List<Int>>) {
    fun selection(start: Int, end: Int): ReadingSelection? {
        val anchor = content.anchors.singleOrNull { start >= it.bodyStart && end <= it.end - 2 && start < end }
            ?: return null
        val quote = content.text.substring(start, end)
        return if (quote.isNotBlank()) ReadingSelection(anchor.ordinal, quote, start - anchor.bodyStart, end - anchor.bodyStart)
            else null
    }

    fun annotationRange(note: Note): IntRange? {
        if (note.stale || !note.text.startsWith("Quote: ")) return null
        val anchor = content.anchors.singleOrNull { it.ordinal == note.ordinal } ?: return null
        val length = anchor.end - 2 - anchor.bodyStart
        for (match in annotationRangeMarker.findAll(note.text)) {
            val start = match.groupValues[1].toIntOrNull() ?: continue
            val end = match.groupValues[2].toIntOrNull() ?: continue
            if (start < 0 || start >= end || end > length) continue
            val range = anchor.bodyStart + start until anchor.bodyStart + end
            if (note.text.substring("Quote: ".length, match.range.first) == content.text.substring(range)) return range
        }
        return null
    }

    fun excerptRange(evidence: Evidence): IntRange? {
        val offsets = sourceOffsets[evidence.ordinal] ?: return null
        if (evidence.text.isEmpty() || evidence.start < 0 || evidence.start > offsets.size - evidence.text.length) return null
        val mapped = offsets.subList(evidence.start, evidence.start + evidence.text.length)
        if (mapped.any { it < 0 } || mapped.zipWithNext().any { (left, right) -> right != left + 1 }) return null
        val start = mapped.first()
        return if (content.text.regionMatches(start, evidence.text, 0, evidence.text.length))
            start until start + evidence.text.length else null
    }
}

private val annotationRangeMarker = Regex("\nRange: ([0-9]+)–([0-9]+)\n\n")
private val markdownImage = Regex("^!\\[([^\\n]*?)]\\(([^)\\n]+)\\)")

internal fun loadMarkdownImage(baseDirectory: Path?, target: String): ImageIcon? {
    if (baseDirectory == null || target.isBlank() || target.any { it == ':' || it == '?' || it == '#' || Character.isISOControl(it) }) return null
    return try {
        val relative = Path.of(target.replace('\\', '/'))
        if (relative.isAbsolute || relative.nameCount == 0 || relative.any { it.toString() in setOf(".", "..") }) return null
        val root = baseDirectory.toRealPath()
        val image = root.resolve(relative).toRealPath()
        if (!image.startsWith(root) || !Files.isRegularFile(image) || Files.size(image) > 8L * 1024 * 1024) return null
        val bytes = Files.readAllBytes(image)
        if (bytes.size > 8 * 1024 * 1024) return null
        val decoded = ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { stream ->
            if (stream == null) return null
            val readers = ImageIO.getImageReaders(stream)
            if (!readers.hasNext()) return null
            val reader = readers.next()
            try {
                reader.input = stream
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                if (width !in 1..4096 || height !in 1..4096 || width.toLong() * height > 4_000_000) return null
                reader.read(0)
            } finally { reader.dispose() }
        }
        val scale = minOf(1.0, 640.0 / decoded.width, 420.0 / decoded.height)
        if (scale == 1.0) return ImageIcon(decoded)
        val scaled = BufferedImage((decoded.width * scale).toInt().coerceAtLeast(1),
            (decoded.height * scale).toInt().coerceAtLeast(1), BufferedImage.TYPE_INT_ARGB)
        val graphics = scaled.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            graphics.drawImage(decoded, 0, 0, scaled.width, scaled.height, null)
        } finally { graphics.dispose() }
        ImageIcon(scaled)
    } catch (_: Exception) { null }
}

internal fun renderReadingPage(document: Document, blocks: List<Block>, position: Position?,
                               ink: Color = Color(0x302E29), accent: Color = Color(0x245E55),
                               muted: Color = Color(0x5B594F), paper: Color = Color(0xFFFDF8),
                               markdownBaseDir: Path? = null): ReadingPage {
    val styled = DefaultStyledDocument()
    val anchors = mutableListOf<BlockAnchor>()
    val sourceOffsets = mutableMapOf<Int, List<Int>>()
    val markdown = document.title.substringAfterLast('.', "").lowercase() in setOf("md", "markdown")
    val body = SimpleAttributeSet().apply {
        StyleConstants.setFontFamily(this, ReaderFonts.family)
        StyleConstants.setFontSize(this, 19)
        StyleConstants.setForeground(this, ink)
        StyleConstants.setLineSpacing(this, 0.25f)
    }
    fun styledLike(base: SimpleAttributeSet = body, configure: (SimpleAttributeSet) -> Unit) =
        SimpleAttributeSet(base).also(configure)
    val heading = (1..6).associateWith { level -> styledLike {
        StyleConstants.setBold(it, true)
        StyleConstants.setFontSize(it, (27 - level * 2).coerceAtLeast(19))
        StyleConstants.setForeground(it, accent)
    } }
    val quote = styledLike { StyleConstants.setItalic(it, true); StyleConstants.setForeground(it, muted) }
    val code = styledLike {
        StyleConstants.setFontFamily(it, "Monospaced")
        StyleConstants.setFontSize(it, 16)
        StyleConstants.setBackground(it, paper)
    }
    val link = styledLike { StyleConstants.setForeground(it, accent); StyleConstants.setUnderline(it, true) }
    fun append(value: String, attributes: SimpleAttributeSet) = styled.insertString(styled.length, value, attributes)
    for (block in blocks) {
        val start = styled.length
        val source = MutableList(block.text.length) { -1 }
        val bodyStart = styled.length
        if (markdown) {
            var inFence = false
            var cursor = 0
            for (line in block.text.split('\n')) {
                val fence = Regex("^ {0,3}(`{3,}|~{3,})").find(line)
                if (fence != null) {
                    inFence = !inFence
                } else {
                    val title = if (!inFence) Regex("^ {0,3}(#{1,6})[ \\t]+").find(line) else null
                    val quotation = if (!inFence) Regex("^ {0,3}> ?").find(line) else null
                    val bullet = if (!inFence) Regex("^([ \\t]*)(?:[-+*]|[0-9]+[.)])[ \\t]+").find(line) else null
                    val marker = title?.value?.length ?: quotation?.value?.length ?: bullet?.value?.length ?: 0
                    val lineStyle = when {
                        inFence -> code
                        title != null -> heading.getValue(title.groupValues[1].length)
                        quotation != null -> quote
                        else -> body
                    }
                    if (bullet != null) append("${bullet.groupValues[1]}• ", lineStyle)
                    if (quotation != null) append("│ ", lineStyle)
                    var index = marker
                    while (index < line.length) {
                        val remaining = line.substring(index)
                        val image = if (!inFence) markdownImage.find(remaining) else null
                        val url = if (!inFence) Regex("^\\[([^]\\n]+)]\\([^)]*\\)").find(remaining) else null
                        val delimiter = if (!inFence) listOf("**", "__", "*", "_", "`").firstOrNull {
                            remaining.startsWith(it) && remaining.indexOf(it, it.length) > it.length
                        } else null
                        if (image != null) {
                            val alt = image.groupValues[1]
                            val icon = loadMarkdownImage(markdownBaseDir, image.groupValues[2])
                            if (icon != null) {
                                append("\uFFFC", styledLike(lineStyle) { StyleConstants.setIcon(it, icon) })
                            } else {
                                val at = styled.length
                                append(alt, lineStyle)
                                alt.indices.forEach { source[cursor + index + 2 + it] = at + it }
                            }
                            index += image.value.length
                        } else if (url != null) {
                            val label = url.groupValues[1]
                            val at = styled.length
                            append(label, link)
                            label.indices.forEach { source[cursor + index + 1 + it] = at + it }
                            index += url.value.length
                        } else if (delimiter != null) {
                            val end = line.indexOf(delimiter, index + delimiter.length)
                            val value = line.substring(index + delimiter.length, end)
                            val emphasis = when (delimiter) {
                                "`" -> code
                                "**", "__" -> styledLike(lineStyle) { StyleConstants.setBold(it, true) }
                                else -> styledLike(lineStyle) { StyleConstants.setItalic(it, true) }
                            }
                            val at = styled.length
                            append(value, emphasis)
                            value.indices.forEach { source[cursor + index + delimiter.length + it] = at + it }
                            index = end + delimiter.length
                        } else {
                            val next = line.indexOfAny(charArrayOf('!', '[', '*', '_', '`'), index + 1)
                                .let { if (it < 0) line.length else it }
                            val at = styled.length
                            append(line.substring(index, next), lineStyle)
                            (index until next).forEach { source[cursor + it] = at + it - index }
                            index = next
                        }
                    }
                }
                if (fence == null && cursor + line.length < block.text.length) {
                    source[cursor + line.length] = styled.length
                    append("\n", if (inFence) code else body)
                }
                cursor += line.length + 1
            }
        } else {
            append(block.text, body)
            block.text.indices.forEach { source[it] = bodyStart + it }
        }
        append("\n\n", body)
        anchors += BlockAnchor(block.ordinal, start, bodyStart, styled.length)
        sourceOffsets[block.ordinal] = source
    }
    val content = ReaderContent(styled.getText(0, styled.length), anchors, position, documentOutline(blocks),
        blocks.mapNotNull { block -> block.page?.let { block.ordinal to it } }.toMap())
    return ReadingPage(content, styled, sourceOffsets)
}
