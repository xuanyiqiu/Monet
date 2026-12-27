package dev.monet.app.feature.lens.capture

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Process
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * On-device OCR. ML Kit's Chinese model also reads Latin script, so one recognizer covers
 * zh, es and en without shipping a second model.
 */
class ScreenTextRecognizer {
    // OCR takes every core it can get. Slightly below normal priority lets the app being scrolled
    // go first; a background priority could confine it to the small cores.
    private val thread = Executors.newSingleThreadExecutor { work ->
        Thread({
            Process.setThreadPriority(OCR_THREAD_PRIORITY)
            work.run()
        }, "monet-ocr")
    }

    // ML Kit may still hand over its clean-up after close(); run that on the caller instead of failing.
    private val executor = Executor { work ->
        try {
            thread.execute(work)
        } catch (e: RejectedExecutionException) {
            work.run()
        }
    }
    private val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().setExecutor(executor).build())

    /**
     * Recognizes [bitmap]. The call does not return, even when cancelled, until ML Kit is done with
     * the bitmap, so a caller may recycle it right after. A result that arrives after cancellation
     * is dropped by throwing the cancellation.
     */
    suspend fun recognize(bitmap: Bitmap): List<ScreenLine> {
        val lines = process(bitmap)
        currentCoroutineContext().ensureActive()
        return lines
    }

    /**
     * Recognizes only the rows of [strips], in one call, returning lines in the coordinates of
     * [frame]. Several strips are stacked into one picture on their own background colour. Unlike
     * [recognize] with a bitmap it returns what it found even if the caller was cancelled meanwhile.
     * [frame] may be recycled once this returns.
     */
    suspend fun recognizeRows(frame: Bitmap, strips: List<Strip>): List<ScreenLine> {
        val placed = stack(strips)
        val single = strips.singleOrNull()
        if (single != null) {
            // ML Kit refuses slivers; the caller drops the lines centred outside the strip.
            val height = single.height.coerceAtLeast(MIN_CROP_HEIGHT).coerceAtMost(frame.height)
            val top = (single.top - (height - single.height) / 2).coerceIn(0, frame.height - height)
            val crop = Bitmap.createBitmap(frame, 0, top, frame.width, height)
            try {
                return process(crop).map { it.copy(top = it.top + top, bottom = it.bottom + top) }
            } finally {
                // A crop of the whole frame is the frame itself, which belongs to the caller.
                if (crop !== frame) crop.recycle()
            }
        }
        val height = (placed.last().at + placed.last().strip.height).coerceAtLeast(MIN_CROP_HEIGHT)
        val stacked = Bitmap.createBitmap(frame.width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(stacked)
            val fill = Paint()
            placed.forEach { (strip, at) ->
                // The strip and the seam below it take the colour found in the strip's blank margin.
                fill.color = frame.getPixel(1, strip.top)
                canvas.drawRect(0f, at.toFloat(), frame.width.toFloat(), (at + strip.height + SEAM).toFloat(), fill)
                canvas.drawBitmap(frame, Rect(0, strip.top, frame.width, strip.bottom), Rect(0, at, frame.width, at + strip.height), null)
            }
            return unstack(process(stacked), placed)
        } finally {
            stacked.recycle()
        }
    }

    private suspend fun process(bitmap: Bitmap): List<ScreenLine> {
        val task = recognizer.process(InputImage.fromBitmap(bitmap, 0))
        return withContext(NonCancellable) {
            suspendCoroutine { cont ->
                val executor = Dispatchers.Default.asExecutor()
                task.addOnSuccessListener(executor) { result ->
                    val mapped = result.textBlocks
                        .flatMap { it.lines }
                        .mapNotNull { line ->
                            val box = line.boundingBox ?: return@mapNotNull null
                            ScreenLine(line.text, box.left, box.top, box.right, box.bottom)
                        }
                    cont.resume(mapped)
                }
                task.addOnFailureListener(executor) { cont.resumeWithException(it) }
            }
        }
    }

    fun close() {
        recognizer.close()
        thread.shutdown()
    }

    private companion object {
        const val OCR_THREAD_PRIORITY = Process.THREAD_PRIORITY_DEFAULT + 3 * Process.THREAD_PRIORITY_LESS_FAVORABLE
        const val MIN_CROP_HEIGHT = 64
    }
}
