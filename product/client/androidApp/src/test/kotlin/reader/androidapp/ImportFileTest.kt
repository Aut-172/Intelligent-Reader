package reader.androidapp

import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ImportFileTest {
    @Test fun missingSnapshotIsActionableButOtherIoCanRetry() {
        assertEquals("本地副本丢失或不可读；请丢弃任务并重新导入",
            importProcessingError(FileNotFoundException("private path must not be shown")))
        assertEquals(null, importProcessingError(IOException("temporary failure")))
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
}
