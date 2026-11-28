package dev.monet.app.feature.lens.capture

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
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
    private val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())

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

    fun close() = recognizer.close()
}
