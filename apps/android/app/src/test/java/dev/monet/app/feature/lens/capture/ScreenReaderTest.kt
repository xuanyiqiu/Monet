package dev.monet.app.feature.lens.capture

import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.SourceLang
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenReaderTest {
    private class Run(val result: ScreenRead, val strips: List<Strip>, val firsts: List<Int>)

    private fun ScreenReader.run(
        lines: List<PageLine>,
        scroll: Int,
        frame: Frame = render(lines, scroll),
        mask: List<SelRect> = emptyList(),
    ): Run = runBlocking {
        val strips = mutableListOf<Strip>()
        val firsts = mutableListOf<Int>()
        val result = read(
            frame.profile(), CONTENT, mask,
            recognize = { asked -> strips += asked; asked.flatMap { fakeOcr(lines, scroll, it) } },
            early = { _, known, probe -> if (!probe) firsts += known; false },
        )
        Run(result, strips, firsts)
    }

    /** The result must be exactly what a full read of the whole content area would say. */
    private fun assertMatchesFullRead(lines: List<PageLine>, scroll: Int, got: List<ScreenLine>, tolerance: Int = 2) {
        val truth = fakeOcr(lines, scroll, CONTENT).sortedWith(compareBy({ it.top }, { it.left }))
        val missing = truth.filter { t -> got.none { it.text == t.text } }
        val extra = got.filter { g -> truth.none { it.text == g.text } }
        assertEquals("scroll $scroll missing=$missing extra=$extra n=${got.size}/${truth.size}", truth.map { it.text }, got.map { it.text })
        truth.zip(got).forEach { (want, have) ->
            assertTrue("$want vs $have", abs(want.top - have.top) <= tolerance && abs(want.bottom - have.bottom) <= tolerance)
        }
    }

    private val article = page(paragraphs = 16)

    @Test
    fun `nothing is reused from where one of our windows was in that frame`() {
        val window = SelRect(0, 200, SIZE.width, 320)
        val reader = ScreenReader()
        // The window was in the frame, and its zone was not trusted.
        reader.run(article, 0, render(article, 0, window), listOf(window))
        val next = reader.run(article, 0)

        val under = fakeOcr(article, 0, CONTENT).filter { it.bottom > window.top && it.top < window.bottom }
        assertTrue(under.isNotEmpty())
        under.forEach { line -> assertTrue("$line was reused", next.strips.any { line in it }) }
        assertMatchesFullRead(article, 0, next.result.lines)
    }

    @Test
    fun `scrolling reuses lines, at whole and fractional capture offsets, both ways`() {
        // 300, 301, 302 screen px are 200, 200.67 and 201.33 capture rows.
        for ((from, to) in listOf(0 to 300, 0 to 301, 0 to 302, 600 to 299, 600 to 301, 0 to 97)) {
            for (area in listOf(false, true)) {
                val reader = ScreenReader()
                reader.run(article, from, render(article, from, area = area))
                val next = reader.run(article, to, render(article, to, area = area))

                val dy = next.result.dy
                assertTrue("$from->$to area=$area fell back", dy != null)
                assertTrue("$from->$to dy=$dy", abs(dy!! - (from - to) / SCALE) <= 1f)
                assertTrue("$from->$to reused ${next.result.reused}", next.result.reused >= 10)
                assertTrue("$from->$to read ${next.result.rows} ${next.strips}", next.result.rows < CONTENT.height / 2)
                assertMatchesFullRead(article, to, next.result.lines)
            }
        }
    }

    @Test
    fun `a chain of small scrolls stays exact`() {
        val reader = ScreenReader()
        reader.run(article, 0)
        var scroll = 0
        for (step in listOf(100, 101, 103, 98, -50, 151)) {
            scroll += step
            val next = reader.run(article, scroll)
            assertTrue("at $scroll", next.result.dy != null)
            assertMatchesFullRead(article, scroll, next.result.lines, tolerance = 4)
        }
    }

    @Test
    fun `an unchanged screen needs no OCR, and the static toolbar is not shifted`() {
        val reader = ScreenReader()
        reader.run(article, 0)
        val same = reader.run(article, 0)
        assertEquals(0, same.result.dy)
        // Only lines cut off by the edge of the screen are read again.
        assertTrue("read ${same.result.rows}", same.result.rows < 120)

        val scrolled = reader.run(article, 300)
        val title = scrolled.result.lines.single { it.text == TITLE.text }
        assertEquals(TITLE.top, title.top)
        assertTrue("toolbar was recognized again", scrolled.strips.none { it.top <= TITLE.top && it.bottom >= TITLE.bottom })
    }

    @Test
    fun `a reused box never reaches above the content area`() = runBlocking {
        // OCR boxes can reach into the blank rows above their glyphs.
        val line = article[8]
        val reader = ScreenReader()
        // The page goes out of sight under the toolbar, as it would under a status bar.
        val area = contentStrip(SIZE, TOOLBAR_BOTTOM, NAV_TOP)
        suspend fun read(scroll: Int) = reader.read(
            render(article, scroll).profile(), area, emptyList(),
            recognize = { strips -> strips.flatMap { fakeOcr(article, scroll, it) }.map { it.copy(top = it.top - 3) } },
            early = { _, _, _ -> false },
        )
        // The line ends up two capture rows below the top of the content, its box one row above it.
        val to = line.top - ((area.top + 2) * SCALE).toInt()
        read(to - 150)
        val moved = read(to)

        val kept = moved.lines.single { it.text == line.text }
        assertTrue("$kept above ${area.top}", kept.top > area.top)
    }

    @Test
    fun `a changed line inside a shifted page is read again`() {
        val changed = article.toMutableList()
        changed[11] = changed[11].copy(text = textOf(999, changed[11].text.length))
        val reader = ScreenReader()
        reader.run(article, 0)
        val next = reader.run(changed, 300)

        assertTrue(next.result.dy != null)
        assertMatchesFullRead(changed, 300, next.result.lines)
    }

    @Test
    fun `one changed character is noticed`() {
        for (index in listOf(9, 10, 13)) {
            val changed = article.toMutableList()
            val text = changed[index].text
            changed[index] = changed[index].copy(text = text.dropLast(3) + textOf(4321 + index, 1) + text.takeLast(2))
            val reader = ScreenReader()
            reader.run(article, 0)
            assertMatchesFullRead(changed, 301, reader.run(changed, 301).result.lines)
        }
    }

    @Test
    fun `faint text is verified against its own contrast`() {
        for (ink in listOf(150, 190)) {
            val changed = article.toMutableList()
            val text = changed[10].text
            changed[10] = changed[10].copy(text = text.dropLast(3) + textOf(4331, 1) + text.takeLast(2))
            val reader = ScreenReader()
            reader.run(article, 0, render(article, 0, ink = ink))
            val same = reader.run(article, 301, render(article, 301, ink = ink))
            assertTrue("ink $ink", same.result.reused >= 10)

            reader.forget()
            reader.run(article, 0, render(article, 0, ink = ink))
            assertMatchesFullRead(changed, 301, reader.run(changed, 301, render(changed, 301, ink = ink)).result.lines)
        }
    }

    @Test
    fun `different lines with the same layout are not matched`() {
        val other = page(paragraphs = 16, seed = 8).mapIndexed { i, l -> l.copy(text = textOf(5000 + i, article[i].text.length)) }
        val reader = ScreenReader()
        reader.run(article, 0)
        for (scroll in listOf(0, 300)) {
            val next = reader.run(other, scroll)
            // Only the toolbar is the same; everything of the page must come from OCR.
            assertMatchesFullRead(other, scroll, next.result.lines)
            assertNull(next.result.dy)
            reader.forget()
            reader.run(article, 0)
        }
    }

    @Test
    fun `the line check alone rejects other text in the same place, at any nearby shift`() {
        val other = article.mapIndexed { i, l -> l.copy(text = textOf(7000 + i, l.text.length)) }
        val before = ReadMemory(render(article).profile(), emptyList(), listOf(CONTENT), emptyList())
        val now = render(other).profile()
        val mask = Mask(emptyList(), now.bins)
        // The toolbar is the first band and really is the same.
        for (band in inkBands(now, mask, CONTENT).drop(1).filter { it.bottom < CONTENT.bottom - 20 }) {
            for (third in -12..12) {
                val d = difference(now, before, mask, mask, band.top - 1..band.bottom, third / 3f)
                assertTrue("$band at ${third / 3f}: $d", d > 1f)
            }
        }
    }

    @Test
    fun `blank and unrelated pages fall back to a full read`() {
        val reader = ScreenReader()
        reader.run(article, 0)
        val blank = reader.run(emptyList(), 0)
        assertMatchesFullRead(emptyList(), 0, blank.result.lines)

        reader.run(article, 0)
        val unrelated = page(paragraphs = 12, perParagraph = 3, top = 280, lineStep = 58, gap = 44, seed = 33)
        val next = reader.run(unrelated, 0)
        assertNull(next.result.dy)
        assertMatchesFullRead(unrelated, 0, next.result.lines)
    }

    @Test
    fun `a jump further than the screen is a full read`() {
        val long = page(paragraphs = 40)
        val reader = ScreenReader()
        reader.run(long, 0)
        val next = reader.run(long, 2600)
        assertNull(next.result.dy)
        assertMatchesFullRead(long, 2600, next.result.lines)
    }

    @Test
    fun `lines cut by an edge or the toolbar are never reused as whole`() {
        val reader = ScreenReader()
        // Every scroll position cuts some line by the toolbar or the bottom edge at one of the reads.
        var scroll = 0
        reader.run(article, scroll)
        for (step in listOf(72, 23, 31, 17, 200, -13, -41, 9, 301)) {
            scroll += step
            assertMatchesFullRead(article, scroll, reader.run(article, scroll).result.lines, tolerance = 4)
        }
    }

    @Test
    fun `a line that was or is under the bubble is not reused`() {
        val bubble = SelRect(930, 900, 1080, 1050)
        val mask = toCapture(SIZE, listOf(bubble))
        // Long lines, so the bubble really covers the end of some.
        val wide = page(paragraphs = 16).map { it.copy(text = it.text + textOf(it.top, 24 - it.text.length)) }
        val reader = ScreenReader()
        reader.run(wide, 0, render(wide, 0, bubble), mask)
        val next = reader.run(wide, 300, render(wide, 300, bubble), mask)

        assertTrue(next.result.dy != null)
        assertTrue(next.result.reused >= 8)
        val underNow = wide.filter { it.bottom - 300 > bubble.top && it.top - 300 < bubble.bottom }
        val underBefore = wide.filter { it.bottom > bubble.top && it.top < bubble.bottom }
        assertTrue(underNow.isNotEmpty() && underBefore.isNotEmpty())
        for (line in underNow + underBefore) {
            val row = ((line.top + line.bottom) / 2 - 300) / SCALE
            if (row !in CONTENT.top.toFloat()..CONTENT.bottom.toFloat()) continue
            assertTrue("reused $line", next.strips.any { row >= it.top && row < it.bottom })
        }
    }

    @Test
    fun `strips and reused lines cover every row with text, and strips cut only blank rows`() {
        val reader = ScreenReader()
        reader.run(article, 0)
        val frame = render(article, 437)
        val next = reader.run(article, 437, frame)
        val profile = frame.profile()
        val none = Mask(emptyList(), profile.bins)

        for (strip in next.strips) {
            for (edge in listOf(strip.top, strip.bottom - 1)) {
                assertTrue(
                    "edge $edge of $strip",
                    edge == CONTENT.top || edge == CONTENT.bottom - 1 || isBlankRow(profile, none, edge),
                )
            }
        }
        val reused = next.result.lines.filter { line -> next.strips.none { line in it } }
        for (row in CONTENT.top until CONTENT.bottom) {
            if (isBlankRow(profile, none, row)) continue
            assertTrue(
                "row $row",
                next.strips.any { row >= it.top && row < it.bottom } || reused.any { row >= it.top - 3 && row < it.bottom + 3 },
            )
        }
        assertEquals("duplicates", next.result.lines.size, next.result.lines.map { it.text }.distinct().size)
        assertEquals(next.result.lines.sortedWith(compareBy({ it.top }, { it.left })), next.result.lines)
    }

    @Test
    fun `a full read gives the top third first and cuts at a paragraph gap`() {
        val run = ScreenReader().run(article, 0)
        assertEquals(1, run.firsts.size)
        val cut = run.firsts.single()
        assertEquals(listOf(Strip(CONTENT.top, cut), Strip(cut, CONTENT.bottom)), run.strips)
        assertTrue("cut at $cut", cut in CONTENT.height / 4..CONTENT.height / 2)
        // In a gap between paragraphs (lines of one are 15 rows apart, paragraphs 61).
        val above = article.filter { it.bottom / SCALE <= cut }.maxOf { it.bottom / SCALE }
        val below = article.filter { it.top / SCALE >= cut }.minOf { it.top / SCALE }
        assertTrue("gap ${below - above}", below - above > 30)
        assertMatchesFullRead(article, 0, run.result.lines)
    }

    @Test
    fun `a page without any gap is read in one piece`() {
        val profile = Frame(ByteArray(720 * 1600) { if (it % 7 == 0) 0 else 120 }, 720, 1600).profile()
        assertNull(firstStripCut(profile, emptyList(), CONTENT))
    }

    @Test
    fun `cancelling between the strips skips the rest and keeps what was read`() = runBlocking {
        val reader = ScreenReader()
        val strips = mutableListOf<Strip>()
        val frame = render(article, 0).profile()
        val job = launch {
            reader.read(
                frame, CONTENT, emptyList(),
                recognize = { asked -> strips += asked; asked.flatMap { fakeOcr(article, 0, it) } },
                early = { _, _, _ -> throw CancellationException("the page moved") },
            )
        }
        job.join()
        assertEquals(1, strips.size)

        // A cancel that arrives while the callback runs is honoured before the next OCR call too.
        strips.clear()
        reader.forget()
        lateinit var second: kotlinx.coroutines.Job
        second = launch {
            reader.read(
                frame, CONTENT, emptyList(),
                recognize = { asked -> strips += asked; asked.flatMap { fakeOcr(article, 0, it) } },
                early = { _, _, _ -> second.cancel(); false },
            )
        }
        yield()
        second.join()
        assertEquals(1, strips.size)

        // Only the first strip was recognized, so the next read must not count the rest as seen.
        val next = reader.run(article, 0)
        assertMatchesFullRead(article, 0, next.result.lines)
    }

    @Test
    fun `forget makes the next read a full one, even for a read still running`() = runBlocking {
        val reader = ScreenReader()
        reader.run(article, 0)
        reader.forget()
        assertNull(reader.run(article, 0).result.dy)

        reader.forget()
        reader.read(
            render(article, 0).profile(), CONTENT, emptyList(),
            recognize = { asked -> reader.forget(); asked.flatMap { fakeOcr(article, 0, it) } },
            early = { _, _, _ -> false },
        )
        assertNull(reader.run(article, 0).result.dy)
    }

    @Test
    fun `a different capture size is a full read`() {
        val reader = ScreenReader()
        reader.run(article, 0)
        val small = Frame(ByteArray(640 * 1600) { 250.toByte() }, 640, 1600).profile()
        val plan = planReuse(small, ReadMemory(render(article).profile(), emptyList(), listOf(CONTENT), emptyList()), CONTENT, emptyList())
        assertEquals(ReusePlan.Full("size"), plan)
    }

    // ---- Units across the two strips --------------------------------------------------------

    private fun unitsOf(lines: List<ScreenLine>) = buildReadingUnits(groupIntoBlocks(lines, pageWidth = SCREEN_W))

    private fun screenLine(text: String, top: Int, left: Int = 60, width: Int = 600) = ScreenLine(text, left, top, left + width, top + 40)

    @Test
    fun `a paragraph crossing the cut is held back, and appending keeps ids and order`() {
        val first = listOf(screenLine("第一段", 100), screenLine("第二段第一行", 700), screenLine("第二段第二行", 750))
        val rest = listOf(screenLine("第二段第三行", 812), screenLine("第三段", 1200))
        val cutY = 800

        val shown = unitsOf(closedBlocks(groupIntoBlocks(first, SCREEN_W), cutY).flatMap { it.lines })
        assertEquals(listOf("第一段"), shown.map { it.text })

        val all = appendUnits(shown, unitsOf(first + rest))
        assertEquals(listOf("第一段", "第二段第一行第二段第二行第二段第三行", "第三段"), all.map { it.text })
        assertEquals(listOf("u0", "u1", "u2"), all.map { it.id })
        assertEquals(shown, all.take(shown.size))

        val session = ReadingSession(shown, linesPerStep = 1, index = 0)
        val grown = session.copy(units = all)
        assertEquals(session.active, grown.active)
    }

    @Test
    fun `nothing after a held back block is shown early`() {
        val lines = listOf(screenLine("左栏开头", 760, left = 60, width = 300), screenLine("右栏", 770, left = 700, width = 200))
        // The first block may go on below the cut; the one after it in reading order waits with it.
        assertTrue(closedBlocks(groupIntoBlocks(lines, SCREEN_W), 820).isEmpty())
        assertEquals(2, closedBlocks(groupIntoBlocks(lines, SCREEN_W), 900).size)
    }

    // ---- Where the band may start before the whole screen is read ------------------------------

    private fun units(vararg texts: String) =
        texts.mapIndexed { i, text -> ReadingUnit("u$i", text, SelRect(0, i * 100, 600, i * 100 + 40), 1) }

    private val sentence = "他这样做简直是画蛇添足，大家都笑了。"

    private fun start(units: List<ReadingUnit>, history: ReadHistory = ReadHistory(), lines: Int = 1, known: List<String> = units.map { it.text }) =
        firstStripStart(units, known, history, lines, Lang.EN, SourceLang.AUTO)

    @Test
    fun `a first strip with only interface text is not shown`() {
        // A toolbar and a popup: read alone, the page would seem to be in English.
        val strip = units("Settings", "Save password", "Not now")
        assertNull(start(strip))
        assertNull(start(strip, lines = 2))
        // On a page known to be Chinese they are all interface, so there is no unit to skip to.
        assertNull(start(strip, known = strip.map { it.text } + List(4) { sentence }))
    }

    @Test
    fun `the band starts on content in the first strip, past the interface above it`() {
        val strip = units("Settings", sentence, sentence + "真的", "Not now")
        assertEquals(1, start(strip))
        assertEquals(1, start(strip, lines = 2))
    }

    @Test
    fun `a popup that outweighs the content of the first strip makes it wait`() {
        val strip = units("Save password for this site", "Never for this site", "Not now thanks", "标题")
        assertNull(start(strip))
    }

    @Test
    fun `a first strip with too few unread units is not shown`() {
        val strip = units(sentence, sentence + "真的")
        val history = ReadHistory().apply { mark(strip) }
        assertNull(start(strip, history))
        assertNull(start(strip, lines = 3))
        assertNull(start(units(), lines = 1))
    }

    @Test
    fun `controls and content rows are mapped to capture pixels`() {
        assertEquals(Strip(48, 1534), CONTENT)
        assertEquals(listOf(SelRect(612, 592, 728, 708)), toCapture(SIZE, listOf(SelRect(930, 900, 1080, 1050))))
    }
}
