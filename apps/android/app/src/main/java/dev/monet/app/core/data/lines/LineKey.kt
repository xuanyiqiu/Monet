package dev.monet.app.core.data.lines

import dev.monet.app.core.network.Lang
import dev.monet.app.core.network.SourceLang
import java.security.MessageDigest
import java.text.Normalizer

/** Fixed-size name of a line in one language pair. The text itself is never kept. */
@JvmInline
value class LineKey(val hex: String)

/**
 * The key of [text]: a hash of the language pair and the folded text. [space] separates answers that
 * must never be mixed with real ones (the fake API of debug builds).
 */
fun lineKey(text: String, target: Lang, source: SourceLang, space: String = ""): LineKey {
    val input = "v1|$space|${target.name}|${source.name}|${fold(normalizeLine(text))}"
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
    val hex = StringBuilder(KEY_BYTES * 2)
    for (i in 0 until KEY_BYTES) {
        val b = digest[i].toInt() and 0xFF
        hex.append(HEX[b shr 4]).append(HEX[b and 0xF])
    }
    return LineKey(hex.toString())
}

private const val KEY_BYTES = 16
private const val HEX = "0123456789abcdef"

private val SPACE_RUNS = Regex("[ \\t\u00a0\u3000]+")

/** The server's `normalize`: NFC, one kind of space, every row trimmed. */
internal fun normalizeLine(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFC).replace(SPACE_RUNS, " ").trim().lines().joinToString("\n") { it.trim() }

private const val BLANK = " \t\u00a0\u3000"
private const val FULL_WIDTH = "，．。｡：；！？（）"
private const val HALF_WIDTH = ",...:;!?()"
private const val IDEOGRAPHIC_STOPS = "。｡"
private const val STOPS = "$IDEOGRAPHIC_STOPS.．"

private fun isBlankPoint(c: Int) = c <= 0xFFFF && c.toChar() in BLANK

private fun isHan(c: Int) =
    c in 0x4E00..0x9FFF || c in 0x3400..0x4DBF || c in 0xF900..0xFAFF || c in 0x20000..0x2FA1F

/** Python's `str.isdigit`: decimal digits plus the superscript and circled ones. */
private fun isDigitPoint(c: Int): Boolean {
    val type = Character.getType(c)
    return type == Character.DECIMAL_DIGIT_NUMBER.toInt() ||
        (type == Character.OTHER_NUMBER.toInt() && Character.getNumericValue(c) in 0..9)
}

/**
 * [text] without the differences that cannot change a translation. A port of `fold()` in
 * `services/api/src/monet_api/nlp/text.py`; keep the two the same.
 *
 * Ignored: spaces between Chinese characters, repeated or outer spaces, the width of a punctuation
 * mark and one trailing full stop. Kept: ？ ！ ellipses, digits, case, spaces next to anything that is
 * not a Chinese character, and punctuation between digits.
 */
internal fun fold(text: String): String {
    val points = ArrayList<Int>(text.length)
    var i = 0
    while (i < text.length) {
        val c = text.codePointAt(i)
        points.add(c)
        i += Character.charCount(c)
    }

    val kept = ArrayList<Int>(points.size)
    var gap: Int? = null // first blank of the current run
    for (c in points) {
        if (isBlankPoint(c)) {
            gap = gap ?: c
            continue
        }
        if (gap != null && kept.isNotEmpty() && !(isHan(kept.last()) && isHan(c))) kept.add(gap)
        gap = null
        kept.add(c)
    }

    fun Int.isIn(set: String) = this <= 0xFFFF && toChar() in set
    if (kept.size > 1) {
        val last = kept.last()
        val before = kept[kept.size - 2]
        // "。。。" and "..." are ellipses; "1." may be an ordinal
        if (!before.isIn(STOPS) && (last.isIn(IDEOGRAPHIC_STOPS) || (last.isIn(STOPS) && !isDigitPoint(before)))) {
            kept.removeAt(kept.lastIndex)
            if (kept.size > 1 && isBlankPoint(kept.last())) kept.removeAt(kept.lastIndex)
        }
    }

    val out = StringBuilder(kept.size)
    kept.forEachIndexed { n, c ->
        var point = c
        if (isBlankPoint(c)) {
            point = ' '.code
        } else if (!(n > 0 && n < kept.lastIndex && isDigitPoint(kept[n - 1]) && isDigitPoint(kept[n + 1]))) {
            val at = if (c <= 0xFFFF) FULL_WIDTH.indexOf(c.toChar()) else -1
            if (at >= 0) point = HALF_WIDTH[at].code
        }
        out.appendCodePoint(point)
    }
    return out.toString()
}
