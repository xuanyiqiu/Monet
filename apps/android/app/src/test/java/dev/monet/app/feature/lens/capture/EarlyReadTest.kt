package dev.monet.app.feature.lens.capture

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is shown before OCR, how the leftovers are recognized and what survives a cancelled read. */
class EarlyReadTest {
    private val article = page(paragraphs = 16)

    /** The units of the page; the toolbar title is left out, as the app leaves toolbars out. */
    private fun unitsOf(lines: List<ScreenLine>) =
        buildReadingUnits(groupIntoBlocks(lines.filter { it.text != TITLE.text }, pageWidth = SCREEN_W))

    /** One read: every OCR call and every time something could have been shown, in order. */
    private class Log {
        val events = mutableListOf<String>()
        val calls = mutableListOf<List<Strip>>()
        var shown: List<ScreenLine> = emptyList()
        var result: ScreenRead? = null
        var plan: ReusePlan? = null
    }

    /** Shows as soon as the certain lines hold [wanted] units. */
    private fun ScreenReader.run(
        scroll: Int,
        wanted: Int = 1,
        lines: List<PageLine> = article,
        cancelInCall: Int = 0,
    ): Log = runBlocking {
        val log = Log()
        val job = launch {
            log.result = read(
                render(lines, scroll).profile(), CONTENT, emptyList(),
                recognize = { strips ->
                    log.calls += strips
                    log.events += "ocr"
                    if (log.calls.size == cancelInCall) coroutineContext[kotlinx.coroutines.Job]!!.cancel()
                    strips.flatMap { fakeOcr(lines, scroll, it) }
                },
                early = { known, frontier, probe ->
                    val certain = closedBlocks(groupIntoBlocks(known.filter { it.text != TITLE.text }, SCREEN_W), frontier)
                    val enough = certain.size >= wanted
                    if (enough && !probe && log.shown.isEmpty()) {
                        log.shown = certain.flatMap { it.lines }
                        log.events += "show"
                    }
                    enough
                },
                onPlan = { plan, _ -> log.plan = plan },
            )
        }
        job.join()
        log
    }

    @Test
    fun `after a scroll down the known top is shown before any OCR, and keeps its units`() {
        val reader = ScreenReader()
        reader.run(0)
        // One paragraph further: nothing is cut by the toolbar, new text only comes in at the bottom.
        val log = reader.run(198)

        assertEquals(listOf("show", "ocr"), log.events)
        val final = unitsOf(log.result!!.lines)
        val shown = unitsOf(log.shown)
        assertEquals(shown, appendUnits(shown, final).take(shown.size))
        assertEquals("the band would start elsewhere", shown.first().text, final.first().text)
    }

    @Test
    fun `a new strip above the known lines is read alone first`() {
        val reader = ScreenReader()
        reader.run(900)
        // Back up: new text appears at the top, and something further down has changed.
        val changed = article.toMutableList().also { it[22] = it[22].copy(text = textOf(41, it[22].text.length)) }
        val log = reader.run(600, lines = changed)

        val plan = log.plan as ReusePlan.Partial
        assertTrue("strips ${plan.strips}", plan.strips.size >= 2)
        assertEquals(listOf("ocr", "show", "ocr"), log.events)
        assertEquals(listOf(plan.strips.first()), log.calls[0])
        assertEquals(plan.strips.drop(1), log.calls[1])
        val shown = unitsOf(log.shown)
        assertEquals(shown.map { it.text }, unitsOf(log.result!!.lines).take(shown.size).map { it.text })
    }

    @Test
    fun `all leftover strips go into one call`() {
        val changed = article.toMutableList().also { it[9] = it[9].copy(text = textOf(31, it[9].text.length)) }
        val reader = ScreenReader()
        reader.run(0)
        val log = reader.run(300, wanted = 100, lines = changed)

        assertEquals(1, log.calls.size)
        assertTrue("strips ${log.calls}", log.calls.single().size >= 2)
        assertEquals(fakeOcr(changed, 300, CONTENT).map { it.text }.toSet(), log.result!!.lines.map { it.text }.toSet())
    }

    @Test
    fun `a read cancelled during the second call keeps what both calls recognized`() {
        val reader = ScreenReader()
        val first = reader.run(0, cancelInCall = 2)
        assertNull("cancelled", first.result)
        assertEquals(2, first.calls.size)

        val next = reader.run(0)
        assertTrue("reused ${next.result!!.reused}", next.result!!.reused >= 18)
        assertTrue("read ${next.result!!.rows}", next.result!!.rows < 150)
    }

    @Test
    fun `a cancelled reuse read keeps the strips it got to`() {
        val reader = ScreenReader()
        reader.run(900)
        assertNull(reader.run(600, cancelInCall = 1).result)

        // The strip at the top was recognized: the same screen needs only the rest.
        val next = reader.run(600, wanted = 100)
        val plan = next.plan as ReusePlan.Partial
        assertEquals(0, plan.dy)
        assertTrue("strips ${plan.strips}", plan.strips.all { it.top > CONTENT.height / 2 })
        assertEquals(fakeOcr(article, 600, CONTENT).map { it.text }.toSet(), next.result!!.lines.map { it.text }.toSet())
    }

    @Test
    fun `rows outside every covered range are not trusted`() {
        val profile = render(article).profile()
        val gappy = ReadMemory(profile, emptyList(), listOf(Strip(CONTENT.top, 300), Strip(600, CONTENT.bottom)), emptyList())
        val none = Mask(emptyList(), profile.bins)
        assertTrue(difference(profile, gappy, none, none, 650..700, 0f) <= 1f)
        assertTrue(difference(profile, gappy, none, none, 400..450, 0f).isInfinite())
        assertTrue(difference(profile, gappy, none, none, 280..320, 0f).isInfinite())
        assertEquals(listOf(Strip(48, 100), Strip(200, 300), Strip(400, 500)), complement(Strip(48, 500), listOf(Strip(100, 200), Strip(300, 400))))
    }

    @Test
    fun `a page with nothing unchanged is a full read with a reason`() {
        val reader = ScreenReader()
        reader.run(0)
        val log = reader.run(0, lines = page(paragraphs = 16, seed = 9, top = 290))
        assertNotNull(log.plan as? ReusePlan.Full)
        assertEquals(2, log.calls.size)
    }

    @Test
    fun `stacked strips map lines back and drop one that straddles a seam`() {
        val strips = listOf(Strip(100, 160), Strip(900, 1000), Strip(1400, 1450))
        val placed = stack(strips)
        assertEquals(listOf(0, 60 + SEAM, 160 + 2 * SEAM), placed.map { it.at })

        fun line(name: String, top: Int, bottom: Int) = ScreenLine(name, 0, top, 100, bottom)
        val found = listOf(
            line("first", 12, 40),
            line("second", placed[1].at + 30, placed[1].at + 60),
            line("third", placed[2].at - 3, placed[2].at + 20),
            line("straddling", 40, placed[1].at + 30),
            line("in the seam", 72, 100),
        )
        val back = unstack(found, placed)
        assertEquals(listOf("first", "second", "third"), back.map { it.text })
        assertEquals(listOf(112, 930, 1397), back.map { it.top })
        assertEquals(listOf(140, 960, 1420), back.map { it.bottom })
    }
}
