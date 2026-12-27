package dev.monet.app.core.data.lines

import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.SourceLang
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Mirrors `fold()` in `services/api/src/monet_api/nlp/text.py`, with the pairs of its test
 * `services/api/tests/test_cache_repeats.py` (PR #11). Change the two sides together.
 */
class LineKeyTest {
    private val line = "今天的会议开得很顺利，大家都很满意"

    private fun key(text: String, target: Lang = Lang.EN, source: SourceLang = SourceLang.AUTO, space: String = "") =
        lineKey(text, target, source, space)

    @Test
    fun `the same line written differently has one key`() {
        listOf(
            line to "$line。",
            "$line。" to line,
            line to "$line 。",
            line to line.substring(0, 5) + " " + line.substring(5),
            line to line.replace("，", ","),
            "他说（好）！真的？" to "他说(好)!真的?",
            "see  you   soon" to "see you soon.",
        ).forEach { (first, again) -> assertEquals("$first | $again", key(first), key(again)) }
    }

    @Test
    fun `lines that may mean something else stay separate`() {
        listOf(
            "你来了？" to "你来了。",
            "你来了！" to "你来了。",
            "你来了？" to "你来了",
            "好。。。" to "好",
            "好..." to "好",
            "好…" to "好",
            "价格是100元" to "价格是1000元",
            "价格是1,000元" to "价格是1000元",
            "价格是1,000元" to "价格是1，000元",
            "版本3.5" to "版本35",
            "版本3.5" to "版本3。5",
            "第1." to "第1",
            "Polish it" to "polish it",
            "a part" to "apart",
            "我 love 你" to "我love你",
        ).forEach { (first, other) -> assertNotEquals("$first | $other", key(first), key(other)) }
    }

    @Test
    fun `exotic spaces and composed accents fold together`() {
        assertEquals(key("qué tal estás"), key("  qu\u0065\u0301\u00a0tal\u3000\testás "))
        assertEquals("𠀀𠀁", fold("𠀀 𠀁"))
        assertEquals("① 1.", fold("① 1."))
    }

    @Test
    fun `language pair and space are part of the key, whose size is fixed`() {
        val keys = listOf(
            key("hola"),
            key("hola", target = Lang.ZH),
            key("hola", source = SourceLang.ES),
            key("hola", space = "fake"),
        )
        assertEquals(4, keys.toSet().size)
        assertEquals(32, key("x".repeat(500)).hex.length)
    }
}
