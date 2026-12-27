package dev.monet.app.feature.lens.capture

import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.SourceLang
import org.junit.Assert.assertEquals
import org.junit.Test

/*
 * "Fails before": the old code started every fresh reading on unit 0, so a test expecting a later start would fail there.
 * "Guard": the old code passes it too; it stops the new rule from going too far.
 */
class RelevanceTest {
    private fun units(vararg texts: String) = texts.mapIndexed { i, t -> ReadingUnit("u$i", t, SelRect(0, i * 100, 500, i * 100 + 60), 1) }

    private fun start(units: List<ReadingUnit>, target: Lang = Lang.EN, source: SourceLang = SourceLang.AUTO, history: ReadHistory = ReadHistory()) =
        reanchorIndex(units, history, interfaceUnitIds(units, target, source))

    private val body = "第2条，今天的会议开得很顺利，大家都很满意。昨晚又熬夜追剧到三点。"
    private val more = "第3条，我选择躺平，明天再说。今天的会议开得很顺利，大家都很满意。"
    private val popup = "Translate page? Chinese (Simplified) to English"

    // Fails before.
    @Test
    fun `the reported page starts on its own text`() {
        assertEquals(2, start(units("localhost:8765/page2.html +", popup, body, more)))
    }

    // Fails before.
    @Test
    fun `a popup read as separate pieces is passed over`() {
        assertEquals(3, start(units("Translate page?", "Chinese (Simplified) to English", "Translate", body, more)))
    }

    // Guard.
    @Test
    fun `english sentences in a chinese article are content`() {
        assertEquals(0, start(units("Stay hungry, stay foolish.", body, more)))
        assertEquals(0, start(units("the quick brown fox jumps over the lazy dog near the old river", body, more)))
    }

    // Guard.
    @Test
    fun `mixed script lines are content`() {
        assertEquals(0, start(units("这个太 cringe 了", body)))
        assertEquals(0, start(units("OK 好", body, more), target = Lang.EN))
    }

    // Fails before.
    @Test
    fun `chinese interface labels on an english or spanish page are passed over`() {
        val english = units("翻译此页？", "翻译", "The meeting went very well today and everyone was happy.", "We will talk tomorrow.")
        assertEquals(2, start(english, target = Lang.ZH))
        val spanish = units("首页", "La reunión de hoy ha ido muy bien y todos están contentos.")
        assertEquals(1, start(spanish, target = Lang.ZH))
    }

    // Guard.
    @Test
    fun `a chinese sentence on an english page is content`() {
        assertEquals(0, start(units("学而不思则罔。", "The teacher wrote this on the board and asked us what it means to us."), target = Lang.ZH))
    }

    // Guard.
    @Test
    fun `pages in the target language are unchanged`() {
        assertEquals(emptySet<String>(), interfaceUnitIds(units("Search", popup, "This is fine."), Lang.EN, SourceLang.AUTO))
        assertEquals(emptySet<String>(), interfaceUnitIds(units("首页", "好的", body), Lang.ZH, SourceLang.AUTO))
    }

    // Guard.
    @Test
    fun `english and spanish are not guessed between`() {
        assertEquals(0, start(units("Translate page?", "La reunión de hoy ha ido muy bien."), target = Lang.EN))
        assertEquals(0, start(units("Traducir", "The meeting went very well today."), target = Lang.ES, source = SourceLang.EN))
    }

    // The first assertion fails before; the rest are guards.
    @Test
    fun `an explicit source language is honoured`() {
        val balanced = units("Translate page to English", "今天很好")
        assertEquals(1, start(balanced, source = SourceLang.ZH))
        assertEquals(0, start(balanced, source = SourceLang.AUTO))
        assertEquals(0, start(units("Home", body), source = SourceLang.EN))
        // The named script is not on the page at all.
        assertEquals(0, start(units("Home", "Settings"), source = SourceLang.ZH))
    }

    // Guard for the messages; fails before for the contact name above them.
    @Test
    fun `short chat messages are kept`() {
        val chat = units("Alex", "好的", "666", "哈哈")
        assertEquals(setOf("u0"), interfaceUnitIds(chat, Lang.EN, SourceLang.AUTO))
        assertEquals(1, start(chat))
    }

    // Guard.
    @Test
    fun `when everything looks like interface nothing is passed over`() {
        val labels = units("Home", "Search")
        assertEquals(emptySet<String>(), interfaceUnitIds(labels, Lang.EN, SourceLang.AUTO, page = Script.HAN))
    }

    // Fails before (no such function).
    @Test
    fun `an earlier script decision applies to part of a page`() {
        val page = dominantScript(listOf(body, more, popup), SourceLang.AUTO)
        assertEquals(Script.HAN, page)
        assertEquals(setOf("u0"), interfaceUnitIds(units(popup, "好的"), Lang.EN, SourceLang.AUTO, page))
    }

    // Fails before for the popup that appears after the first reading; Previous still reaches the skipped units.
    @Test
    fun `a re-read skips both read units and interface`() {
        val history = ReadHistory().apply { mark(units(body)) }
        val after = units(popup, body, more)
        assertEquals(2, start(after, history = history))
        assertEquals(0, ReadingSession(after, 2, 2).prev().index)
    }
}
