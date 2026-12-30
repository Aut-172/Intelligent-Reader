package reader.androidapp

import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import reader.core.TextParser

class ImportFileTest {
    @Test fun missingSnapshotIsActionableButOtherIoCanRetry() {
        assertEquals("本地副本丢失或不可读；请丢弃任务并重新导入",
            importProcessingError(FileNotFoundException("private path must not be shown")))
        assertEquals(null, importProcessingError(IOException("temporary failure")))
        assertEquals("本地副本丢失或不可读；请丢弃任务并重新导入", MISSING_IMPORT_SNAPSHOT)
        assertEquals("文件超过 10 MiB 限制", OVERSIZED_IMPORT_SNAPSHOT)
        assertEquals("文件不是有效的 UTF-8 文本", INVALID_UTF8_IMPORT_SNAPSHOT)
        assertEquals("文件包含二进制内容，无法作为文本导入", BINARY_IMPORT_SNAPSHOT)
        assertEquals("文件没有可阅读的文本", EMPTY_IMPORT_SNAPSHOT)
        assertEquals("无法处理本地副本；请重试或重新导入", RETRY_EXHAUSTED_IMPORT)
        assertEquals(false, retryableImportError(MISSING_IMPORT_SNAPSHOT))
        assertEquals(false, retryableImportError("文件不是有效的 UTF-8 文本"))
        assertEquals(false, retryableImportError("文件包含二进制内容，无法作为文本导入"))
        assertEquals(false, retryableImportError("文件没有可阅读的文本"))
        assertEquals(false, retryableImportError("文件超过 10 MiB 限制"))
        assertEquals(true, retryableImportError("Synthetic I/O failure"))
        assertEquals(true, retryableImportError(RETRY_EXHAUSTED_IMPORT))
    }

    @Test fun copiesUpToTheLimitWithoutWritingAnOversizedChunk() {
        val bytes = byteArrayOf(7, 8, 9, 10)
        val output = ByteArrayOutputStream()
        copyImportBytes(bytes.inputStream(), output, limit = 4)
        assertArrayEquals(bytes, output.toByteArray())
        output.reset()
        assertThrows(UserFacingFailure::class.java) { copyImportBytes(bytes.inputStream(), output, limit = 3) }
        assertEquals(0, output.size())
    }

    @Test fun rejectsMalformedBinaryAndEmptySnapshots() {
        listOf(byteArrayOf(0xC3.toByte()), "one\u0000two".toByteArray(), "\uFEFF  \n".toByteArray()).forEach { bytes ->
            assertThrows(UserFacingFailure::class.java) { validatedImportFingerprint(bytes, markdown = false) }
        }
    }

    @Test fun fingerprintsTheOriginalBytesAfterTextValidation() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            validatedImportFingerprint("abc".toByteArray(), markdown = false))
        assertEquals(64, validatedImportFingerprint("\uFEFF# Heading\nText".toByteArray(), markdown = true).length)
    }

    @Test fun doubleBomLeavesOneMarkerForTheSharedParser() {
        val raw = "\uFEFF\uFEFF# Heading\n\nSecond"
        assertEquals(64, validatedImportFingerprint(raw.toByteArray(), markdown = true).length)
        val blocks = TextParser.parse(raw, markdown = true)
        assertEquals(null, blocks[0].heading)
        assertEquals("\uFEFF# Heading", blocks[0].text)
        assertEquals(1, blocks[1].ordinal)
    }
}
