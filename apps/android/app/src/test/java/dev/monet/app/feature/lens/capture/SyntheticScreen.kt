package dev.monet.app.feature.lens.capture

import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.random.Random

/*
 * A 1080 x 2400 screen with CJK-like text, mirrored at 720 x 1600 the way the capture does it, so
 * that scrolling by whole screen pixels moves the frame by thirds of a capture pixel.
 */

const val SCREEN_W = 1080
const val SCREEN_H = 2400
const val SCALE = 1.5f
val SIZE = CaptureSize(720, 1600, SCREEN_W, SCREEN_H)

/** Status bar plus toolbar (static), and the navigation bar, in screen pixels. */
const val TOOLBAR_BOTTOM = 210
const val STATUS_BAR = 72
const val NAV_TOP = 2300

private const val GLYPH = 42
private const val PAPER = 250
private const val INK = 30

/** A line of text on the page; [top] is in page pixels (screen pixels when the page is not scrolled). */
data class PageLine(val text: String, val top: Int, val left: Int = 60) {
    val right: Int get() = left + GLYPH * text.length
    val bottom: Int get() = top + GLYPH
}

private val glyphs = HashMap<Char, BooleanArray>()

/** A fixed pseudo character: a few horizontal and vertical strokes chosen by the character code. */
private fun glyph(c: Char): BooleanArray = glyphs.getOrPut(c) {
    val random = Random(c.code * 7919)
    val cells = BooleanArray(GLYPH * GLYPH)
    fun fill(x0: Int, y0: Int, w: Int, h: Int) {
        for (y in y0 until minOf(y0 + h, GLYPH - 3)) for (x in x0 until minOf(x0 + w, GLYPH - 3)) cells[y * GLYPH + x] = true
    }
    repeat(3) { fill(2 + random.nextInt(8), 2 + random.nextInt(34), 14 + random.nextInt(24), 4) }
    repeat(3) { fill(2 + random.nextInt(34), 2 + random.nextInt(8), 4, 14 + random.nextInt(24)) }
    cells
}

fun textOf(seed: Int, length: Int): String {
    val random = Random(seed)
    return String(CharArray(length) { (0x4E00 + random.nextInt(2000)).toChar() })
}

/** Paragraphs of [perParagraph] lines, [lineStep] apart, with [gap] extra between paragraphs. */
fun page(
    paragraphs: Int,
    perParagraph: Int = 2,
    top: Int = 260,
    lineStep: Int = 64,
    gap: Int = 70,
    seed: Int = 1,
): List<PageLine> {
    var y = top
    return (0 until paragraphs).flatMap { p ->
        (0 until perParagraph).map { i ->
            val length = if (i == perParagraph - 1) 9 + (p * 5 + seed) % 8 else 20
            PageLine(textOf(seed * 1000 + p * 10 + i, length), y).also { y += lineStep }
        }.also { y += gap }
    }
}

class Frame(
    val luma: ByteArray,
    val width: Int,
    val height: Int,
) {
    fun profile(): FrameProfile {
        val builder = FrameProfile.Builder(width, height)
        for (y in 0 until height) builder.addRow(y) { x -> luma[y * width + x].toInt() and 0xFF }
        return builder.build()
    }
}

/**
 * The screen scrolled by [scroll] screen pixels: a static toolbar, the page, a navigation bar and
 * optionally the round bubble. [area] downscales by averaging instead of bilinear sampling.
 */
