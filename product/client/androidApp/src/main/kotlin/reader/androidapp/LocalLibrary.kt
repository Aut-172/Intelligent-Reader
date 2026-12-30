package reader.androidapp

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteConstraintException
import android.net.Uri
import android.content.Intent
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import reader.core.ReadingProgressContract
import reader.core.ShortNoteAnchor
import reader.core.ShortNoteContract
import reader.core.ShortNoteUpsert
import reader.core.TextBlock
import reader.core.TextParser

data class LocalDocument(
    val id: String,
    val title: String,
    val markdown: Boolean,
    val fingerprint: String,
)

data class LocalNote(val ordinal: Int, val body: String)
internal data class EditableNote(val id: String, val ordinal: Int, val body: String)
class UserFacingFailure(message: String) : IOException(message)

internal data class ImportTask(val id: String, val title: String, val markdown: Boolean, val error: String?, val canRetry: Boolean)
internal data class ExportTask(val id: String, val count: Int, val state: String)
internal data class ReadingDraft(val id: String, val documentId: String, val fingerprint: String, val title: String, val ordinal: Int)
internal data class ProgressBindingScope(val sessionId: UUID, val deviceId: UUID, val gatewayOrigin: String = "")
internal data class ReadingProgressBinding(val id: String, val documentId: String, val fingerprint: String, val scope: ProgressBindingScope)
internal data class ReadingProgressPreview(val entityId: String, val documentVersionHash: String, val progressPercent: Int)

internal const val EXPORT_AWAITING = "awaiting_target"
internal const val EXPORT_READY = "ready"
internal const val EXPORT_WRITING = "writing"
internal const val EXPORT_DELIVERED = "delivered"
internal const val EXPORT_UNCERTAIN = "uncertain"

