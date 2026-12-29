package reader.windows.local

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException

internal class PersistedVectorIndex(
    private val path: Path,
    private val modelId: String,
    private val dimension: Int,
    private val queryEmbedding: (String) -> DoubleArray,
    private val maxEntries: Int = 1024
) : VectorCandidates {
    init {
        require(modelId.isNotBlank() && modelId.length <= 128) { "INVALID_VECTOR_MODEL" }
        LocalVectorIndex(dimension, queryEmbedding, maxEntries)
        Files.createDirectories(path.toAbsolutePath().parent)
        write { database ->
            val tables = database.rows(
                "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"
            ) { getString(1) }.toSet()
            if (tables.isEmpty()) {
                database.execute("CREATE TABLE vector_manifest (schema_version INTEGER NOT NULL, model_id TEXT NOT NULL, dimension INTEGER NOT NULL)")
                database.execute("CREATE TABLE vector_entry (document_id TEXT NOT NULL, version TEXT NOT NULL, ordinal INTEGER NOT NULL, embedding BLOB NOT NULL, PRIMARY KEY(document_id,version,ordinal))")
                database.execute("INSERT INTO vector_manifest(schema_version,model_id,dimension) VALUES(1,?,?)", modelId, dimension)
            } else {
                check(tables == setOf("vector_manifest", "vector_entry")) { "WRONG_VECTOR_DATABASE" }
                val manifests = database.rows("SELECT schema_version,model_id,dimension FROM vector_manifest") {
                    Triple(getInt(1), getString(2), getInt(3))
                }
                check(manifests.size == 1 && manifests.single().first == 1) { "VECTOR_INDEX_CORRUPT" }
                check(manifests.single().second == modelId && manifests.single().third == dimension) {
                    "VECTOR_MODEL_MISMATCH"
                }
            }
        }
        load()
    }

    fun put(anchor: RetrievalAnchor, embedding: DoubleArray) {
        val encoded = encode(anchor, embedding)
        write { database ->
            val present = database.rows(
                "SELECT 1 FROM vector_entry WHERE document_id=? AND version=? AND ordinal=?",
                anchor.documentId, anchor.version, anchor.ordinal
            ) { getInt(1) }.isNotEmpty()
            val count = database.rows("SELECT COUNT(*) FROM vector_entry") { getInt(1) }.single()
            check(count in 0..maxEntries) { "VECTOR_INDEX_CORRUPT" }
            require(present || count < maxEntries) { "VECTOR_CAPACITY_EXCEEDED" }
            database.execute(
                "INSERT INTO vector_entry(document_id,version,ordinal,embedding) VALUES(?,?,?,?) " +
                    "ON CONFLICT(document_id,version,ordinal) DO UPDATE SET embedding=excluded.embedding",
                anchor.documentId, anchor.version, anchor.ordinal, encoded
            )
        }
    }

    fun remove(anchor: RetrievalAnchor): Boolean = write { database ->
        database.execute("DELETE FROM vector_entry WHERE document_id=? AND version=? AND ordinal=?",
            anchor.documentId, anchor.version, anchor.ordinal) != 0
    }

    fun rebuild(entries: List<Pair<RetrievalAnchor, DoubleArray>>) {
        require(entries.size <= maxEntries) { "VECTOR_CAPACITY_EXCEEDED" }
        val prepared = entries.map { (anchor, embedding) -> anchor to encode(anchor, embedding) }
        require(prepared.map { it.first }.toSet().size == prepared.size) { "DUPLICATE_VECTOR_ANCHOR" }
        write { database ->
            database.execute("DELETE FROM vector_entry")
            prepared.forEach { (anchor, encoded) ->
                database.execute("INSERT INTO vector_entry(document_id,version,ordinal,embedding) VALUES(?,?,?,?)",
                    anchor.documentId, anchor.version, anchor.ordinal, encoded)
            }
        }
    }

    override fun search(query: String, documentId: String?, limit: Int): List<RetrievalAnchor> =
        load().search(query, documentId, limit)

    private fun encode(anchor: RetrievalAnchor, embedding: DoubleArray): ByteArray {
        LocalVectorIndex(dimension, queryEmbedding, 1).put(anchor, embedding)
        return ByteBuffer.allocate(dimension * java.lang.Double.BYTES).apply {
            embedding.forEach { putDouble(it) }
        }.array()
    }

    private fun load(): LocalVectorIndex {
        val index = LocalVectorIndex(dimension, queryEmbedding, maxEntries)
        connection { database ->
            val rows = database.rows(
                "SELECT document_id,version,ordinal,length(embedding)," +
                    "CASE WHEN length(embedding)=? THEN embedding END FROM vector_entry LIMIT ?",
                dimension * java.lang.Double.BYTES, maxEntries + 1
            ) {
                Triple(RetrievalAnchor(getString(1), getString(2), getInt(3)), getInt(4), getBytes(5))
            }
            check(rows.size <= maxEntries) { "VECTOR_INDEX_CORRUPT" }
            rows.forEach { (anchor, length, bytes) ->
                check(length == dimension * java.lang.Double.BYTES && bytes != null) { "VECTOR_INDEX_CORRUPT" }
                val buffer = ByteBuffer.wrap(bytes)
                val embedding = DoubleArray(dimension) { buffer.double }
                try {
                    index.put(anchor, embedding)
                } catch (invalid: IllegalArgumentException) {
                    throw IllegalStateException("VECTOR_INDEX_CORRUPT", invalid)
                }
            }
        }
        return index
    }

    private fun <T> connection(block: (Connection) -> T): T = try {
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { database ->
            database.createStatement().use { it.execute("PRAGMA busy_timeout = 5000") }
            block(database)
        }
    } catch (corrupt: SQLException) {
        throw IllegalStateException("VECTOR_INDEX_CORRUPT", corrupt)
    }

    private fun <T> write(block: (Connection) -> T): T = connection { database ->
        database.execute("BEGIN IMMEDIATE")
        try {
            val result = block(database)
            database.execute("COMMIT")
            result
        } catch (failure: Throwable) {
            runCatching { database.execute("ROLLBACK") }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }
}
