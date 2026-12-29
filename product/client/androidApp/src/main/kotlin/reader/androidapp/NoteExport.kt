package reader.androidapp

import java.io.OutputStream

internal fun writeNotesMarkdown(notes: List<LocalNote>, openDestination: () -> OutputStream) {
    require(notes.isNotEmpty()) { "当前文档没有可导出的笔记" }
    openDestination().use { output ->
        val writer = output.bufferedWriter(Charsets.UTF_8)
        writer.write("# 阅读笔记\n\n")
        notes.forEach { note ->
            writer.write("## 段落 ${note.ordinal}\n\n")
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
