package dev.monet.app.feature.lens.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChromeTest {
    private val band = 200 // status bar + 56 dp toolbar

    private fun line(text: String, top: Int, bottom: Int = top + 40) = ScreenLine(text, 20, top, 600, bottom)

    @Test
    fun `urls are recognised`() {
        listOf("10.0.2.2:8766/zh.html", "https://example.com/a?b=1", "www.baidu.com", "example.com", "news.bbc.co.uk/world").forEach {
            assertTrue(it, looksLikeUrl(it))
        }
        listOf("Hello world", "Translate page?", "你好世界", "e.g. this one", "Version 1.2").forEach {
            assertFalse(it, looksLikeUrl(it))
        }
    }

    @Test
    fun `url embedded in prose is kept`() {
        assertFalse(looksLikeUrl("这是正文，请打开 https://example.com 查看详情"))
        assertFalse(isChromeLine(line("这是正文，请打开 https://example.com 查看详情", 900), band))
        assertTrue(isChromeLine(line("example.com/path", 900), band))
    }

    @Test
    fun `url bar is dropped anywhere`() {
        assertTrue(isChromeLine(line("10.0.2.2:8766/zh.html", 80), band))
        assertTrue(isChromeLine(line("https://example.com/x", 900), band))
    }

    @Test
    fun `cjk title near the top is kept`() {
        assertFalse(isChromeLine(line("今天的新闻", 90), band))
    }

    @Test
    fun `short english label in the toolbar band is dropped`() {
        assertTrue(isChromeLine(line("Translate page?", 90), band))
    }

    @Test
    fun `english paragraph further down is kept`() {
        assertFalse(isChromeLine(line("This is a long paragraph of body text.", 400), band))
    }

    @Test
    fun `line crossing the band edge is kept`() {
        assertFalse(isChromeLine(line("Section heading", 180, 240), band))
    }

    @Test
    fun `dropChrome filters a mixed page`() {
        val kept = dropChrome(
            listOf(line("10.0.2.2:8766/zh.html", 80), line("Translate page?", 120), line("今天的新闻", 150), line("Body text goes here for reading.", 500)),
            band,
        )
        assertEquals(listOf("今天的新闻", "Body text goes here for reading."), kept.map { it.text })
    }

    // Fails on the old code: no localhost pattern, and the glued "+" broke the whole-line match. The line also
    // ends below the band when the reported status bar is shorter than the real one.
    @Test
    fun `address bar with a toolbar icon read into it is dropped`() {
        assertTrue(isChromeLine(line("localhost:8765/page2.html +", 195, 235), band))
    }

    // Fails on the old code.
    @Test
    fun `addresses with icon noise around them are recognised`() {
        listOf(
            "localhost:8765/page2.html", "ⓘ example.com/path", "🔒 example.com", "i example.com", "example.com 5 ⋮", "example.com+",
            "example.com/a +", "⌂ ⓘ 10.0.2.2:8766/zh.html + 12 ⋮", "Not secure example.com", "不安全 example.com", "合 localhost:8765/a +",
        ).forEach { assertTrue(it, looksLikeUrl(it)) }
    }

    // Guard: the old code keeps these too.
    @Test
    fun `text that only mentions an address is kept`() {
        listOf(
            "Read more at https://example.com/a today.", "Go to example.com", "see example.com +", "用 Node.js", "打开 example.com",
            "localhost", "I am 5", "+ 5 ⋮",
        ).forEach { assertFalse(it, looksLikeUrl(it)) }
    }
}
