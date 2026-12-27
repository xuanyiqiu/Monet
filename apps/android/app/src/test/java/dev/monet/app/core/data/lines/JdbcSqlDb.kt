package dev.monet.app.core.data.lines

import java.io.File
import java.sql.DriverManager
import java.sql.PreparedStatement

/** [SqlDb] on a real SQLite for JVM tests, recording what was asked of it. */
class JdbcSqlDb(file: File, private val log: MutableList<String>? = null) : SqlDb {
    private val connection = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")

    override fun execute(sql: String, args: List<Any?>) {
        log?.add(sql)
        prepare(sql, args).use { it.execute() }
    }

    override fun query(sql: String, args: List<String>): List<List<String?>> {
        log?.add(sql)
        return prepare(sql, args).use { statement ->
            statement.executeQuery().use { rows ->
                val columns = rows.metaData.columnCount
                buildList { while (rows.next()) add(List(columns) { rows.getString(it + 1) }) }
            }
        }
    }

    override fun transaction(block: () -> Unit) {
        connection.autoCommit = false
        try {
            block()
            connection.commit()
        } catch (e: Exception) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = true
        }
    }

    override fun close() = connection.close()

    private fun prepare(sql: String, args: List<Any?>): PreparedStatement {
        val statement = connection.prepareStatement(sql)
        try {
            args.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
        } catch (e: Exception) {
            statement.close()
            throw e
        }
        return statement
    }
}
