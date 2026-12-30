package reader.androidapp

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.util.Locale

internal data class PdfTextHit(val pageIndex: Int, val snippet: String)

internal class PdfTextIndex(context: Context) : SQLiteOpenHelper(
    context,
    File(context.noBackupFilesDir, "pdf-text-index.db").absolutePath,
    null,
    1,
) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE pdf_versions (pdf_id TEXT PRIMARY KEY, sha256 TEXT NOT NULL, page_count INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE pdf_pages (pdf_id TEXT NOT NULL REFERENCES pdf_versions(pdf_id) ON DELETE CASCADE, page_index INTEGER NOT NULL, text TEXT NOT NULL, PRIMARY KEY (pdf_id, page_index))")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Unsupported PDF text index schema: $oldVersion -> $newVersion")
    }

    fun replace(
        pdfId: String,
        sha256: String,
        pageCount: Int,
        pages: Sequence<String>,
        isCancelled: () -> Boolean = { false },
    ): Boolean {
        validateId(pdfId)
        val version = validateSha256(sha256)
        require(pageCount in 1..PdfPagePreview.MAX_PAGES) { "Invalid PDF page count" }
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("pdf_versions", "pdf_id = ?", arrayOf(pdfId))
            db.insertOrThrow("pdf_versions", null, ContentValues().apply {
                put("pdf_id", pdfId)
                put("sha256", version)
                put("page_count", pageCount)
            })
            val iterator = pages.iterator()
            for (pageIndex in 0 until pageCount) {
                if (isCancelled()) return false
                require(iterator.hasNext()) { "Incomplete PDF page text" }
                val text = iterator.next()
                require(text.length <= MAX_PAGE_TEXT_CHARS) { "PDF page text exceeds limit" }
                db.insertOrThrow("pdf_pages", null, ContentValues().apply {
                    put("pdf_id", pdfId)
                    put("page_index", pageIndex)
                    put("text", text)
                })
            }
            if (isCancelled()) return false
            require(!iterator.hasNext()) { "Excess PDF page text" }
            if (isCancelled()) return false
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    fun search(pdfId: String, sha256: String, query: String, limit: Int = MAX_HITS): List<PdfTextHit> {
        validateId(pdfId)
        val version = validateSha256(sha256)
        require(query.length in 1..MAX_QUERY_CHARS && query.isNotBlank() && query.none { Character.isISOControl(it) }) {
            "Invalid PDF search query"
        }
        require(limit in 1..MAX_HITS) { "Invalid PDF search limit" }
        return readableDatabase.rawQuery(
            "SELECT p.page_index, p.text FROM pdf_pages p JOIN pdf_versions v ON v.pdf_id = p.pdf_id " +
                "WHERE p.pdf_id = ? AND v.sha256 = ? AND instr(p.text, ?) > 0 ORDER BY p.page_index LIMIT ?",
            arrayOf(pdfId, version, query, limit.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val text = cursor.getString(1)
                    val start = text.indexOf(query)
                    if (start < 0) continue
                    val from = (start - SNIPPET_CONTEXT_CHARS).coerceAtLeast(0)
                    val to = (start + query.length + SNIPPET_CONTEXT_CHARS).coerceAtMost(text.length)
                    val snippet = text.substring(from, to).map { character ->
                        if (Character.isISOControl(character) || Character.isWhitespace(character)) ' ' else character
                    }.joinToString("")
                    add(PdfTextHit(cursor.getInt(0), snippet))
                }
            }
        }
    }

    fun delete(pdfId: String) {
        validateId(pdfId)
        writableDatabase.delete("pdf_versions", "pdf_id = ?", arrayOf(pdfId))
    }

    private fun validateId(pdfId: String) {
        require(PDF_ID.matches(pdfId)) { "Invalid private PDF ID" }
    }

    private fun validateSha256(sha256: String): String {
        require(SHA256.matches(sha256)) { "Invalid PDF SHA-256" }
        return sha256.lowercase(Locale.ROOT)
    }

    companion object {
        internal const val MAX_PAGE_TEXT_CHARS = 32_768
        internal const val MAX_QUERY_CHARS = 128
        internal const val MAX_HITS = 50
        internal const val SNIPPET_CONTEXT_CHARS = 48
        private val PDF_ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private val SHA256 = Regex("[0-9a-fA-F]{64}")
    }
}
