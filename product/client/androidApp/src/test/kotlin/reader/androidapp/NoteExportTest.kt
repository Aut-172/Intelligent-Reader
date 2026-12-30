package reader.androidapp

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteExportTest {
    @Test fun writesUtf8NotesAsLiteralTextWithoutInternalParagraphNumbers() {
        val output = ByteArrayOutputStream()
        writeNotesMarkdown(listOf(LocalNote(2, "中文\r\n# 标题\n![图片](https://example.invalid/image)"),
            LocalNote(7, "另一条笔记"))) { output }
        assertEquals("# 阅读笔记\n\n## 笔记 1\n\n    中文\n    # 标题\n    ![图片](https://example.invalid/image)\n\n" +
            "## 笔记 2\n\n    另一条笔记\n\n", output.toString(Charsets.UTF_8.name()))
    }

    @Test fun rejectsEmptyExportsBeforeOpeningTheDestination() {
        assertThrows(IllegalArgumentException::class.java) {
            writeNotesMarkdown(emptyList()) { error("must not open the destination") }
        }
    }

    @Test fun propagatesWriteFailureAndClosesTheDestination() {
        var closed = false
        val output = object : OutputStream() {
            override fun write(byte: Int) = throw IOException("write failed")
            override fun close() { closed = true }
        }
        assertThrows(IOException::class.java) { writeNotesMarkdown(listOf(LocalNote(0, "笔记"))) { output } }
        assertTrue(closed)
    }

    @Test fun doesNotReportSuccessWhenClosingTheDestinationFails() {
        val output = object : ByteArrayOutputStream() {
            override fun close() = throw IOException("close failed")
        }
        assertThrows(IOException::class.java) { writeNotesMarkdown(listOf(LocalNote(0, "笔记"))) { output } }
    }

    @Test fun boundedSnapshotRejectsOversizeUtf8AndClosesOutput() {
        val output = ByteArrayOutputStream()
        assertThrows(IOException::class.java) {
            writeNotesMarkdown(listOf(LocalNote(0, "中文内容"))) { boundedExportOutput(output, 8) }
        }
        assertTrue(output.size() <= 8)
    }
}