fun render(lines: List<PageLine>, scroll: Int = 0, bubble: SelRect? = null, area: Boolean = false, ink: Int = INK): Frame {
    val screen = IntArray(SCREEN_W * SCREEN_H) { PAPER }
    fun draw(line: PageLine, offset: Int, clipTop: Int, clipBottom: Int) {
        line.text.forEachIndexed { i, c ->
            val cells = glyph(c)
            for (gy in 0 until GLYPH) {
                val y = line.top - offset + gy
                if (y < clipTop || y >= clipBottom) continue
                for (gx in 0 until GLYPH) {
                    val x = line.left + i * GLYPH + gx
                    if (x < SCREEN_W && cells[gy * GLYPH + gx]) screen[y * SCREEN_W + x] = ink
                }
            }
        }
    }
    lines.forEach { draw(it, scroll, TOOLBAR_BOTTOM, NAV_TOP) }
    draw(PageLine(textOf(77, 8), 110), 0, 0, TOOLBAR_BOTTOM)
    for (y in NAV_TOP until SCREEN_H) for (x in 0 until SCREEN_W) screen[y * SCREEN_W + x] = 20
    bubble?.let { b ->
        for (y in b.top until b.bottom) for (x in b.left until b.right) screen[y * SCREEN_W + x] = if ((x + y) / 9 % 2 == 0) 60 else 180
    }

    fun at(x: Int, y: Int) = screen[y.coerceIn(0, SCREEN_H - 1) * SCREEN_W + x.coerceIn(0, SCREEN_W - 1)]
    fun sample(x: Int, y: Int): Int {
        if (area) {
            // 1.5 x 1.5 source pixels per capture pixel.
            var sum = 0f
            val x0 = x * SCALE
            val y0 = y * SCALE
            for (sy in floor(y0).toInt()..floor(y0 + SCALE - 0.001f).toInt()) {
                val h = minOf(sy + 1f, y0 + SCALE) - maxOf(sy.toFloat(), y0)
                for (sx in floor(x0).toInt()..floor(x0 + SCALE - 0.001f).toInt()) {
                    val w = minOf(sx + 1f, x0 + SCALE) - maxOf(sx.toFloat(), x0)
                    sum += at(sx, sy) * w * h
                }
            }
            return (sum / (SCALE * SCALE)).roundToInt()
        }
        val fx = (x + 0.5f) * SCALE - 0.5f
        val fy = (y + 0.5f) * SCALE - 0.5f
        val x0 = floor(fx).toInt()
        val y0 = floor(fy).toInt()
        val tx = fx - x0
        val ty = fy - y0
        val up = at(x0, y0) * (1 - tx) + at(x0 + 1, y0) * tx
        val down = at(x0, y0 + 1) * (1 - tx) + at(x0 + 1, y0 + 1) * tx
        return (up * (1 - ty) + down * ty).roundToInt()
    }
    val out = ByteArray(SIZE.width * SIZE.height)
    for (y in 0 until SIZE.height) for (x in 0 until SIZE.width) out[y * SIZE.width + x] = sample(x, y).toByte()
    return Frame(out, SIZE.width, SIZE.height)
}

val CONTENT = contentStrip(SIZE, STATUS_BAR, NAV_TOP)

/** The toolbar title as a line, in capture pixels. */
val TITLE = ScreenLine(textOf(77, 8), 40, (110 / SCALE).roundToInt(), (396 / SCALE).roundToInt(), (152 / SCALE).roundToInt())

/**
 * What OCR would find on the rows of [strip]: every line with ink in them, clipped to the strip. A
 * line that is cut off comes back with a different text, as a half line would.
 */
fun fakeOcr(lines: List<PageLine>, scroll: Int, strip: Strip): List<ScreenLine> {
    val onScreen = lines.map { Triple(it, it.top - scroll, it.bottom - scroll) }
        .filter { (_, top, bottom) -> bottom > TOOLBAR_BOTTOM && top < NAV_TOP }
        .map { (line, top, bottom) ->
            val whole = top >= TOOLBAR_BOTTOM && bottom <= NAV_TOP
            ScreenLine(
                if (whole) line.text else line.text + "~cut",
                (line.left / SCALE).roundToInt(),
                (maxOf(top, TOOLBAR_BOTTOM) / SCALE).roundToInt(),
                (line.right / SCALE).roundToInt(),
                (minOf(bottom, NAV_TOP) / SCALE).roundToInt(),
            )
        }
    // A sliver of a few rows is nothing OCR could read.
    return (listOf(TITLE) + onScreen).filter { minOf(it.bottom, strip.bottom) - maxOf(it.top, strip.top) >= 6 }.map {
        if (it.top >= strip.top - 1 && it.bottom <= strip.bottom + 1) it
        else it.copy(text = it.text + "~cut", top = maxOf(it.top, strip.top), bottom = minOf(it.bottom, strip.bottom))
    }
}
