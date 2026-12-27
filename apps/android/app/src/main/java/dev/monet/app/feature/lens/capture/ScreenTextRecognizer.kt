package dev.monet.app.feature.lens.capture

import android.graphics.Bitmap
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
        val task = recognizer.process(InputImage.fromBitmap(bitmap, 0))
        val lines = withContext(NonCancellable) {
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
        currentCoroutineContext().ensureActive()
        return lines
    }

    /**
     * Recognizes only the rows of [strip], returning lines in the coordinates of [frame]. The crop
     * is made at least [MIN_CROP_HEIGHT] tall (ML Kit refuses slivers), so a caller drops the lines
     * centred outside the strip. [frame] may be recycled once this returns.
     */
    suspend fun recognize(frame: Bitmap, strip: Strip): List<ScreenLine> {
        val height = strip.height.coerceAtLeast(MIN_CROP_HEIGHT).coerceAtMost(frame.height)
        val top = (strip.top - (height - strip.height) / 2).coerceIn(0, frame.height - height)
        val crop = Bitmap.createBitmap(frame, 0, top, frame.width, height)
        try {
            return recognize(crop).map { it.copy(top = it.top + top, bottom = it.bottom + top) }
        } finally {
            // A crop of the whole frame is the frame itself, which belongs to the caller.
            if (crop !== frame) crop.recycle()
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
