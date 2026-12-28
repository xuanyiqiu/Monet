package dev.monet.app.feature.lens

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.View
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Returns once what was just changed in our windows has been laid out and drawn, with the time of
 * that (System.nanoTime). Two frames pass first, for Compose to recompose and the windows to be
 * resized or hidden; then, when [view] is on screen, one more of its frames is submitted, so that the
 * screen is composed again after this moment even if nothing else changes. Never returns if that
 * frame is never drawn: the caller sets the limit. Call on the main thread.
 */
internal suspend fun awaitWindowsDrawn(view: View?): Long = suspendCancellableCoroutine { waiting ->
    val main = Handler(Looper.getMainLooper())
    val choreographer = Choreographer.getInstance()
    fun done(at: Long) {
        if (waiting.isActive) waiting.resume(at)
    }
    choreographer.postFrameCallback {
        choreographer.postFrameCallback {
            if (Build.VERSION.SDK_INT >= 29 && view != null && view.isShown && view.isHardwareAccelerated) {
                view.viewTreeObserver.registerFrameCommitCallback {
                    // Runs on the render thread.
                    val at = System.nanoTime()
                    main.post { done(at) }
                }
                view.invalidate()
            } else {
                // After this frame's layout has run.
                main.post { done(System.nanoTime()) }
            }
        }
    }
}
