package dev.monet.app.feature.lens.capture

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Width the screen is mirrored at: OCR does not need more, and every pixel costs on each frame. */
const val CAPTURE_TARGET_WIDTH = 720

/**
 * The size the screen is mirrored and recognized at ([width] x [height]) next to the real display
 * size. Everything outside the capture pipeline (grouping, highlights, windows, exclusions) works in
 * screen pixels, so boxes found on a frame go through [toScreen] once, right after OCR.
 */
data class CaptureSize(val width: Int, val height: Int, val screenWidth: Int, val screenHeight: Int) {
    val scaleX: Float get() = screenWidth.toFloat() / width
    val scaleY: Float get() = screenHeight.toFloat() / height

    /** True when the frame is the screen itself, so no mapping is needed. */
    val isIdentity: Boolean get() = width == screenWidth && height == screenHeight

    /** Density for the virtual display: it stays proportional to the size, so the layout is unchanged. */
    fun densityDpi(screenDensityDpi: Int): Int = max(1, (screenDensityDpi * width.toFloat() / screenWidth).roundToInt())

    fun toScreen(line: ScreenLine): ScreenLine = if (isIdentity) line else ScreenLine(
        line.text,
        (line.left * scaleX).roundToInt().coerceIn(0, screenWidth),
        (line.top * scaleY).roundToInt().coerceIn(0, screenHeight),
        (line.right * scaleX).roundToInt().coerceIn(0, screenWidth),
        (line.bottom * scaleY).roundToInt().coerceIn(0, screenHeight),
    )

    fun toScreen(lines: List<ScreenLine>): List<ScreenLine> = if (isIdentity) lines else lines.map(::toScreen)
}

/** Capture size for a screen: [targetWidth] wide, same aspect, never larger than the screen. */
fun captureSizeFor(screenWidth: Int, screenHeight: Int, targetWidth: Int = CAPTURE_TARGET_WIDTH): CaptureSize {
    val w = max(1, screenWidth)
    val h = max(1, screenHeight)
    val width = min(w, targetWidth)
    val height = if (width == w) h else max(1, (h.toLong() * width / w.toDouble()).roundToInt())
    return CaptureSize(width, height, w, h)
}
