package reader.windows.local

import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Clock
import java.util.HexFormat
import java.util.Locale
import java.util.UUID

data class Document(val id: String, val title: String, val version: String, val status: String, val degradation: String?)
data class Task(val id: String, val version: String, val status: String, val attempts: Int, val failure: String?)
data class SearchHit(val documentId: String, val version: String, val block: Block)
data class Note(val id: String, val version: String, val ordinal: Int, val text: String, val stale: Boolean)
data class Position(val version: String, val ordinal: Int, val stale: Boolean)

class LocalLibrary(database: Path, private val clock: Clock = Clock.systemUTC()) {
    private val storage = Storage(database.normalize())

    fun import(source: Path, replaceDocument: String? = null, expectedVersion: String? = null): Document {
        require(expectedVersion == null || replaceDocument != null) { "DOCUMENT_NOT_FOUND" }
        val title = source.fileName.toString()
        val format = when (title.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "txt" -> Format.TEXT
            "md", "markdown" -> Format.MARKDOWN
            "pdf" -> Format.PDF
            else -> throw IllegalArgumentException("UNSUPPORTED_FORMAT")
        }
        require(Files.isRegularFile(source)) { "FILE_UNAVAILABLE" }
        val content = Files.newInputStream(source).use { it.readNBytes(MAX_FILE_BYTES + 1) }
        require(content.size <= MAX_FILE_BYTES) { "FILE_LIMIT_EXCEEDED" }
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content))
        return storage.write { db ->
            val known = db.rows("SELECT document_id FROM version WHERE hash = ?", hash) { getString(1) }.singleOrNull()
            val id = replaceDocument ?: known ?: UUID.randomUUID().toString()
            require(known == null || known == id) { "VERSION_ALREADY_LINKED" }
            if (replaceDocument != null) {
                require(db.execute("UPDATE document SET current_hash = ? WHERE id = ? AND current_hash = COALESCE(?,current_hash)",
                    hash, id, expectedVersion) == 1) {
                    if (expectedVersion == null) "DOCUMENT_NOT_FOUND" else "DOCUMENT_VERSION_CHANGED_REFRESH"
                }
            } else if (known == null) {
                db.execute("INSERT INTO document(id,title,current_hash) VALUES(?,?,?)", id, title, hash)
            }
            if (known == null) {
                db.execute("INSERT INTO version(document_id,hash,format,content) VALUES(?,?,?,?)", id, hash, format.name, content)
                db.execute("INSERT INTO task(id,version_hash) VALUES(?,?)", UUID.randomUUID().toString(), hash)
            }
            db.rows("$DOCUMENT_SELECT WHERE d.id = ?", id, map = ::document).single()
        }
    }

    fun documents(): List<Document> = storage.read { db -> db.rows("$DOCUMENT_SELECT ORDER BY d.title,d.id", map = ::document) }

    fun pdfPageCount(documentId: String, expectedVersion: String): Int =
        PdfPagePreview.pageCount(pdfBytes(documentId, expectedVersion))

    fun pdfPage(documentId: String, expectedVersion: String, page: Int): BufferedImage {
        require(page in 1..500) { "PDF_PAGE_OUT_OF_RANGE" }
        return PdfPagePreview.render(pdfBytes(documentId, expectedVersion), page)
    }

    fun pdfPage(documentId: String, expectedVersion: String, page: Int,
                targetWidth: Int, targetHeight: Int): BufferedImage {
        require(page in 1..500) { "PDF_PAGE_OUT_OF_RANGE" }
        return PdfPagePreview.render(pdfBytes(documentId, expectedVersion), page, targetWidth, targetHeight)
    }

    private fun pdfBytes(documentId: String, expectedVersion: String): ByteArray {
        val source = storage.read { db ->
            db.rows("""SELECT v.format,v.content FROM document d JOIN version v ON v.hash=d.current_hash
                WHERE d.id=? AND d.current_hash=?""", documentId, expectedVersion) {
                getString(1) to getBytes(2)
            }.singleOrNull()
        } ?: throw IllegalArgumentException("DOCUMENT_VERSION_CHANGED_REFRESH")
        require(source.first == Format.PDF.name) { "NOT_A_PDF" }
        require(source.second.size <= MAX_FILE_BYTES) { "FILE_LIMIT_EXCEEDED" }
        return source.second
    }

    fun tasks(): List<Task> = storage.read { db ->
        db.rows("SELECT id,version_hash,status,attempts,failure FROM task ORDER BY rowid") {
            Task(getString(1), getString(2), getString(3), getInt(4), getString(5))
        }
    }

    fun retryUnindexed(documentId: String, expectedVersion: String? = null) = storage.write { db ->
        val hash = db.rows("SELECT current_hash FROM document WHERE id=?", documentId) { getString(1) }.singleOrNull()
        requireNotNull(hash) { "DOCUMENT_NOT_FOUND" }
        require(expectedVersion == null || hash == expectedVersion) { "DOCUMENT_VERSION_CHANGED_REFRESH" }
        require(db.execute("""UPDATE task SET status='QUEUED',attempts=0,lease_until=NULL,owner=NULL,failure=NULL
            WHERE version_hash=? AND (status='FAILED' OR (status='SUCCEEDED' AND EXISTS (
                SELECT 1 FROM version WHERE hash=? AND degradation='OCR_REQUIRED'
            ))) AND NOT EXISTS (SELECT 1 FROM content_block WHERE version_hash=?)""", hash, hash, hash) == 1) {
            "RETRY_REQUIRES_UNINDEXED_FAILED_OR_OCR_DOCUMENT"
        }
        db.execute("UPDATE version SET status='QUEUED',degradation=NULL WHERE hash=?", hash)
        Unit
    }

    fun processNext(): Boolean = processNext(TesseractOcr.fromEnvironment())

    internal fun processNext(ocr: OcrEngine): Boolean {
        val now = clock.millis()
        val owner = UUID.randomUUID().toString()
        val task = storage.write { db ->
            db.execute("""UPDATE task SET status='FAILED', failure='LEASE_EXHAUSTED', owner=NULL, lease_until=NULL
                WHERE status='RUNNING' AND lease_until <= ? AND attempts >= ?""", now, ATTEMPTS)
            db.execute("""UPDATE version SET status='FAILED' WHERE status='QUEUED' AND
                hash IN (SELECT version_hash FROM task WHERE status='FAILED' AND failure='LEASE_EXHAUSTED')""")
            db.rows("""UPDATE task SET status='RUNNING', attempts=attempts+1, lease_until=?, owner=? WHERE id = (
                SELECT id FROM task WHERE status='QUEUED' OR (status='RUNNING' AND lease_until <= ?)
                ORDER BY rowid LIMIT 1) RETURNING version_hash""", now + LEASE_MS, owner, now) { getString(1) }.singleOrNull()
        } ?: return false
        val input = storage.read { db ->
            db.rows("SELECT format,content FROM version WHERE hash = ?", task) {
                Format.valueOf(getString(1)) to getBytes(2)
            }.single()
        }
        val parsed = try { LocalParser.parse(input.first, input.second, ocr) } catch (failure: ParseFailure) {
            finish(task, owner, failure.code, null)
            return true
        }
        finish(task, owner, null, parsed)
        return true
    }

    private fun finish(hash: String, owner: String, failure: String?, parsed: ParseResult?) = storage.write { db ->
        val status = if (failure == null) "READY" else "FAILED"
        val updated = db.execute("""UPDATE task SET status=?, failure=?, owner=NULL, lease_until=NULL
            WHERE version_hash=? AND owner=? AND status='RUNNING' AND lease_until > ?""",
            if (failure == null) "SUCCEEDED" else "FAILED", failure, hash, owner, clock.millis())
        if (updated == 1) {
            parsed?.blocks?.forEach { block ->
                val row = db.rows("""INSERT INTO content_block(version_hash,ordinal,page,heading,body)
                    VALUES(?,?,?,?,?) RETURNING id""", hash, block.ordinal, block.page, block.heading, block.text) { getLong(1) }.single()
                db.execute("INSERT INTO fulltext(rowid,tokens) VALUES(?,?)", row, tokenize(block.text))
            }
            db.execute("UPDATE version SET status=?, degradation=? WHERE hash=?", status, parsed?.degradation?.name, hash)
        }
    }

    fun blocks(documentId: String): List<Block> = storage.read { db ->
        db.rows("""SELECT b.ordinal,b.page,b.heading,b.body FROM document d
            JOIN content_block b ON b.version_hash=d.current_hash WHERE d.id=? ORDER BY b.ordinal""", documentId, map = ::block)
    }

    internal fun currentBlock(documentId: String, version: String, ordinal: Int): Block? = storage.read { db ->
        db.rows("""SELECT b.ordinal,b.page,b.heading,b.body FROM document d
            JOIN content_block b ON b.version_hash=d.current_hash
            WHERE d.id=? AND d.current_hash=? AND b.ordinal=?""", documentId, version, ordinal, map = ::block).singleOrNull()
    }

    fun search(query: String, documentId: String? = null, limit: Int = 30): List<SearchHit> {
        require(query.length <= 256 && limit in 1..100) { "INVALID_SEARCH" }
        val phrase = tokenize(query)
        if (!phrase.codePoints().anyMatch { Character.isLetterOrDigit(it) }) return emptyList()
        return storage.read { db ->
            db.rows("""SELECT d.id,d.current_hash,b.ordinal,b.page,b.heading,b.body FROM fulltext
                JOIN content_block b ON b.id=fulltext.rowid JOIN document d ON d.current_hash=b.version_hash
                WHERE fulltext MATCH ? AND (? IS NULL OR d.id=?)
                ORDER BY bm25(fulltext),d.id,b.ordinal LIMIT ?""", "\"${phrase.replace("\"", "\"\"")}\"", documentId, documentId, limit) {
                SearchHit(getString(1), getString(2), Block(getInt(3), getObject(4) as? Int, getString(5), getString(6)))
            }
        }
    }

    fun saveNote(documentId: String, version: String, ordinal: Int, text: String): Note {
        require(text.isNotBlank() && text.length <= 8_000) { "INVALID_NOTE" }
        return storage.write { db ->
            val note = Note(UUID.randomUUID().toString(), version, ordinal, text, false)
            require(db.execute("""INSERT INTO note(id,version_hash,ordinal,body) SELECT ?,?,?,?
                FROM document d JOIN content_block b ON b.version_hash=d.current_hash
                WHERE d.id=? AND d.current_hash=? AND b.ordinal=?""",
                note.id, version, ordinal, text, documentId, version, ordinal) == 1) { "STALE_OR_MISSING_ANCHOR" }
            note
        }
    }

    fun notes(documentId: String): List<Note> = storage.read { db ->
        db.rows("""SELECT n.id,n.version_hash,n.ordinal,n.body,n.version_hash <> d.current_hash FROM note n
            JOIN version v ON v.hash=n.version_hash JOIN document d ON d.id=v.document_id
            WHERE d.id=? ORDER BY n.rowid""", documentId) { Note(getString(1), getString(2), getInt(3), getString(4), getBoolean(5)) }
    }

    internal fun requireCurrentNote(documentId: String, version: String, expected: Note) {
        require(!expected.stale && expected.version == version) { "NOTE_CHANGED_REFRESH" }
        storage.read { db ->
            require(db.rows("""SELECT n.ordinal FROM document d
                JOIN note n ON n.version_hash=d.current_hash
                JOIN content_block b ON b.version_hash=n.version_hash AND b.ordinal=n.ordinal
                WHERE d.id=? AND d.current_hash=? AND n.id=? AND n.ordinal=? AND n.body=?""",
                documentId, version, expected.id, expected.ordinal, expected.text) { getInt(1) }.singleOrNull() != null) {
                "NOTE_CHANGED_REFRESH"
            }
        }
    }

    internal fun editNote(documentId: String, expected: Note, text: String): Note {
        require(text.isNotBlank() && text.length <= 8_000) { "INVALID_NOTE" }
        require(!expected.stale) { "NOTE_CHANGED_REFRESH" }
        return storage.write { db ->
            require(db.execute("""UPDATE note SET body=? WHERE id=? AND version_hash=? AND ordinal=? AND body=?
                AND EXISTS (SELECT 1 FROM document WHERE id=? AND current_hash=note.version_hash)""",
                text, expected.id, expected.version, expected.ordinal, expected.text, documentId) == 1) { "NOTE_CHANGED_REFRESH" }
            expected.copy(text = text)
        }
    }

    internal fun deleteNote(documentId: String, expected: Note) {
        require(!expected.stale) { "NOTE_CHANGED_REFRESH" }
        storage.write { db ->
            require(db.execute("""DELETE FROM note WHERE id=? AND version_hash=? AND ordinal=? AND body=?
                AND EXISTS (SELECT 1 FROM document WHERE id=? AND current_hash=note.version_hash)""",
                expected.id, expected.version, expected.ordinal, expected.text, documentId) == 1) { "NOTE_CHANGED_REFRESH" }
        }
    }

    fun savePosition(documentId: String, version: String, ordinal: Int) = storage.write { db ->
        require(db.execute("""INSERT INTO reading_state(document_id,version_hash,ordinal) SELECT ?,?,?
            FROM document d JOIN content_block b ON b.version_hash=d.current_hash
            WHERE d.id=? AND d.current_hash=? AND b.ordinal=?
            ON CONFLICT(document_id) DO UPDATE SET version_hash=excluded.version_hash,ordinal=excluded.ordinal""",
            documentId, version, ordinal, documentId, version, ordinal) == 1) { "STALE_OR_MISSING_ANCHOR" }
    }

    fun position(documentId: String): Position? = storage.read { db ->
        db.rows("""SELECT r.version_hash,r.ordinal,r.version_hash <> d.current_hash FROM reading_state r
            JOIN document d ON d.id=r.document_id WHERE d.id=?""", documentId) {
            Position(getString(1), getInt(2), getBoolean(3))
        }.singleOrNull()
    }

    private companion object {
        const val MAX_FILE_BYTES = 20 * 1024 * 1024
        const val ATTEMPTS = 3
        const val LEASE_MS = 120_000L
        const val DOCUMENT_SELECT = "SELECT d.id,d.title,d.current_hash,v.status,v.degradation FROM document d JOIN version v ON v.hash=d.current_hash"
    }
}

private fun document(row: java.sql.ResultSet) = Document(row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getString(5))
private fun block(row: java.sql.ResultSet) = Block(row.getInt(1), row.getObject(2) as? Int, row.getString(3), row.getString(4))

private fun tokenize(text: String): String = buildString {
    text.codePoints().forEach { code ->
        if (Character.UnicodeScript.of(code) == Character.UnicodeScript.HAN) append(' ').appendCodePoint(code).append(' ')
        else appendCodePoint(code)
    }
}
