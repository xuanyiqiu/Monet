package dev.monet.app.core.data.lines

import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.SourceLang
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Prints lookup time and size of a full index; the bounds asserted are deliberately loose. */
class LineIndexMeasureTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun used(): Long {
        repeat(4) {
            System.gc()
            Thread.sleep(50)
        }
        return Runtime.getRuntime().run { totalMemory() - freeMemory() }
    }

    @Test
    fun `full index`() = runBlocking {
        val file = File(tmp.root, "index.db")
        val disk = LineDisk(file, { JdbcSqlDb(it) })
        // Never cancelled jobs would write behind our back; this scope runs nothing.
        val idle = CoroutineScope(Job().apply { cancel() })
        fun key(i: Int) = lineKey("第 $i 行：今天的会议开得很顺利", Lang.EN, SourceLang.AUTO)
        fun value(i: Int) = LineValue("Line $i: today's meeting went very smoothly and everyone was happy.", null, 1)

        val writer = LineIndex(disk, idle, Dispatchers.IO, { 2 })
        for (batch in (0 until LineDisk.MAX_ROWS).chunked(500)) {
            batch.forEach { writer.put(key(it), value(it)) }
            writer.flush()
        }
        assertEquals(LineDisk.MAX_ROWS, disk.rows)

        val screens = (0 until 200).map { s -> List(40) { key((s * 97 + it) % LineDisk.MAX_ROWS) } }
        val cold = screens.map { screen ->
            val index = LineIndex(disk, idle, Dispatchers.IO, { 2 })
            val from = System.nanoTime()
            index.load(screen)
            screen.forEach { index.peek(it) }
            System.nanoTime() - from
        }.sorted()
        val warmIndex = LineIndex(disk, idle, Dispatchers.IO, { 2 })
        warmIndex.load(screens[0])
        val warm = List(200) {
            val from = System.nanoTime()
            warmIndex.load(screens[0])
            screens[0].forEach { warmIndex.peek(it) }
            System.nanoTime() - from
        }.sorted()

        val before = used()
        val full = LineIndex(disk, idle, Dispatchers.IO, { 2 })
        var i = 0
        do {
            full.put(key(i), value(i))
            i++
        } while (full.memoryCount == i)
        val heap = used() - before

        println(
            "40-line screen: disk median ${cold[100] / 1_000} us, p95 ${cold[190] / 1_000} us; " +
                "memory median ${warm[100] / 1_000} us",
        )
        println(
            "full memory tier: ${full.memoryCount} lines, estimated ${full.memoryBytes / 1024} KB, heap ${heap / 1024} KB; " +
                "full disk: ${disk.rows} rows, estimated ${disk.bytes / 1024} KB, file ${file.length() / 1024} KB",
        )
        assertTrue(cold[100] < 100_000_000)
        assertTrue(file.length() < LineDisk.MAX_BYTES)
        disk.close()
    }
}
