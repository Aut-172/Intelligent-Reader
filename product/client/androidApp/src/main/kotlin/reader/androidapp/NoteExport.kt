package reader.androidapp

import java.io.OutputStream
import java.io.FilterOutputStream
import java.io.IOException

internal fun writeNotesMarkdown(notes: List<LocalNote>, openDestination: () -> OutputStream) {
    require(notes.isNotEmpty()) { "当前文档没有可导出的笔记" }
    openDestination().use { output ->
        val writer = output.bufferedWriter(Charsets.UTF_8)
        writer.write("# 阅读笔记\n\n")
        notes.forEachIndexed { index, note ->
            writer.write("## 笔记 ${index + 1}\n\n")
            note.body.lineSequence().forEach { line ->
                writer.write("    ")
                writer.write(line)
                writer.write("\n")
            }
            writer.write("\n")
        }
        writer.flush()
    }
}

internal fun boundedExportOutput(output: OutputStream, limit: Int): OutputStream = object : FilterOutputStream(output) {
    private var written = 0

    override fun write(byte: Int) {
        if (written >= limit) throw IOException("导出笔记超过本机暂存大小限制")
        out.write(byte)
        written++
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (length > limit - written) throw IOException("导出笔记超过本机暂存大小限制")
        out.write(bytes, offset, length)
        written += length
    }
}
