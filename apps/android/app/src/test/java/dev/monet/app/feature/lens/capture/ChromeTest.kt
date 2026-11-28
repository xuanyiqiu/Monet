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
}
