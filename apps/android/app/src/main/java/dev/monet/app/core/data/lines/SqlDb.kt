package dev.monet.app.core.data.lines

import android.database.sqlite.SQLiteDatabase
import java.io.File

/** The few SQLite calls [LineDisk] makes, so its SQL also runs in JVM tests. */
interface SqlDb {
    fun execute(sql: String, args: List<Any?> = emptyList())

    /** Every row, every column read as text. */
    fun query(sql: String, args: List<String> = emptyList()): List<List<String?>>

    fun transaction(block: () -> Unit)

    fun close()
}

/** [SqlDb] on the framework's SQLite. */
class AndroidSqlDb(file: File) : SqlDb {
    private val db = SQLiteDatabase.openOrCreateDatabase(file, null)

    override fun execute(sql: String, args: List<Any?>) = db.execSQL(sql, args.toTypedArray())

    override fun query(sql: String, args: List<String>): List<List<String?>> =
        db.rawQuery(sql, args.toTypedArray()).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(List(cursor.columnCount) { cursor.getString(it) })
            }
        }

    override fun transaction(block: () -> Unit) {
        db.beginTransaction()
        try {
            block()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun close() = db.close()
}
