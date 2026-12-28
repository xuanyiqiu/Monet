package dev.monet.app.feature.lens.capture

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import dev.monet.app.R
import dev.monet.app.core.ui.UiText
import dev.monet.app.core.ui.uiText

/** What the reading band steps over: one text block (a paragraph, a chat message, a caption). */
data class ReadingUnit(
    val id: String,
    val text: String,
    val bounds: SelRect,
    /** Number of OCR lines in the block. */
    val lineCount: Int,
)

fun buildReadingUnits(blocks: List<TextBlock>): List<ReadingUnit> =
    blocks.mapIndexed { i, b ->
        ReadingUnit("u$i", b.text, SelRect(b.left, b.top, b.right, b.bottom), b.lines.size)
    }

/** A pass over the screen: [linesPerStep] units are active at a time, earlier ones count as read. */
data class ReadingSession(
    val units: List<ReadingUnit>,
    val linesPerStep: Int,
    val index: Int = 0,
) {
    init {
        require(linesPerStep >= 1) { "linesPerStep must be at least 1" }
    }

    val end: Int get() = min(index + linesPerStep, units.size)
    val active: List<ReadingUnit> get() = units.subList(min(index, units.size), end)
    val read: List<ReadingUnit> get() = units.subList(0, min(index, units.size))
    val hasPrev: Boolean get() = index > 0
    val hasNext: Boolean get() = end < units.size

    /** The units after the active ones, for prefetching the next translation. */
    fun upcoming(count: Int = linesPerStep): List<ReadingUnit> = units.subList(end, min(end + count, units.size))

    fun next(): ReadingSession = if (hasNext) copy(index = end) else this
    fun prev(): ReadingSession = if (hasPrev) copy(index = max(0, index - linesPerStep)) else this

    /** Changing the step size keeps the band where it is. */
    fun withLinesPerStep(n: Int): ReadingSession = copy(linesPerStep = n.coerceAtLeast(1))

    val label: UiText
        get() = when {
            units.isEmpty() -> uiText(R.string.lens_reading_nothing)
            // After a scroll that showed nothing new, the band waits past the last unit.
            active.isEmpty() -> uiText(R.string.lens_reading_all_read)
            end - index <= 1 -> uiText(R.string.lens_reading_position, index + 1, units.size)
            else -> uiText(R.string.lens_reading_range, index + 1, end, units.size)
        }
}

// ---- Contrast helpers ------------------------------------------------------------------------

private fun channel(c: Int, shift: Int): Double {
    val v = ((c shr shift) and 0xFF) / 255.0
    return if (v <= 0.03928) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
}

/** WCAG relative luminance of an ARGB color (alpha ignored). */
fun relativeLuminance(argb: Int): Double =
    0.2126 * channel(argb, 16) + 0.7152 * channel(argb, 8) + 0.0722 * channel(argb, 0)

fun contrastRatio(a: Int, b: Int): Double {
    val la = relativeLuminance(a)
    val lb = relativeLuminance(b)
    return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
}

const val INK_LIGHT_THEME = 0xFF1B1A17.toInt()
const val PAPER_LIGHT_THEME = 0xFFF7F4EE.toInt()

// ---- Following a page that scrolls ----------------------------------------------------------

/** "All" in the lines-per-step setting: one step covers everything on screen. */
const val LINES_ALL = 1_000

/** Text reduced to what survives OCR jitter between two captures of the same line. */
fun matchKey(text: String): String = text.filter { it.isLetterOrDigit() }.lowercase()

/** Remembers what the user has already read, so a re-read after a scroll can skip it. */
class ReadHistory(private val capacity: Int = 400) {
    private val seen = LinkedHashSet<String>()

    fun mark(units: List<ReadingUnit>) {
        units.forEach { unit ->
            val key = matchKey(unit.text)
            if (key.isNotEmpty()) {
                seen.remove(key)
                seen.add(key)
            }
        }
        while (seen.size > capacity) seen.remove(seen.first())
    }

    operator fun contains(unit: ReadingUnit): Boolean = matchKey(unit.text) in seen

    fun clear() = seen.clear()

