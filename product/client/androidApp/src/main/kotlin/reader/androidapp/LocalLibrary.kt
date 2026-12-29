package reader.androidapp

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import reader.core.TextBlock
import reader.core.TextParser

data class LocalDocument(
    val id: String,
    val title: String,
    val markdown: Boolean,
    val fingerprint: String,
)

data class LocalNote(val ordinal: Int, val body: String)
class UserFacingFailure(message: String) : IOException(message)

class LocalLibrary(private val context: Context) : SQLiteOpenHelper(context, "library.db", null, 2) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE documents (id TEXT PRIMARY KEY, title TEXT NOT NULL, markdown INTEGER NOT NULL, fingerprint TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE notes (id TEXT PRIMARY KEY, document_id TEXT NOT NULL REFERENCES documents(id), ordinal INTEGER NOT NULL, body TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL(READING_POSITIONS_SCHEMA)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion == 1 && newVersion == 2) { "Unsupported library schema: $oldVersion -> $newVersion" }
        db.execSQL(READING_POSITIONS_SCHEMA)
    }

    fun import(uri: Uri): LocalDocument {
        val title = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }?.substringAfterLast('/')?.substringAfterLast('\\')?.replace(Regex("[\\p{Cntrl}]"), " ")
            ?.trim()?.take(160)?.takeIf { it.isNotBlank() }
            ?: throw UserFacingFailure("无法读取所选文件名")
        val markdown = when (title.substringAfterLast('.', "").lowercase()) {
            "txt" -> false
            "md", "markdown" -> true
            else -> throw UserFacingFailure("仅支持 .txt、.md 和 .markdown 文件")
        }
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > MAX_BYTES) throw UserFacingFailure("文件超过 10 MiB 限制")
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        } ?: throw UserFacingFailure("无法读取所选文件；请检查系统授权")
        val text = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        } catch (failure: CharacterCodingException) {
            throw UserFacingFailure("文件不是有效的 UTF-8 文本")
        }
        if ('\u0000' in text) throw UserFacingFailure("文件包含二进制内容，无法作为文本导入")
        if (TextParser.parse(text, markdown).none { it.text.isNotBlank() }) {
            throw UserFacingFailure("文件没有可阅读的文本")
        }
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val document = LocalDocument(UUID.randomUUID().toString(), title, markdown, fingerprint)
        val directory = File(context.filesDir, "documents").apply { mkdirs() }
        val target = File(directory, "${document.id}.txt")
        val temporary = File(directory, "${document.id}.tmp")
        try {
            temporary.outputStream().use { it.write(bytes) }
            if (!temporary.renameTo(target)) throw UserFacingFailure("无法保存本地文件")
            val values = ContentValues().apply {
                put("id", document.id)
                put("title", document.title)
                put("markdown", if (document.markdown) 1 else 0)
                put("fingerprint", document.fingerprint)
                put("created_at", System.currentTimeMillis())
            }
            writableDatabase.insertOrThrow("documents", null, values)
            return document
        } catch (failure: Exception) {
            target.delete()
            throw failure
        } finally {
            temporary.delete()
        }
    }

    fun documents(): List<LocalDocument> = readableDatabase.rawQuery(
        "SELECT id, title, markdown, fingerprint FROM documents ORDER BY created_at DESC", null,
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(LocalDocument(cursor.getString(0), cursor.getString(1), cursor.getInt(2) != 0, cursor.getString(3)))
            }
        }
    }

    fun blocks(document: LocalDocument): List<TextBlock> {
        val file = File(File(context.filesDir, "documents"), "${document.id}.txt")
        if (!file.isFile) throw UserFacingFailure("本地文件丢失，请重新导入")
        return TextParser.parse(file.readText(Charsets.UTF_8).removePrefix("\uFEFF"), document.markdown)
    }

    fun notes(document: LocalDocument): List<LocalNote> = notesFor(document.id)

    private fun notesFor(documentId: String): List<LocalNote> = readableDatabase.rawQuery(
        "SELECT ordinal, body FROM notes WHERE document_id = ? ORDER BY created_at DESC, rowid DESC",
        arrayOf(documentId),
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(LocalNote(cursor.getInt(0), cursor.getString(1)))
        }
    }

    fun exportNotes(documentId: String, destination: Uri): Int {
        require(destination.scheme == ContentResolver.SCHEME_CONTENT) { "请选择系统文件选择器提供的导出位置" }
        val notes = notesFor(documentId)
        try {
            writeNotesMarkdown(notes) {
                context.contentResolver.openOutputStream(destination, "wt") ?: throw IOException()
            }
        } catch (_: SecurityException) {
            throw UserFacingFailure("没有导出位置的写入权限；请重新选择位置")
        } catch (_: IOException) {
            throw UserFacingFailure("笔记导出未完成；目标可能有不完整文件，本机笔记未改动")
        }
        return notes.size
    }

    fun readingPosition(document: LocalDocument): Int? = readableDatabase.rawQuery(
        "SELECT ordinal FROM reading_positions WHERE document_id = ? AND fingerprint = ?",
        arrayOf(document.id, document.fingerprint),
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else null }

    fun saveReadingPosition(document: LocalDocument, ordinal: Int) {
        val values = ContentValues().apply {
            put("document_id", document.id)
            put("fingerprint", document.fingerprint)
            put("ordinal", ordinal)
        }
        check(writableDatabase.replaceOrThrow("reading_positions", null, values) != -1L)
    }

    fun addNote(document: LocalDocument, ordinal: Int, body: String) {
        val text = body.trim()
        require(text.isNotEmpty() && text.length <= 4000) { "笔记须为 1–4000 字" }
        val values = ContentValues().apply {
            put("id", UUID.randomUUID().toString())
            put("document_id", document.id)
            put("ordinal", ordinal)
            put("body", text)
            put("created_at", System.currentTimeMillis())
        }
        writableDatabase.insertOrThrow("notes", null, values)
    }

    companion object {
        private const val MAX_BYTES = 10 * 1024 * 1024
        private const val READING_POSITIONS_SCHEMA = """CREATE TABLE reading_positions (
            document_id TEXT NOT NULL PRIMARY KEY REFERENCES documents(id),
            fingerprint TEXT NOT NULL,
            ordinal INTEGER NOT NULL CHECK (ordinal >= 0)
        )"""
    }
}
