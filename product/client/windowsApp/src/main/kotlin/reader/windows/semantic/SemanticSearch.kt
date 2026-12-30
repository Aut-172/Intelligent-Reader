package reader.windows.semantic

import reader.windows.local.Block
import reader.windows.local.LocalLibrary
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager

data class SemanticResult(
    val documentId: String,
    val title: String,
    val version: String,
    val block: Block,
    val score: Double
)

class SemanticSearch private constructor(
    private val library: LocalLibrary,
    private val indexDb: Path,
    private val model: E5Embedding
) : AutoCloseable {
    private data class Anchor(val documentId: String, val version: String, val ordinal: Int)
    private data class Passage(val anchor: Anchor, val heading: String?, val text: String)

    fun indexCurrent(documentId: String? = null): Int {
        require(documentId == null || documentId.isNotBlank()) { "INVALID_SEMANTIC_SEARCH" }
        val documents = library.documents()
        val versions = documents.associate { it.id to it.version }
        val current = documents.filter { documentId == null || it.id == documentId }.flatMap { document ->
            library.blocks(document.id).map { block ->
                Passage(Anchor(document.id, document.version, block.ordinal), block.heading, block.text)
            }
        }
        require(current.size <= MAX_BLOCKS) { "SEMANTIC_INDEX_LIMIT" }
        val wanted = current.mapTo(mutableSetOf()) { it.anchor }
        return connection { database ->
            val indexed = entries(database).mapTo(mutableSetOf()) { it.first }
            val expired = indexed.filter { anchor ->
                versions[anchor.documentId] != anchor.version ||
                    ((documentId == null || anchor.documentId == documentId) && anchor !in wanted)
            }
            val missing = current.filter { it.anchor !in indexed }
            require(indexed.size - expired.size + missing.size <= MAX_BLOCKS) { "SEMANTIC_INDEX_LIMIT" }
            database.prepareStatement("DELETE FROM embedding WHERE document_id=? AND version=? AND ordinal=?").use { statement ->
                expired.forEach { anchor ->
                    statement.setString(1, anchor.documentId)
                    statement.setString(2, anchor.version)
                    statement.setInt(3, anchor.ordinal)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
            missing.forEach { passage ->
                val text = listOfNotNull(passage.heading, passage.text).joinToString("\n").take(16_000)
                val vector = model.passage(text)
                database.prepareStatement(
                    "INSERT OR REPLACE INTO embedding(document_id,version,ordinal,vector) VALUES(?,?,?,?)"
                ).use { statement ->
                    statement.setString(1, passage.anchor.documentId)
                    statement.setString(2, passage.anchor.version)
                    statement.setInt(3, passage.anchor.ordinal)
                    statement.setBytes(4, encode(vector))
                    statement.executeUpdate()
                }
            }
            missing.size
        }
    }

    fun search(query: String, documentId: String? = null, limit: Int = 20): List<SemanticResult> {
        require(query.isNotBlank() && query.length <= 256 && limit in 1..100 &&
            (documentId == null || documentId.isNotBlank())) { "INVALID_SEMANTIC_SEARCH" }
        val queryVector = model.query(query)
        val titles = library.documents().associateBy { it.id }
        val candidates = connection { database -> entries(database) }
        return candidates.asSequence()
            .filter { documentId == null || it.first.documentId == documentId }
            .map { (anchor, vector) -> anchor to vector.indices.sumOf { vector[it].toDouble() * queryVector[it] } }
            .sortedWith(compareByDescending<Pair<Anchor, Double>> { it.second }
                .thenBy { it.first.documentId }.thenBy { it.first.ordinal })
            .mapNotNull { (anchor, score) ->
                val document = titles[anchor.documentId]?.takeIf { it.version == anchor.version } ?: return@mapNotNull null
                val block = library.currentBlock(anchor.documentId, anchor.version, anchor.ordinal) ?: return@mapNotNull null
                SemanticResult(anchor.documentId, document.title, anchor.version, block, score)
            }.take(limit).toList()
    }

    override fun close() = model.close()

    private fun entries(database: Connection): List<Pair<Anchor, FloatArray>> =
        database.createStatement().use { statement ->
            statement.executeQuery("SELECT document_id,version,ordinal,vector FROM embedding").use { rows ->
                buildList {
                    while (rows.next()) {
                        val bytes = rows.getBytes(4)
                        check(bytes.size == E5Embedding.DIMENSION * Float.SIZE_BYTES) { "SEMANTIC_INDEX_CORRUPT" }
                        val buffer = ByteBuffer.wrap(bytes)
                        add(Anchor(rows.getString(1), rows.getString(2), rows.getInt(3)) to
                            FloatArray(E5Embedding.DIMENSION) { buffer.float })
                        check(size <= MAX_BLOCKS) { "SEMANTIC_INDEX_LIMIT" }
                    }
                }
            }
        }

    private fun <T> connection(action: (Connection) -> T): T = openConnection().use(action)

    private fun openConnection(): Connection = DriverManager.getConnection("jdbc:sqlite:${indexDb.toAbsolutePath()}").also {
        it.createStatement().use { statement -> statement.execute("PRAGMA busy_timeout=5000") }
    }

    companion object {
        private const val MAX_BLOCKS = 10_000

        fun open(libraryDb: Path, modelDir: Path, indexDb: Path): SemanticSearch {
            require(Files.isRegularFile(libraryDb)) { "LIBRARY_NOT_FOUND" }
            require(libraryDb.toAbsolutePath().normalize() != indexDb.toAbsolutePath().normalize()) { "INDEX_MUST_BE_SEPARATE" }
            Files.createDirectories(indexDb.toAbsolutePath().parent)
            val model = E5Embedding(modelDir)
            try {
                val service = SemanticSearch(LocalLibrary(libraryDb), indexDb, model)
                service.openConnection().use { database ->
                    database.createStatement().use { statement ->
                        statement.execute("CREATE TABLE IF NOT EXISTS manifest (model_id TEXT NOT NULL)")
                        statement.execute("CREATE TABLE IF NOT EXISTS embedding (document_id TEXT NOT NULL, version TEXT NOT NULL, ordinal INTEGER NOT NULL, vector BLOB NOT NULL, PRIMARY KEY(document_id,version,ordinal))")
                    }
                    val models = database.createStatement().use { statement ->
                        statement.executeQuery("SELECT model_id FROM manifest").use { rows ->
                            buildList { while (rows.next()) add(rows.getString(1)) }
                        }
                    }
                    if (models.isEmpty()) database.prepareStatement("INSERT INTO manifest(model_id) VALUES(?)").use {
                        it.setString(1, E5Embedding.MODEL_ID)
                        it.executeUpdate()
                    } else check(models == listOf(E5Embedding.MODEL_ID)) { "SEMANTIC_MODEL_MISMATCH" }
                }
                return service
            } catch (failure: Throwable) {
                model.close()
                throw failure
            }
        }

        private fun encode(vector: FloatArray): ByteArray = ByteBuffer.allocate(vector.size * Float.SIZE_BYTES).apply {
            vector.forEach { putFloat(it) }
        }.array()
    }
}
