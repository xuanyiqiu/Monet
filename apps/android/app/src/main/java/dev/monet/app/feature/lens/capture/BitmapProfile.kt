package dev.monet.app.feature.lens.capture

import android.graphics.Bitmap

private const val ROWS_PER_READ = 32

/** The [FrameProfile] of a frame. Call it off the main thread. */
fun profileOf(frame: Bitmap): FrameProfile {
    val width = frame.width
    val builder = FrameProfile.Builder(width, frame.height)
    val pixels = IntArray(width * ROWS_PER_READ)
    var top = 0
    while (top < frame.height) {
        val rows = minOf(ROWS_PER_READ, frame.height - top)
        frame.getPixels(pixels, 0, width, 0, top, width, rows)
        for (row in 0 until rows) builder.addArgbRow(top + row, pixels, row * width)
        top += rows
    }
    return builder.build()
}
