package dev.monet.app.core.data.lines

import dev.monet.app.core.network.FakeMonetApi
import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.LineAnnotation
import dev.monet.app.core.network.SourceLang
import dev.monet.app.feature.detail.UnderlineStyle
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class LineIndexTest {
    @get:Rule val tmp = TemporaryFolder()

    private var now = 10_000_000_000L
    private val sql = mutableListOf<String>()
    private val disks = mutableListOf<LineDisk>()
    private val file by lazy { File(tmp.root, "lines/index.db") }

    @After fun close() = disks.forEach { it.close() }

    private fun disk(maxRows: Int = LineDisk.MAX_ROWS, maxBytes: Long = LineDisk.MAX_BYTES) =
        LineDisk(file, { JdbcSqlDb(it, sql) }, maxRows, maxBytes).also { disks += it }

    private fun TestScope.index(disk: LineDisk = disk(), maxMemoryBytes: Long = LineIndex.MAX_MEMORY_BYTES) =
        LineIndex(disk, backgroundScope, StandardTestDispatcher(testScheduler), { now }, maxMemoryBytes)

    private fun key(i: Int) = lineKey("line $i", Lang.EN, SourceLang.AUTO)

    private fun value(text: String = "translation", hint: UnderlineStyle? = null) = LineValue(text, hint, now)

    private fun selects() = sql.count { it.startsWith("SELECT k, translation") }

    @Test
    fun `memory is limited by size, dropping the least recently used but never a pinned line`() = runTest {
        val entry = LineIndex.sizeOf(value())
        val index = index(maxMemoryBytes = entry * 3)
        index.put(key(0), value())
        index.pin(setOf(key(0)))
        index.put(key(1), value())
        index.put(key(2), value())
        assertNotNull(index.peek(key(1))) // now the most recently used
        index.put(key(3), value())

        assertNotNull(index.peek(key(0)))
        assertNotNull(index.peek(key(1)))
        assertNull(index.peek(key(2)))
        assertNotNull(index.peek(key(3)))
        assertEquals(entry * 3, index.memoryBytes)

        // A long translation takes more than the unpinned lines' share, so only the pinned one is left.
        index.put(key(4), value("x".repeat(1_000)))
        assertNotNull(index.peek(key(0)))
        assertNull(index.peek(key(4)))
        assertEquals(entry, index.memoryBytes)
    }

    @Test
    fun `pinned lines stay even when they are over the budget`() = runTest {
        val index = index(maxMemoryBytes = 1)
        index.pin(setOf(key(0), key(1)))
        index.put(key(0), value())
        index.put(key(1), value())
        index.put(key(2), value())
        assertEquals(2, index.memoryCount)
    }

    @Test
    fun `a reopened database has the lines, their hints and their age`() = runTest {
        val first = index()
        first.put(key(1), value("uno", UnderlineStyle.SEAL_WAVY))
        first.put(key(2), value("dos"))
        first.flush()
        disks.forEach { it.close() }

        val again = index()
        again.load(listOf(key(1), key(2), key(3)))
        assertEquals(value("uno", UnderlineStyle.SEAL_WAVY), again.peek(key(1)))
        assertEquals(value("dos"), again.peek(key(2)))
        assertNull(again.peek(key(3)))
        now += LineIndex.FRESH_FOR_MS
        assertTrue(again.isFresh(again.peek(key(2))!!))
        now += 1
        assertTrue(!again.isFresh(again.peek(key(2))!!))
    }

    @Test
    fun `a whole screen is one query and asking again is none`() = runTest {
        val first = index()
        repeat(20) { first.put(key(it), value()) }
        first.flush()

        val index = index()
        val screen = List(40) { key(it) }
        sql.clear()
        index.load(screen)
        assertEquals(1, selects())
        index.load(screen)
        assertEquals(1, selects())
    }

    @Test
    fun `writes are grouped and blank translations are not stored`() = runTest {
        val disk = disk()
        val index = index(disk)
        repeat(30) { index.put(key(it), value()) }
        index.put(key(99), value("  "))
        runCurrent()
        assertEquals(0, sql.count { it.startsWith("INSERT") })
        assertNull(index.peek(key(99)))

        advanceTimeBy(LineIndex.WRITE_DELAY_MS + 1)
        runCurrent()
        assertEquals(30, disk.rows)
    }

    @Test
    fun `a line waiting to be written is found after memory dropped it`() = runTest {
        val index = index(maxMemoryBytes = 1)
        index.put(key(1), value("uno"))
        assertNull(index.peek(key(1)))
        index.pin(setOf(key(1)))
        index.load(listOf(key(1)))
        assertEquals("uno", index.peek(key(1))?.translation)
    }

    @Test
    fun `rows over the limit are dropped least recently used, in a batch`() = runTest {
        val disk = disk(maxRows = 100)
        val index = index(disk)
        repeat(100) {
            index.put(key(it), value())
            now += 1
            index.flush()
        }
        // Using the oldest one saves it; the next write records that.
        now += LineIndex.TOUCH_AFTER_MS
        val reader = index(disk)
        reader.load(listOf(key(0)))
        reader.flush()
        sql.clear()

        now += 1
        index.put(key(100), value())
        index.flush()

        assertEquals(90, disk.rows)
        val kept = disk.read(List(101) { key(it) }).keys
        assertTrue(key(0) in kept && key(100) in kept)
        assertTrue((1..11).none { key(it) in kept })
        sql.clear()
        index.put(key(101), value())
        index.flush()
        assertEquals(0, sql.count { it.startsWith("DELETE") })
    }

    @Test
    fun `size over the limit is evicted and totals survive overwrites and reopening`() = runTest {
        val each = LineDisk.sizeOf(value("x".repeat(100)))
        val disk = disk(maxBytes = each * 20)
        val index = index(disk)
        repeat(3) {
            index.put(key(0), value("x".repeat(100)))
            index.flush()
        }
        assertEquals(1, disk.rows)
        assertEquals(each, disk.bytes)

        for (i in 1..20) {
            now += 1
            index.put(key(i), value("x".repeat(100)))
            index.flush()
        }
        assertEquals(18, disk.rows)
        assertEquals(each * 18, disk.bytes)
        disk.close()

        val again = disk(maxBytes = each * 20)
        again.read(listOf(key(20)))
        assertEquals(18, again.rows)
        assertEquals(each * 18, again.bytes)
    }

    @Test
    fun `a file that is not a database is deleted and started again`() = runTest {
        file.parentFile!!.mkdirs()
        file.writeText("definitely not sqlite ".repeat(100))
        val index = index()
        index.load(listOf(key(1)))
        index.put(key(1), value("uno"))
        index.flush()
        assertEquals("uno", disk().read(listOf(key(1)))[key(1)]?.value?.translation)
    }

    @Test
    fun `a database damaged while open never throws and works again`() = runTest {
        val disk = disk()
        val index = index(disk)
        repeat(500) { index.put(key(it), value("x".repeat(200))) }
        index.flush()
        disk.close()
        RandomAccessFile(file, "rw").use {
            it.seek(4_096)
            it.write(ByteArray((it.length() - 4_096).toInt()) { 0x5A })
        }

        val again = index()
        again.load(List(500) { key(it) })
        again.put(key(1), value("uno"))
        again.flush()
        assertEquals("uno", disk().read(listOf(key(1)))[key(1)]?.value?.translation)
    }

    @Test
    fun `with no usable disk the memory tier still works`() = runTest {
        val index = index(LineDisk(file, { error("no sqlite here") }))
        index.load(listOf(key(1)))
        index.put(key(1), value("uno"))
        index.flush()
        assertEquals("uno", index.peek(key(1))?.translation)
    }

    private fun details(gloss: String? = null): PackedDetails {
        val sample = FakeMonetApi.Samples.chengyu
        val tokens = sample.tokens.map { it.copy(gloss = gloss) }
        return PackedDetails.of(
            LineAnnotation("0", sample.text, sample.sourceLang, sample.translation, tokens, sample.expressions),
        )!!
    }

    @Test
    fun `details survive a reopening and meanings can be added later`() = runTest {
        val first = index()
        first.put(key(1), value().copy(details = details()))
        first.flush()
        disks.forEach { it.close() }

        val second = index()
        second.load(listOf(key(1)))
        val stored = second.peek(key(1))!!
        assertEquals(details(), stored.details)
        assertTrue(!stored.details!!.glossed)
        second.put(key(1), stored.copy(details = stored.details!!.withGlosses(List(7) { "m$it" })))
        second.flush()
        disks.forEach { it.close() }

        val third = index()
        third.load(listOf(key(1)))
        val words = third.peek(key(1))!!.details!!
        assertTrue(words.glossed)
        assertEquals("m3", words.unpack()!!.tokens[3].gloss)
    }

    @Test
    fun `details are counted in both size limits`() = runTest {
        val plain = value()
        val full = plain.copy(details = details("meaning"))
        val packed = full.details!!.encoded
        assertTrue(LineIndex.sizeOf(full) >= LineIndex.sizeOf(plain) + packed.length * 2)
        assertEquals(LineDisk.sizeOf(plain) + packed.toByteArray().size, LineDisk.sizeOf(full))

        val disk = disk()
        val index = index(disk, maxMemoryBytes = LineIndex.sizeOf(full) * 2)
        repeat(3) { index.put(key(it), full) }
        assertEquals(2, index.memoryCount)
        index.flush()
        assertEquals(LineDisk.sizeOf(full) * 3, disk.bytes)
    }

    @Test
    fun `the table of the previous version is dropped and the cache starts again`() = runTest {
        file.parentFile!!.mkdirs()
        JdbcSqlDb(file).apply {
            execute(
                "CREATE TABLE lines (k TEXT PRIMARY KEY NOT NULL, translation TEXT NOT NULL, " +
                    "hint TEXT, stored_at INTEGER NOT NULL, used_at INTEGER NOT NULL, bytes INTEGER NOT NULL) WITHOUT ROWID",
            )
            execute("CREATE INDEX lines_used ON lines (used_at, bytes)")
            execute("INSERT INTO lines VALUES (?, 'old', NULL, 1, 1, 100)", listOf(key(1).hex))
            close()
        }
        val errors = mutableListOf<Exception>()
        val disk = LineDisk(file, { JdbcSqlDb(it, sql) }, onError = { errors += it }).also { disks += it }
        assertTrue(disk.read(listOf(key(1))).isEmpty())
        assertEquals(0, disk.rows)
        disk.write(mapOf(key(2) to value().copy(details = details())), emptyList(), now)
        assertEquals(details(), disk.read(listOf(key(2)))[key(2)]?.value?.details)
        assertTrue(errors.isEmpty())
        disk.close()

        // Once is enough: the next opening keeps the lines.
        assertEquals(1, disk().read(listOf(key(2))).size)
    }

    @Test
    fun `clear empties both tiers and refuses answers asked for before it`() = runTest {
        val disk = disk()
        val index = index(disk)
        index.put(key(1), value())
        index.flush()
        index.put(key(2), value())
        val asked = index.generation

        index.clear()
        index.put(key(3), value(), asked)
        advanceTimeBy(LineIndex.WRITE_DELAY_MS + 1)
        runCurrent()

        assertEquals(0, index.memoryCount)
        assertEquals(0, disk.rows)
        index.load(listOf(key(1), key(2), key(3)))
        assertEquals(0, index.memoryCount)
    }
}