    /**
     * Records what [session] has shown before the page is read again: every unit the band has
     * passed, plus the active ones when the band had reached the bottom (the user scrolled on).
     */
    fun markFrom(session: ReadingSession) {
        mark(session.read)
        if (!session.hasNext) mark(session.active)
    }
}

/**
 * Where the band starts: the first unit not read yet (the end when all were read), passing over the ids in [skip]
 * (see [interfaceUnitIds]). Skipped units stay in the session, so Previous still reaches them.
 */
fun reanchorIndex(units: List<ReadingUnit>, history: ReadHistory, skip: Set<String> = emptySet()): Int {
    val index = units.indexOfFirst { it.id !in skip && it !in history }
    return if (index < 0) units.size else index
}

/** Two readings of a line may differ a little; this much of their letter pairs must be shared. */
private const val SAME_TEXT_SIMILARITY = 0.6f

/**
 * Where a page read again without having scrolled resumes: the first unit lying where [previous]
 * was (the first active one) and saying much the same. The units may have been grouped differently
 * and the OCR may read a letter differently. Null when there is none, as after a scroll.
 */
fun keptStep(previous: ReadingUnit, units: List<ReadingUnit>): Int? {
    val old = matchKey(previous.text)
    if (old.isEmpty()) return null
    val index = units.indexOfFirst { unit ->
        overlapsMostly(unit.bounds, previous.bounds) && saysMuchTheSame(matchKey(unit.text), old)
    }
    return index.takeIf { it >= 0 }
}

/**
 * What a page that did not scroll holds, when [read] could not see into [zones]: the units of
 * [previous] lying there stay, in place of whatever was made of what is left of them, in reading
 * order.
 */
fun keepHidden(previous: List<ReadingUnit>, read: List<ReadingUnit>, zones: List<SelRect>): List<ReadingUnit> {
    fun touches(a: SelRect, b: SelRect) = a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top
    val hidden = previous.filter { unit -> zones.any { touches(unit.bounds, it) } }
    if (hidden.isEmpty()) return read
    val merged = read.filterNot { unit -> hidden.any { overlapsMostly(unit.bounds, it.bounds) } }.toMutableList()
    for (unit in hidden) {
        val after = merged.indexOfFirst { it.bounds.top > unit.bounds.top }
        merged.add(if (after < 0) merged.size else after, unit)
    }
    return merged.mapIndexed { i, unit -> unit.copy(id = "u$i") }
}

/** Half of the smaller box lies in the other. */
private fun overlapsMostly(a: SelRect, b: SelRect): Boolean {
    val width = min(a.right, b.right) - max(a.left, b.left)
    val height = min(a.bottom, b.bottom) - max(a.top, b.top)
    if (width <= 0 || height <= 0) return false
    fun area(r: SelRect) = (r.right - r.left).toLong() * (r.bottom - r.top)
    return 2L * width * height >= min(area(a), area(b))
}

private fun saysMuchTheSame(a: String, b: String): Boolean {
    if (a.isEmpty()) return false
    // One holds the other when lines were grouped differently, or partly hidden.
    if (a in b || b in a) return true
    val first = a.windowed(2).toSet()
    val second = b.windowed(2).toSet()
    if (first.isEmpty() || second.isEmpty()) return false
    return 2f * first.count { it in second } / (first.size + second.size) >= SAME_TEXT_SIMILARITY
}

/** Drops text lines that sit under one of the Lens's own windows (the bubble, an open pill). */
fun excludeRegions(lines: List<ScreenLine>, regions: List<SelRect>): List<ScreenLine> =
    if (regions.isEmpty()) lines else lines.filterNot { line ->
        regions.any { r -> line.left < r.right && line.right > r.left && line.top < r.bottom && line.bottom > r.top }
    }

// ---- What is worth reading -----------------------------------------

private val URL_LIKE = Regex("""^(https?://)?[\w.-]+(:\d+)?(/\S*)?$""")

/**
 * False for screen furniture that OCR finds but nobody wants translated: address bars, bare
 * numbers, counters, clock times. A unit needs at least two letters and must not be a lone URL.
 */
fun isReadable(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.count { it.isLetter() } < 2) return false
    if (!trimmed.contains(' ') && trimmed.contains('.') && URL_LIKE.matches(trimmed) && trimmed.all { it.code < 0x2E80 }) return false
    return true
}