class LocalLibrary internal constructor(
    private val context: Context, databaseName: String, private val storageRoot: File,
) : SQLiteOpenHelper(context, databaseName, null, 7) {
    constructor(context: Context) : this(context, "library.db", context.filesDir)

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE documents (id TEXT PRIMARY KEY, title TEXT NOT NULL, markdown INTEGER NOT NULL, fingerprint TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE notes (id TEXT PRIMARY KEY, document_id TEXT NOT NULL REFERENCES documents(id), ordinal INTEGER NOT NULL, body TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL(READING_POSITIONS_SCHEMA)
        db.execSQL(IMPORT_TASKS_SCHEMA)
        db.execSQL(EXPORT_TASKS_SCHEMA)
        db.execSQL(EXPORT_TARGET_INDEX)
        db.execSQL(READING_DRAFTS_SCHEMA)
        db.execSQL(PROGRESS_BINDINGS_SCHEMA)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion in 1..6 && newVersion == 7) { "Unsupported library schema: $oldVersion -> $newVersion" }
        if (oldVersion == 1) db.execSQL(READING_POSITIONS_SCHEMA)
        if (oldVersion < 3) db.execSQL(IMPORT_TASKS_SCHEMA)
        if (oldVersion < 4) {
            db.execSQL(EXPORT_TASKS_SCHEMA)
            db.execSQL(EXPORT_TARGET_INDEX)
        }
        if (oldVersion < 5) db.execSQL(READING_DRAFTS_SCHEMA)
        if (oldVersion < 6) db.execSQL(PROGRESS_BINDINGS_SCHEMA)
        else db.execSQL("ALTER TABLE reading_progress_bindings ADD COLUMN gateway_origin TEXT NOT NULL DEFAULT ''")
    }

    internal fun stageImport(uri: Uri): String {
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
        return stageImport(title, markdown) {
            context.contentResolver.openInputStream(uri)
                ?: throw UserFacingFailure("无法读取所选文件；请检查系统授权")
        }
    }

    internal fun stageImport(title: String, markdown: Boolean, open: () -> InputStream): String = synchronized(snapshotLock) {
        val id = UUID.randomUUID().toString()
        val directory = File(storageRoot, "documents").apply { mkdirs() }
        val target = snapshot(id)
        val temporary = File(directory, "$id.tmp")
        try {
            open().use { input ->
                temporary.outputStream().use { output ->
                    copyImportBytes(input, output)
                    output.fd.sync()
                }
            }
            if (!temporary.renameTo(target)) throw UserFacingFailure("无法保存本地文件")
            val values = ContentValues().apply {
                put("id", id)
                put("title", title)
                put("markdown", if (markdown) 1 else 0)
                put("created_at", System.currentTimeMillis())
            }
            val database = writableDatabase
            database.beginTransaction()
            try {
                val count = database.rawQuery("SELECT count(*) FROM import_tasks", null).use { cursor ->
                    check(cursor.moveToFirst())
                    cursor.getInt(0)
                }
                if (count >= 8) throw UserFacingFailure("导入任务已满；请等待或丢弃不需要的任务")
                database.insertOrThrow("import_tasks", null, values)
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            id
        } catch (failure: Exception) {
            target.delete()
            throw failure
        } finally {
            temporary.delete()
        }
    }

    internal fun collectUnreferencedSnapshots() = synchronized(snapshotLock) {
        val referenced = readableDatabase.rawQuery("SELECT id FROM documents UNION SELECT id FROM import_tasks", null)
            .use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        File(storageRoot, "documents").listFiles()?.forEach { file ->
            if (file.isFile && SNAPSHOT_NAME.matches(file.name) && file.name.substringBefore('.') !in referenced) file.delete()
        }
        val exports = readableDatabase.rawQuery("SELECT id FROM export_tasks", null).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        File(storageRoot, "exports").listFiles()?.forEach { file ->
            if (file.isFile && EXPORT_SNAPSHOT_NAME.matches(file.name) && file.name.substringBefore('.') !in exports) file.delete()
        }
    }

    internal fun importTasks(): List<ImportTask> = readableDatabase.rawQuery(
        "SELECT id, title, markdown, error FROM import_tasks ORDER BY created_at, id", null,
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                val error = cursor.getString(3)
                add(ImportTask(id, cursor.getString(1), cursor.getInt(2) != 0, error,
                    error != null && canRetryImport(id, error)))
            }
        }
    }

    internal fun processImport(id: String, stopped: () -> Boolean) {
        val task = importTasks().firstOrNull { it.id == id && it.error == null } ?: return
        val bytes = snapshot(id).inputStream().use { input ->
            ByteArrayOutputStream().use { output ->
                copyImportBytes(input, output)
                output.toByteArray()
            }
        }
        val fingerprint = validatedImportFingerprint(bytes, task.markdown)
        val database = writableDatabase
        database.beginTransaction()
        try {
            if (!stopped() && database.delete("import_tasks", "id = ? AND error IS NULL", arrayOf(id)) == 1) {
                val values = ContentValues().apply {
                    put("id", id)
                    put("title", task.title)
                    put("markdown", if (task.markdown) 1 else 0)
                    put("fingerprint", fingerprint)
                    put("created_at", System.currentTimeMillis())
                }
                database.insertOrThrow("documents", null, values)
            }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    internal fun failImport(id: String, message: String) {
        val values = ContentValues().apply { put("error", message) }
        writableDatabase.update("import_tasks", values, "id = ? AND error IS NULL", arrayOf(id))
    }

    internal fun retryImport(id: String): Boolean {
        val error = readableDatabase.rawQuery("SELECT error FROM import_tasks WHERE id = ?", arrayOf(id)).use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: return false
        if (!canRetryImport(id, error)) return false
        val values = ContentValues().apply { putNull("error") }
        return writableDatabase.update("import_tasks", values, "id = ? AND error = ?", arrayOf(id, error)) == 1
    }

    private fun canRetryImport(id: String, error: String): Boolean = retryableImportError(error) &&
        snapshot(id).let { it.isFile && it.canRead() }

    internal fun discardImport(id: String): Boolean {
        val discarded = writableDatabase.delete("import_tasks", "id = ?", arrayOf(id)) == 1
        if (discarded) snapshot(id).delete()
        return discarded
    }

    private fun snapshot(id: String) = File(File(storageRoot, "documents"), "$id.txt")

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
        val file = snapshot(document.id)
        if (!file.isFile) throw UserFacingFailure("本地文件丢失，请重新导入")
        return TextParser.parse(file.readText(Charsets.UTF_8), document.markdown)
    }

    fun searchDocuments(query: String): DocumentSearchResult {
        val needle = query.trim()
        if (needle.isEmpty() || needle.length > 100) throw UserFacingFailure("搜索词须为 1–100 字")
        val candidates = readableDatabase.rawQuery(
            "SELECT id, title, markdown, fingerprint FROM documents ORDER BY created_at DESC, id DESC LIMIT 21", null,
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(LocalDocument(cursor.getString(0), cursor.getString(1), cursor.getInt(2) != 0, cursor.getString(3)))
                }
            }
        }
        val hits = mutableListOf<DocumentSearchHit>()
        var scanned = 0
        var remainingBytes = MAX_SEARCH_BYTES
        var incomplete = candidates.size > MAX_SEARCH_DOCUMENTS
        for (document in candidates.take(MAX_SEARCH_DOCUMENTS)) {
            if (hits.size == MAX_SEARCH_HITS) { incomplete = true; break }
            val file = snapshot(document.id)
            val size = file.length()
            if (!file.isFile || size <= 0 || size > remainingBytes) {
                incomplete = true
                continue
            }
            try {
                val bytes = file.inputStream().use { input ->
                    ByteArrayOutputStream().use { output ->
                        copyImportBytes(input, output, remainingBytes)
                        output.toByteArray()
                    }
                }
                remainingBytes -= bytes.size
                scanned++
                val blocks = TextParser.parse(bytes.toString(Charsets.UTF_8), document.markdown)
                hits += LocalSearch.find(blocks.map { SearchBlock(it.ordinal, it.text) }, needle, MAX_SEARCH_HITS - hits.size)
                    .map { DocumentSearchHit(document, it) }
            } catch (_: IOException) {
                incomplete = true
            }
        }
        return DocumentSearchResult(hits, scanned, incomplete || hits.size == MAX_SEARCH_HITS)
    }

    fun notes(document: LocalDocument): List<LocalNote> = notesFor(document.id)

    internal fun recentNotes(document: LocalDocument): List<EditableNote> {
        val valid = readableDatabase.rawQuery(
            "SELECT 1 FROM documents WHERE id = ? AND fingerprint = ?",
            arrayOf(document.id, document.fingerprint),
        ).use { it.moveToFirst() }
        if (!valid) throw UserFacingFailure("当前文档已失效，请从文档库重新打开")
        return readableDatabase.rawQuery(
            "SELECT id, ordinal, body FROM notes WHERE document_id = ? ORDER BY created_at DESC, rowid DESC LIMIT 20",
            arrayOf(document.id),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(EditableNote(cursor.getString(0), cursor.getInt(1), cursor.getString(2)))
            }
        }
    }

    internal fun currentNote(document: LocalDocument, id: String): EditableNote? = readableDatabase.rawQuery(
        "SELECT n.id, n.ordinal, n.body FROM notes n JOIN documents d ON n.document_id = d.id " +
            "WHERE n.id = ? AND d.id = ? AND d.fingerprint = ?",
        arrayOf(id, document.id, document.fingerprint),
    ).use { cursor ->
        if (cursor.moveToFirst()) EditableNote(cursor.getString(0), cursor.getInt(1), cursor.getString(2)) else null
    }

    internal fun shortNoteUpsert(document: LocalDocument, note: EditableNote): ShortNoteUpsert? {
        if (!readableDatabase.hasVersion(document) || currentNote(document, note.id) != note) return null
        val blocks = verifiedShortNoteBlocks(document) ?: return null
        return LocalShortNoteAdapter.upsert(document, note, blocks)
    }

    internal fun attachedShortNoteBlock(document: LocalDocument, anchor: ShortNoteAnchor): TextBlock? =
        verifiedShortNoteBlocks(document)?.let { LocalShortNoteAdapter.match(document, anchor, it) }

    internal fun attachedShortNoteBlock(document: LocalDocument, schemaVersion: Int, payload: Map<String, Any?>): TextBlock? =
        ShortNoteContract.parseUpsert(schemaVersion, payload)?.let { attachedShortNoteBlock(document, it.anchor) }

    private fun verifiedShortNoteBlocks(document: LocalDocument): List<TextBlock>? {
        if (!readableDatabase.hasVersion(document)) return null
        val bytes = try { progressSnapshot(document) } catch (_: IOException) { return null }
        return TextParser.parse(bytes.toString(Charsets.UTF_8), document.markdown)
    }

    internal fun editableNotes(document: LocalDocument, ordinal: Int): List<EditableNote> = readableDatabase.rawQuery(
        "SELECT id, ordinal, body FROM notes WHERE document_id = ? AND ordinal = ? ORDER BY created_at DESC, rowid DESC",
        arrayOf(document.id, ordinal.toString()),
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(EditableNote(cursor.getString(0), cursor.getInt(1), cursor.getString(2)))
        }
    }

    private fun notesFor(documentId: String): List<LocalNote> = readableDatabase.rawQuery(
        "SELECT ordinal, body FROM notes WHERE document_id = ? ORDER BY created_at DESC, rowid DESC",
        arrayOf(documentId),
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(LocalNote(cursor.getInt(0), cursor.getString(1)))
        }
    }

    internal fun stageExport(documentId: String): String = synchronized(snapshotLock) {
        val notes = notesFor(documentId)
        val id = UUID.randomUUID().toString()
        val directory = File(storageRoot, "exports").apply {
            if (!isDirectory && !mkdirs()) throw IOException("无法暂存笔记")
        }
        val temporary = File(directory, "$id.tmp")
        val target = exportSnapshot(id)
        try {
            writeNotesMarkdown(notes) {
                val file = FileOutputStream(temporary)
                boundedExportOutput(object : FilterOutputStream(file) {
                    override fun close() {
                        try { file.fd.sync() } finally { super.close() }
                    }
                }, MAX_EXPORT_BYTES)
            }
            if (!temporary.renameTo(target)) throw IOException("无法暂存笔记")
            val database = writableDatabase
            database.beginTransaction()
            try {
                val count = database.rawQuery("SELECT count(*) FROM export_tasks", null).use { cursor ->
                    check(cursor.moveToFirst())
                    cursor.getInt(0)
                }
                if (count >= 8) throw UserFacingFailure("导出任务已满；请丢弃不需要的任务")
                database.insertOrThrow("export_tasks", null, ContentValues().apply {
                    put("id", id)
                    put("note_count", notes.size)
                    put("state", EXPORT_AWAITING)
                    put("created_at", System.currentTimeMillis())
                })
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            id
        } catch (failure: Exception) {
            target.delete()
            throw failure
        } finally {
            temporary.delete()
        }
    }

    internal fun exportTasks(): List<ExportTask> = readableDatabase.rawQuery(
        "SELECT id, note_count, state FROM export_tasks ORDER BY created_at, id", null,
    ).use { cursor ->
        buildList { while (cursor.moveToNext()) add(ExportTask(cursor.getString(0), cursor.getInt(1), cursor.getString(2))) }
    }

    internal fun setExportTarget(id: String, destination: Uri): Boolean = synchronized(snapshotLock) {
        require(destination.scheme == "content") { "请选择系统文件选择器提供的导出位置" }
        if (!exportSnapshot(id).isFile) throw UserFacingFailure("导出快照丢失；未写入目标")
        try {
            writableDatabase.update("export_tasks", ContentValues().apply {
                put("destination", destination.toString())
                put("state", EXPORT_READY)
            }, "id = ? AND state = ? AND destination IS NULL", arrayOf(id, EXPORT_AWAITING)) == 1
        } catch (_: SQLiteConstraintException) {
            throw UserFacingFailure("该位置已有待交付的导出任务；请先检查任务，不会覆盖它")
        }
    }

    internal fun releaseUnusedExportGrant(destination: Uri) = synchronized(snapshotLock) {
        val referenced = readableDatabase.rawQuery("SELECT 1 FROM export_tasks WHERE destination = ? LIMIT 1",
            arrayOf(destination.toString())).use { it.moveToFirst() }
        if (!referenced) try {
            context.contentResolver.releasePersistableUriPermission(destination, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: SecurityException) {
            Unit
        }
    }

    internal fun reconcileExport(id: String) {
        writableDatabase.update("export_tasks", ContentValues().apply { put("state", EXPORT_UNCERTAIN) },
            "id = ? AND state = ?", arrayOf(id, EXPORT_WRITING))
    }

    internal fun deliverExport(id: String) {
        val database = writableDatabase
        val claimed = database.update("export_tasks", ContentValues().apply { put("state", EXPORT_WRITING) },
            "id = ? AND state = ? AND destination IS NOT NULL", arrayOf(id, EXPORT_READY)) == 1
        if (!claimed) return
        try {
            val destination = database.rawQuery("SELECT destination FROM export_tasks WHERE id = ?", arrayOf(id)).use {
                check(it.moveToFirst())
                Uri.parse(it.getString(0))
            }
            exportSnapshot(id).inputStream().use { input ->
                (context.contentResolver.openOutputStream(destination, "wt") ?: throw IOException("无法打开导出位置")).use { output ->
                    input.copyTo(output)
                }
            }
            database.update("export_tasks", ContentValues().apply { put("state", EXPORT_DELIVERED) },
                "id = ? AND state = ?", arrayOf(id, EXPORT_WRITING))
        } catch (_: Exception) {
            database.update("export_tasks", ContentValues().apply { put("state", EXPORT_UNCERTAIN) },
                "id = ? AND state = ?", arrayOf(id, EXPORT_WRITING))
        }
    }

    internal fun discardExport(id: String): Boolean = synchronized(snapshotLock) {
        val destination = readableDatabase.rawQuery("SELECT destination FROM export_tasks WHERE id = ?",
            arrayOf(id)).use { if (it.moveToFirst()) it.getString(0) else null }
        val removed = writableDatabase.delete("export_tasks", "id = ? AND state != ? AND state != ?",
            arrayOf(id, EXPORT_READY, EXPORT_WRITING)) == 1
        if (removed) {
            exportSnapshot(id).delete()
            destination?.let { releaseUnusedExportGrant(Uri.parse(it)) }
        }
        removed
    }

    private fun exportSnapshot(id: String) = File(File(storageRoot, "exports"), "$id.md")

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

    internal fun stageReadingDraft(document: LocalDocument, ordinal: Int): String {
        if (ordinal < 0) throw UserFacingFailure("请选择有效段落")
        val valid = readableDatabase.rawQuery(
            "SELECT 1 FROM documents WHERE id = ? AND fingerprint = ? AND markdown = ?",
            arrayOf(document.id, document.fingerprint, if (document.markdown) "1" else "0"),
        ).use { it.moveToFirst() }
        if (!valid || blocks(document).none { it.ordinal == ordinal }) {
            throw UserFacingFailure("文档或段落已变化，请重新打开")
        }
        val database = writableDatabase
        database.beginTransaction()
        try {
            val existing = database.rawQuery(
                "SELECT id FROM reading_drafts WHERE document_id = ? AND fingerprint = ? AND ordinal = ?",
                arrayOf(document.id, document.fingerprint, ordinal.toString()),
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            if (existing != null) {
                database.setTransactionSuccessful()
                return existing
            }
            val count = database.rawQuery("SELECT count(*) FROM reading_drafts", null).use { cursor ->
                check(cursor.moveToFirst())
                cursor.getInt(0)
            }
            if (count >= MAX_READING_DRAFTS) throw UserFacingFailure("本机待发草稿已达 50 条，请先取消部分草稿")
            val id = UUID.randomUUID().toString()
            database.insertOrThrow("reading_drafts", null, ContentValues().apply {
                put("id", id)
                put("document_id", document.id)
                put("fingerprint", document.fingerprint)
                put("ordinal", ordinal)
                put("created_at", System.currentTimeMillis())
            })
            database.setTransactionSuccessful()
            return id
        } finally {
            database.endTransaction()
        }
    }

    internal fun readingDrafts(): List<ReadingDraft> = readableDatabase.rawQuery(
        "SELECT r.id, r.document_id, r.fingerprint, d.title, r.ordinal " +
            "FROM reading_drafts r JOIN documents d ON d.id = r.document_id " +
            "ORDER BY r.created_at DESC, r.rowid DESC", null,
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(ReadingDraft(cursor.getString(0), cursor.getString(1),
                cursor.getString(2), cursor.getString(3), cursor.getInt(4)))
        }
    }

    internal fun cancelReadingDraft(id: String): Boolean =
        writableDatabase.delete("reading_drafts", "id = ?", arrayOf(id)) == 1

    internal fun bindReadingProgress(
        document: LocalDocument, remoteVersionHash: String, scope: ProgressBindingScope,
    ): ReadingProgressBinding {
        if (!VERSION_HASH.matches(remoteVersionHash) || remoteVersionHash != document.fingerprint) {
            throw UserFacingFailure("同步目标与本地文档版本不一致")
        }
        if (!readableDatabase.hasVersion(document)) throw UserFacingFailure("本地文档已变化，请重新打开")
        progressSnapshot(document)
        val database = writableDatabase
        database.beginTransaction()
        try {
            if (!database.hasVersion(document)) throw UserFacingFailure("本地文档已变化，请重新打开")
            val existing = database.progressBinding(document.id)
            val binding = if (existing != null) {
                if (existing.fingerprint != remoteVersionHash || existing.scope != scope) {
                    throw UserFacingFailure("已有不同的同步绑定，请先解除绑定")
                }
                existing
            } else {
                val id = UUID.randomUUID().toString()
                database.insertOrThrow("reading_progress_bindings", null, ContentValues().apply {
                    put("id", id)
                    put("document_id", document.id)
                    put("fingerprint", remoteVersionHash)
                    put("session_id", scope.sessionId.toString())
                    put("device_id", scope.deviceId.toString())
                    put("gateway_origin", scope.gatewayOrigin)
                })
                ReadingProgressBinding(id, document.id, remoteVersionHash, scope)
            }
            database.setTransactionSuccessful()
            return binding
        } finally {
            database.endTransaction()
        }
    }

    internal fun readingProgressBinding(document: LocalDocument, scope: ProgressBindingScope): ReadingProgressBinding? {
        val database = readableDatabase
        return database.progressBinding(document.id)?.takeIf {
            it.fingerprint == document.fingerprint && it.scope == scope && database.hasVersion(document)
        }
    }

    internal fun unbindReadingProgress(binding: ReadingProgressBinding): Boolean =
        writableDatabase.delete("reading_progress_bindings",
            "id = ? AND document_id = ? AND fingerprint = ? AND session_id = ? AND device_id = ? AND gateway_origin = ?",
            arrayOf(binding.id, binding.documentId, binding.fingerprint, binding.scope.sessionId.toString(),
                binding.scope.deviceId.toString(), binding.scope.gatewayOrigin)) == 1

    internal fun unbindCurrentProgress(document: LocalDocument, scope: ProgressBindingScope): Boolean {
        val database = readableDatabase
        if (!database.hasVersion(document)) return false
        val binding = database.progressBinding(document.id) ?: return false
        if (binding.fingerprint != document.fingerprint ||
            binding.scope !in listOf(scope, scope.copy(gatewayOrigin = ""))) return false
        return unbindReadingProgress(binding)
    }

    internal fun previewBoundReadingDraft(draftId: String, document: LocalDocument, binding: ReadingProgressBinding): ReadingProgressPreview {
        if (readingProgressBinding(document, binding.scope) != binding) throw UserFacingFailure("同步绑定已变化")
        val bytes = progressSnapshot(document)
        val blocks = TextParser.parse(bytes.toString(Charsets.UTF_8), document.markdown)
        val ordinal = readableDatabase.rawQuery(
            "SELECT r.ordinal FROM reading_drafts r JOIN reading_progress_bindings b " +
                "ON b.document_id = r.document_id AND b.fingerprint = r.fingerprint " +
                "JOIN documents d ON d.id = r.document_id AND d.fingerprint = r.fingerprint " +
                "WHERE r.id = ? AND b.id = ? AND b.document_id = ? AND b.fingerprint = ? AND d.markdown = ?",
            arrayOf(draftId, binding.id, document.id, document.fingerprint, if (document.markdown) "1" else "0"),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else null }
        if (ordinal == null || blocks.getOrNull(ordinal)?.ordinal != ordinal) throw UserFacingFailure("本机草稿已变化")
        return ReadingProgressPreview(ReadingProgressContract.entityId(document.fingerprint), document.fingerprint,
            ReadingProgressContract.percent(ordinal, blocks.size))
    }

    private fun progressSnapshot(document: LocalDocument): ByteArray {
        val bytes = snapshot(document.id).inputStream().use { input ->
            ByteArrayOutputStream().use { output ->
                copyImportBytes(input, output)
                output.toByteArray()
            }
        }
        if (validatedImportFingerprint(bytes, document.markdown) != document.fingerprint) {
            throw UserFacingFailure("本地副本已变化，请重新导入")
        }
        return bytes
    }

    private fun SQLiteDatabase.hasVersion(document: LocalDocument): Boolean = rawQuery(
        "SELECT 1 FROM documents WHERE id = ? AND fingerprint = ? AND markdown = ?",
        arrayOf(document.id, document.fingerprint, if (document.markdown) "1" else "0"),
    ).use { it.moveToFirst() }

    private fun SQLiteDatabase.progressBinding(documentId: String): ReadingProgressBinding? = rawQuery(
        "SELECT id, fingerprint, session_id, device_id, gateway_origin FROM reading_progress_bindings WHERE document_id = ?",
        arrayOf(documentId),
    ).use { cursor ->
        if (!cursor.moveToFirst()) null else ReadingProgressBinding(cursor.getString(0), documentId, cursor.getString(1),
            ProgressBindingScope(UUID.fromString(cursor.getString(2)), UUID.fromString(cursor.getString(3)), cursor.getString(4)))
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

    internal fun updateNote(document: LocalDocument, note: EditableNote, body: String): Boolean {
        val text = body.trim()
        require(text.isNotEmpty() && text.length <= 4000) { "笔记须为 1–4000 字" }
        return writableDatabase.update("notes", ContentValues().apply { put("body", text) },
            "id = ? AND document_id = ? AND ordinal = ? AND body = ?",
            arrayOf(note.id, document.id, note.ordinal.toString(), note.body)) == 1
    }

    internal fun deleteNote(document: LocalDocument, note: EditableNote): Boolean =
        writableDatabase.delete("notes",
            "id = ? AND document_id = ? AND ordinal = ? AND body = ? " +
                "AND EXISTS (SELECT 1 FROM documents WHERE id = ? AND fingerprint = ?)",
            arrayOf(note.id, document.id, note.ordinal.toString(), note.body, document.id, document.fingerprint)) == 1

    companion object {
        private val snapshotLock = Any()
        private val SNAPSHOT_NAME = Regex("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}\\.(txt|tmp)")
        private val EXPORT_SNAPSHOT_NAME = Regex("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}\\.(md|tmp)")
        private const val MAX_EXPORT_BYTES = 4 * 1024 * 1024
        private const val MAX_SEARCH_DOCUMENTS = 20
        private const val MAX_SEARCH_BYTES = 8 * 1024 * 1024
        private const val MAX_SEARCH_HITS = 30
        private const val MAX_READING_DRAFTS = 50
        private val VERSION_HASH = Regex("[0-9a-f]{64}")
        private const val PROGRESS_BINDINGS_SCHEMA = """CREATE TABLE reading_progress_bindings (
            id TEXT NOT NULL PRIMARY KEY,
            document_id TEXT NOT NULL UNIQUE REFERENCES documents(id) ON DELETE CASCADE,
            fingerprint TEXT NOT NULL,
            session_id TEXT NOT NULL,
            device_id TEXT NOT NULL,
            gateway_origin TEXT NOT NULL DEFAULT ''
        )"""
        private const val EXPORT_TASKS_SCHEMA = """CREATE TABLE export_tasks (
            id TEXT NOT NULL PRIMARY KEY,
            note_count INTEGER NOT NULL,
            state TEXT NOT NULL,
            destination TEXT,
            created_at INTEGER NOT NULL
        )"""
        private const val EXPORT_TARGET_INDEX = """CREATE UNIQUE INDEX export_target_active ON export_tasks(destination)
            WHERE destination IS NOT NULL AND state IN ('ready', 'writing')"""
        private const val READING_POSITIONS_SCHEMA = """CREATE TABLE reading_positions (
            document_id TEXT NOT NULL PRIMARY KEY REFERENCES documents(id),
            fingerprint TEXT NOT NULL,
            ordinal INTEGER NOT NULL CHECK (ordinal >= 0)
        )"""
        private const val READING_DRAFTS_SCHEMA = """CREATE TABLE reading_drafts (
            id TEXT NOT NULL PRIMARY KEY,
            document_id TEXT NOT NULL REFERENCES documents(id),
            fingerprint TEXT NOT NULL,
            ordinal INTEGER NOT NULL CHECK (ordinal >= 0),
            created_at INTEGER NOT NULL,
            UNIQUE (document_id, fingerprint, ordinal)
        )"""
        private const val IMPORT_TASKS_SCHEMA = """CREATE TABLE import_tasks (
            id TEXT NOT NULL PRIMARY KEY,
            title TEXT NOT NULL,
            markdown INTEGER NOT NULL,
            created_at INTEGER NOT NULL,
            error TEXT
        )"""
    }
}
