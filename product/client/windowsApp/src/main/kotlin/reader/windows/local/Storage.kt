package reader.windows.local

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet

internal class Storage(private val path: Path) {
    init {
        Files.createDirectories(path.toAbsolutePath().parent)
        write { db ->
            val current = db.rows("PRAGMA user_version") { getInt(1) }.single()
            when (current) {
                0 -> {
                    db.createStatement().use { statement -> schema.forEach(statement::execute) }
                    db.execute("PRAGMA user_version = 1")
                }
                1 -> Unit
                else -> error("Unsupported local database version: $current")
            }
        }
    }

    fun <T> read(block: (Connection) -> T): T = DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { db ->
        db.createStatement().use { statement ->
            statement.execute("PRAGMA busy_timeout = 5000")
            statement.execute("PRAGMA foreign_keys = ON")
        }
        block(db)
    }

    fun <T> write(block: (Connection) -> T): T = read { db ->
        db.execute("BEGIN IMMEDIATE")
        try {
            val result = block(db)
            db.execute("COMMIT")
            result
        } catch (failure: Throwable) {
            runCatching { db.execute("ROLLBACK") }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    private companion object {
        val schema = listOf(
            """CREATE TABLE document (
                id TEXT PRIMARY KEY, title TEXT NOT NULL,
                current_hash TEXT NOT NULL,
                FOREIGN KEY (id, current_hash) REFERENCES version(document_id, hash) DEFERRABLE INITIALLY DEFERRED
            )""",
            """CREATE TABLE version (
                document_id TEXT NOT NULL REFERENCES document(id), hash TEXT NOT NULL UNIQUE,
                format TEXT NOT NULL, content BLOB NOT NULL, status TEXT NOT NULL DEFAULT 'QUEUED',
                degradation TEXT, PRIMARY KEY (document_id, hash)
            )""",
            """CREATE TABLE task (
                id TEXT PRIMARY KEY, version_hash TEXT NOT NULL UNIQUE REFERENCES version(hash),
                status TEXT NOT NULL DEFAULT 'QUEUED', attempts INTEGER NOT NULL DEFAULT 0,
                lease_until INTEGER, owner TEXT, failure TEXT
            )""",
            """CREATE TABLE content_block (
                id INTEGER PRIMARY KEY, version_hash TEXT NOT NULL REFERENCES version(hash),
                ordinal INTEGER NOT NULL, page INTEGER, heading TEXT, body TEXT NOT NULL,
                UNIQUE (version_hash, ordinal)
            )""",
            "CREATE VIRTUAL TABLE fulltext USING fts5(tokens, tokenize='unicode61')",
            """CREATE TABLE note (
                id TEXT PRIMARY KEY, version_hash TEXT NOT NULL, ordinal INTEGER NOT NULL, body TEXT NOT NULL,
                FOREIGN KEY (version_hash, ordinal) REFERENCES content_block(version_hash, ordinal)
            )""",
            """CREATE TABLE reading_state (
                document_id TEXT PRIMARY KEY, version_hash TEXT NOT NULL, ordinal INTEGER NOT NULL,
                FOREIGN KEY (document_id, version_hash) REFERENCES version(document_id, hash),
                FOREIGN KEY (version_hash, ordinal) REFERENCES content_block(version_hash, ordinal)
            )"""
        )
    }
}

internal fun Connection.execute(sql: String, vararg arguments: Any?): Int =
    prepareStatement(sql).use { statement -> statement.bind(arguments); statement.executeUpdate() }

internal fun <T> Connection.rows(sql: String, vararg arguments: Any?, map: ResultSet.() -> T): List<T> =
    prepareStatement(sql).use { statement ->
        statement.bind(arguments)
        statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.map()) } }
    }

private fun PreparedStatement.bind(arguments: Array<out Any?>) {
    arguments.forEachIndexed { index, value -> setObject(index + 1, value) }
}
