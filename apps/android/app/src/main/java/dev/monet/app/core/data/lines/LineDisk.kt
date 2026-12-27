package dev.monet.app.core.data.lines

import dev.monet.app.feature.detail.UnderlineStyle
import java.io.File

/** What the Lens shows for a line. */
data class LineValue(
    val translation: String,
    val hint: UnderlineStyle?,
    val storedAt: Long,
    /** The word-by-word breakdown, still packed; null when the server sent no words. */
    val details: PackedDetails? = null,
)

/** A stored line and when it was last used. */
class StoredLine(val value: LineValue, val usedAt: Long)

/**
 * The disk tier of [LineIndex]: one SQLite table, limited by rows and by size, the least recently
 * used dropped in batches. It is only a cache: a database that cannot be read is deleted and started
 * again, and if even that fails every call does nothing.
 *
 * Not thread-safe: [LineIndex] calls it from one thread at a time.
 */
class LineDisk(
    private val file: File,
    private val open: (File) -> SqlDb = ::AndroidSqlDb,
    private val maxRows: Int = MAX_ROWS,
    private val maxBytes: Long = MAX_BYTES,
    private val onError: (Exception) -> Unit = {},
) {
    private var db: SqlDb? = null

    /** Running totals, so a write does not have to count the table. */
    var rows = 0
        private set
    var bytes = 0L
        private set

    fun read(keys: Collection<LineKey>): Map<LineKey, StoredLine> = use(emptyMap()) { db ->
        val found = HashMap<LineKey, StoredLine>()
        keys.chunked(MAX_VARIABLES).forEach { chunk ->
            db.query(
                "SELECT k, translation, hint, stored_at, used_at, details FROM lines WHERE k IN (${marks(chunk.size)})",
                chunk.map { it.hex },
            ).forEach { row ->
                val hint = UnderlineStyle.entries.firstOrNull { it.name == row[2] }
                val value = LineValue(row[1]!!, hint, row[3]!!.toLong(), row[5]?.let(::PackedDetails))
                found[LineKey(row[0]!!)] = StoredLine(value, row[4]!!.toLong())
            }
        }
        found
    }

    /** Stores [values] and marks them and [touched] as used at [now], in one transaction. */
    fun write(values: Map<LineKey, LineValue>, touched: Collection<LineKey>, now: Long) = use(Unit) { db ->
        db.transaction {
            values.keys.chunked(MAX_VARIABLES).forEach { chunk ->
                db.query("SELECT bytes FROM lines WHERE k IN (${marks(chunk.size)})", chunk.map { it.hex }).forEach {
                    rows--
                    bytes -= it[0]!!.toLong()
                }
            }
            values.forEach { (key, value) ->
                val size = sizeOf(value)
                db.execute(
                    "INSERT OR REPLACE INTO lines (k, translation, hint, stored_at, used_at, bytes, details) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    listOf(key.hex, value.translation, value.hint?.name, value.storedAt, now, size, value.details?.encoded),
                )
                rows++
                bytes += size
            }
            touched.chunked(MAX_VARIABLES).forEach { chunk ->
                db.execute("UPDATE lines SET used_at = ? WHERE k IN (${marks(chunk.size)})", listOf<Any?>(now) + chunk.map { it.hex })
            }
        }
        if (rows > maxRows || bytes > maxBytes) evict(db)
    }

    fun clear() = use(Unit) { db ->
        db.execute("DELETE FROM lines")
        rows = 0
        bytes = 0
    }

    fun close() {
        runCatching { db?.close() }
        db = null
    }

    /** Down to 90% of both limits, so the next writes do not evict again. */
    private fun evict(db: SqlDb) {
        val rowTarget = maxRows - maxRows / 10
        val byteTarget = maxBytes - maxBytes / 10
        db.transaction {
            while (rows > rowTarget || bytes > byteTarget) {
                val oldest = db.query("SELECT k, bytes FROM lines ORDER BY used_at LIMIT $MAX_VARIABLES")
                if (oldest.isEmpty()) break
                val doomed = ArrayList<String>()
                for (row in oldest) {
                    if (rows <= rowTarget && bytes <= byteTarget) break
                    doomed.add(row[0]!!)
                    rows--
                    bytes -= row[1]!!.toLong()
                }
                db.execute("DELETE FROM lines WHERE k IN (${marks(doomed.size)})", doomed)
            }
        }
    }

    private fun <T> use(fallback: T, block: (SqlDb) -> T): T {
        val current = db ?: openOrReset() ?: return fallback
        return try {
            block(current)
        } catch (e: Exception) {
            onError(e)
            delete()
            fallback
        }
    }

    private fun openOrReset(): SqlDb? {
        repeat(2) {
            try {
                file.parentFile?.mkdirs()
                val opened = open(file)
                db = opened
                // A cache from an older version has other columns: it is dropped, not converted.
                if (opened.query("PRAGMA user_version").single()[0] != SCHEMA) {
                    opened.execute("DROP TABLE IF EXISTS lines")
                    opened.execute("PRAGMA user_version = $SCHEMA")
                }
                opened.execute(
                    "CREATE TABLE IF NOT EXISTS lines (k TEXT PRIMARY KEY NOT NULL, translation TEXT NOT NULL, " +
                        "hint TEXT, stored_at INTEGER NOT NULL, used_at INTEGER NOT NULL, bytes INTEGER NOT NULL, details TEXT) WITHOUT ROWID",
                )
                opened.execute("CREATE INDEX IF NOT EXISTS lines_used ON lines (used_at, bytes)")
                val totals = opened.query("SELECT COUNT(*), TOTAL(bytes) FROM lines").single()
                rows = totals[0]!!.toInt()
                bytes = totals[1]!!.toDouble().toLong()
                return opened
            } catch (e: Exception) {
                onError(e)
                delete()
            }
        }
        return null
    }

    private fun delete() {
        close()
        listOf("", "-journal", "-wal", "-shm").forEach { File(file.path + it).delete() }
        rows = 0
        bytes = 0
    }

    private fun marks(count: Int) = List(count) { "?" }.joinToString(",")

    companion object {
        const val MAX_ROWS = 20_000
        const val MAX_BYTES = 10L * 1024 * 1024
        private const val SCHEMA = "1"

        /** SQLite's default limit on `?` is 999. */
        private const val MAX_VARIABLES = 500

        /** The key twice (table and index), the numbers and the page overhead. */
        private const val ROW_OVERHEAD = 150

        fun sizeOf(value: LineValue): Long =
            value.translation.toByteArray().size + (value.details?.encoded?.toByteArray()?.size ?: 0) + ROW_OVERHEAD.toLong()
    }
}
