package reader.androidapp

import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

internal fun pdfIndexPrivateSha256(uri: Uri, isCancelled: () -> Boolean = { false }): String {
    if (uri.scheme != "file") throw PdfPreviewFailure("仅可为私有 PDF 副本建立索引")
    val file = File(uri.path ?: throw PdfPreviewFailure("私有 PDF 副本不可读"))
    validatePdfPreviewFileSize(file.length())
    val digest = MessageDigest.getInstance("SHA-256")
    FileInputStream(file).use { input ->
        val buffer = ByteArray(8192)
        while (true) {
            if (isCancelled()) throw PdfPreviewFailure("索引任务已取消")
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    if (isCancelled()) throw PdfPreviewFailure("索引任务已取消")
    return digest.digest().joinToString("") { "%02x".format(it) }
}
