package reader.androidapp

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfTextIndexDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val pdfId = UUID.randomUUID().toString()
    private val otherId = UUID.randomUUID().toString()
    private val firstSha = "a".repeat(64)
    private val secondSha = "b".repeat(64)

    @Test fun completedPagesPersistLocallyAndRespectExactVersionAndId() {
        PdfTextIndex(context).use { index ->
            assertTrue(index.replace(pdfId, firstSha, 3, sequenceOf("first needle", "other", "last needle")))
            assertTrue(index.replace(otherId, firstSha, 1, sequenceOf("other needle")))
        }
        try {
            PdfTextIndex(context).use { index ->
                assertEquals(listOf(0, 2), index.search(pdfId, firstSha.uppercase(), "needle").map { it.pageIndex })
                assertTrue(index.search(pdfId, secondSha, "needle").isEmpty())
                assertEquals(listOf(0), index.search(otherId, firstSha, "needle").map { it.pageIndex })
            }
            val dbFile = File(context.noBackupFilesDir, "pdf-text-index.db")
            assertTrue(dbFile.isFile)
            assertTrue(dbFile.canonicalPath.startsWith(context.noBackupFilesDir.canonicalPath + File.separator))
        } finally {
            PdfTextIndex(context).use { index ->
                index.delete(pdfId)
                index.delete(otherId)
            }
        }
        PdfTextIndex(context).use { index ->
            assertTrue(index.search(pdfId, firstSha, "needle").isEmpty())
        }
    }

    @Test fun incompleteExcessOversizedCancelledAndFailedReplacementKeepOldVersion() {
        PdfTextIndex(context).use { index ->
            try {
                assertTrue(index.replace(pdfId, firstSha, 1, sequenceOf("original needle")))
                assertThrows(IllegalArgumentException::class.java) {
                    index.replace(pdfId, secondSha, 2, sequenceOf("partial needle"))
                }
                assertThrows(IllegalArgumentException::class.java) {
                    index.replace(pdfId, secondSha, 1, sequenceOf("new", "extra"))
                }
                assertThrows(IllegalArgumentException::class.java) {
                    index.replace(pdfId, secondSha, 1, sequenceOf("x".repeat(PdfTextIndex.MAX_PAGE_TEXT_CHARS + 1)))
                }
                assertThrows(IllegalStateException::class.java) {
                    index.replace(pdfId, secondSha, 2, sequence {
                        yield("new needle")
                        error("extraction failed")
                    })
                }
                var checks = 0
                assertFalse(index.replace(pdfId, secondSha, 2, sequenceOf("new needle", "new needle")) {
                    ++checks == 2
                })
                assertFalse(index.replace(pdfId, secondSha, 1, sequenceOf("new needle")) {
                    true
                })
                checks = 0
                assertFalse(index.replace(pdfId, secondSha, 1, sequenceOf("new needle")) {
                    ++checks == 2
                })
                assertEquals(listOf(0), index.search(pdfId, firstSha, "original").map { it.pageIndex })
                assertTrue(index.search(pdfId, secondSha, "new").isEmpty())
                assertTrue(index.replace(pdfId, secondSha, 1, sequenceOf("replacement needle")))
                assertTrue(index.search(pdfId, firstSha, "original").isEmpty())
                assertEquals(listOf(0), index.search(pdfId, secondSha, "replacement").map { it.pageIndex })
            } finally {
                index.delete(pdfId)
            }
        }
    }

    @Test fun literalQueryBoundedSnippetAndStrictInputLimits() {
        PdfTextIndex(context).use { index ->
            try {
                val prefix = "x".repeat(500)
                assertTrue(index.replace(pdfId, firstSha, 3, sequenceOf(
                    "$prefix\n100%_ literal ' needle\t${"z".repeat(500)}",
                    "100 percent, not a wildcard",
                    "100%_ literal ' needle",
                )))
                assertEquals(listOf(0, 2), index.search(pdfId, firstSha, "%_ literal '").map { it.pageIndex })
                assertEquals(listOf(0), index.search(pdfId, firstSha, "needle", limit = 1).map { it.pageIndex })
                val snippet = index.search(pdfId, firstSha, "needle").first().snippet
                assertTrue(snippet.contains("needle"))
                assertTrue(snippet.length <= PdfTextIndex.MAX_QUERY_CHARS + 2 * PdfTextIndex.SNIPPET_CONTEXT_CHARS)
                assertFalse(snippet.contains('\n'))
                assertFalse(snippet.contains('\t'))
                assertTrue(index.search(pdfId, firstSha, "' OR 1=1 --").isEmpty())
                assertThrows(IllegalArgumentException::class.java) { index.search(pdfId, firstSha, " ") }
                assertThrows(IllegalArgumentException::class.java) { index.search(pdfId, firstSha, "x".repeat(129)) }
                assertThrows(IllegalArgumentException::class.java) { index.search(pdfId, firstSha, "a\n") }
                assertThrows(IllegalArgumentException::class.java) { index.search(pdfId, firstSha, "needle", 0) }
                assertThrows(IllegalArgumentException::class.java) { index.search(pdfId, firstSha, "needle", 51) }
                assertThrows(IllegalArgumentException::class.java) { index.search("../private", firstSha, "needle") }
                assertThrows(IllegalArgumentException::class.java) {
                    index.replace(pdfId, "not-a-sha256", 1, sequenceOf("text"))
                }
                assertThrows(IllegalArgumentException::class.java) {
                    index.replace(pdfId, secondSha, 501, emptySequence())
                }
            } finally {
                index.delete(pdfId)
            }
        }
    }
}
