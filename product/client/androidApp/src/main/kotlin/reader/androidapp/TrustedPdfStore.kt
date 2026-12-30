package reader.androidapp

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal class TrustedPdfStore(private val context: Context) {
    private val directory = File(context.filesDir, "trusted-pdf")
    private val pages = context.getSharedPreferences("trusted-pdf-pages", Context.MODE_PRIVATE)
    private val names = context.getSharedPreferences("trusted-pdf-names", Context.MODE_PRIVATE)
    private val bookmarks = context.getSharedPreferences("trusted-pdf-bookmarks", Context.MODE_PRIVATE)

    fun cleanupAbandoned() = synchronized(publishLock) {
        cleanupPendingLocked()
        val existing = entries().toSet()
        pages.all.keys.filter { it !in existing }.takeIf { it.isNotEmpty() }?.let { stale ->
            pages.edit().apply { stale.forEach { remove(it) } }.commit()
        }
        names.all.keys.filter { it !in existing }.takeIf { it.isNotEmpty() }?.let { stale ->
            names.edit().apply { stale.forEach { remove(it) } }.commit()
        }
        bookmarks.all.keys.filter { it !in existing }.takeIf { it.isNotEmpty() }?.let { stale ->
            bookmarks.edit().apply { stale.forEach { remove(it) } }.commit()
        }
    }

    private fun cleanupPendingLocked() {
        directory.listFiles()?.filter { it.isFile && it.name.startsWith(".pending-") && it.name.endsWith(".tmp") }
            ?.forEach { it.delete() }
    }

    fun importFromSaf(uri: Uri): String {
        if (!isTrustedLocalPdfUri(uri)) throw PdfPreviewFailure("仅接受系统本机存储、下载或媒体提供方")
        val displayName = try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) validatedPdfDisplayName(cursor.getString(0)) else null
            }
        } catch (_: Exception) {
            null
        }
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw PdfPreviewFailure("无法读取所选文件")
        descriptor.use {
            validatePdfPreviewFileSize(it.statSize)
            try {
                Os.lseek(it.fileDescriptor, 0, OsConstants.SEEK_SET)
            } catch (_: Exception) {
                throw PdfPreviewFailure("文件描述符不可定位；未导入")
            }
            return publish(FileInputStream(it.fileDescriptor), it.statSize, displayName)
        }
    }

    internal fun publish(input: InputStream, declaredSize: Long, displayName: String? = null): String = synchronized(publishLock) {
        cleanupPendingLocked()
        validatePdfPreviewFileSize(declaredSize)
        if (!directory.isDirectory && !directory.mkdirs()) throw PdfPreviewFailure("无法创建本地 PDF 存储")
        if (entries().size >= MAX_ENTRIES) throw PdfPreviewFailure("最多保留 $MAX_ENTRIES 个 PDF；未导入")
        val pending = File.createTempFile(".pending-", ".tmp", directory)
        try {
            FileOutputStream(pending).use { output ->
                val buffer = ByteArray(8192)
                var copied = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) throw PdfPreviewFailure("文件读取未继续；未导入")
                    copied += count
                    if (copied > PdfPagePreview.MAX_FILE_BYTES) throw PdfPreviewFailure("PDF 超过 25 MiB；未导入")
                    output.write(buffer, 0, count)
                }
                if (copied != declaredSize) throw PdfPreviewFailure("文件在复制期间发生变化；未导入")
                output.fd.sync()
            }
            val preview = PdfPagePreview(context).render(Uri.fromFile(pending), 0)
            preview.bitmap.recycle()
            val id = UUID.randomUUID().toString()
            Files.move(pending.toPath(), File(directory, "$id.pdf").toPath(), StandardCopyOption.ATOMIC_MOVE)
            validatedPdfDisplayName(displayName)?.let { name ->
                try {
                    names.edit().putString(id, name).commit()
                } catch (_: Exception) {
                    Unit
                }
            }
            id
        } finally {
            pending.delete()
        }
    }

    fun entries(): List<String> = directory.listFiles()
        ?.asSequence()
        ?.filter { it.isFile && it.name.matches(ENTRY_NAME) && it.length() in 1..PdfPagePreview.MAX_FILE_BYTES }
        ?.sortedByDescending { it.lastModified() }
        ?.map { it.name.removeSuffix(".pdf") }
        ?.toList() ?: emptyList()

    fun open(id: String): Uri? {
        if (!id.matches(ENTRY_ID)) return null
        val file = File(directory, "$id.pdf")
        return if (file.isFile && file.length() in 1..PdfPagePreview.MAX_FILE_BYTES) Uri.fromFile(file) else null
    }

    fun displayName(id: String): String =
        if (open(id) != null) validatedPdfDisplayName(runCatching { names.getString(id, null) }.getOrNull())
            ?: "PDF ${id.take(8)}"
        else "PDF ${id.take(8)}"

    fun readingPage(id: String): Int {
        if (open(id) == null) return 0
        return pages.getInt(id, 0).takeIf { it in 0 until PdfPagePreview.MAX_PAGES } ?: 0
    }

    fun saveReadingPage(id: String, page: Int) = synchronized(publishLock) {
        if (page in 0 until PdfPagePreview.MAX_PAGES && open(id) != null) {
            pages.edit().putInt(id, page).apply()
        }
    }

    fun bookmarkedPages(id: String): List<Int> {
        if (open(id) == null) return emptyList()
        return runCatching { bookmarks.getString(id, null) }.getOrNull()
            ?.split(',')
            ?.mapNotNull { it.toIntOrNull()?.takeIf { page -> page in 0 until PdfPagePreview.MAX_PAGES } }
            ?.distinct()?.sorted()?.take(MAX_BOOKMARKS) ?: emptyList()
    }

    fun addBookmark(id: String, page: Int): Boolean = synchronized(publishLock) {
        if (page !in 0 until PdfPagePreview.MAX_PAGES || open(id) == null) return@synchronized false
        val current = bookmarkedPages(id)
        if (page in current) return@synchronized true
        if (current.size >= MAX_BOOKMARKS) return@synchronized false
        bookmarks.edit().putString(id, (current + page).sorted().joinToString(",")).commit()
    }

    fun removeBookmark(id: String, page: Int): Boolean = synchronized(publishLock) {
        if (open(id) == null) return@synchronized false
        val current = bookmarkedPages(id)
        if (page !in current) return@synchronized false
        val remaining = current - page
        val edit = bookmarks.edit()
        if (remaining.isEmpty()) edit.remove(id) else edit.putString(id, remaining.joinToString(","))
        edit.commit()
    }

    fun remove(id: String): Boolean = synchronized(publishLock) {
        if (!id.matches(ENTRY_ID)) return@synchronized false
        val removed = File(directory, "$id.pdf").delete()
        if (removed) {
            pages.edit().remove(id).commit()
            names.edit().remove(id).commit()
            bookmarks.edit().remove(id).commit()
        }
        removed
    }

    companion object {
        private const val MAX_ENTRIES = 20
        private const val MAX_BOOKMARKS = 20
        private const val MAX_DISPLAY_NAME_LENGTH = 120
        private val publishLock = Any()
        private val ENTRY_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val ENTRY_NAME = Regex("${ENTRY_ID.pattern}\\.pdf")
        private val LOCAL_DOCUMENT_AUTHORITIES = setOf(
            "com.android.externalstorage.documents",
            "com.android.providers.downloads.documents",
            "com.android.providers.media.documents"
        )

        fun isTrustedLocalPdfUri(uri: Uri): Boolean =
            uri.scheme == "content" && uri.authority in LOCAL_DOCUMENT_AUTHORITIES

        internal fun validatedPdfDisplayName(value: String?): String? {
            if (value == null || value.length > MAX_DISPLAY_NAME_LENGTH) return null
            val name = value.trim()
            if (name.isEmpty() || name == "." || name == ".." || name.any {
                    val type = Character.getType(it)
                    it == '/' || it == '\\' || it == ':' || Character.isISOControl(it) ||
                        Character.isSurrogate(it) || type == Character.FORMAT.toInt() ||
                        type == Character.LINE_SEPARATOR.toInt() || type == Character.PARAGRAPH_SEPARATOR.toInt()
                }) return null
            return name
        }
    }
}
