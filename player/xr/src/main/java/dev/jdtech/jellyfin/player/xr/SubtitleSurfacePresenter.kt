package dev.jdtech.jellyfin.player.xr

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import dev.jdtech.jellyfin.player.core.subtitles.SubtitleSurfaceSink
import timber.log.Timber

/**
 * Low-level [Surface] blitting strategy used by [SubtitleSurfacePresenter].
 * Abstracted so JVM unit tests can verify single-writer ordering and circuit-breaker behavior
 * without a hardware compositor.
 */
interface SubtitleSurfaceCanvasWriter {
    fun isSurfaceValid(surface: Surface): Boolean
    fun blitBitmap(surface: Surface, bitmap: Bitmap)
    fun clear(surface: Surface)
}

/**
 * Default CPU [Surface.lockCanvas] writer: uses one consistent producer API (`NATIVE_WINDOW_API_CPU`)
 * on a single owner thread, avoiding cross-thread HWUI EGL context hazards and in-place
 * `lockHardwareCanvas() -> lockCanvas(null)` producer clashes.
 */
object CpuSubtitleSurfaceCanvasWriter : SubtitleSurfaceCanvasWriter {
    private val blitPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    override fun isSurfaceValid(surface: Surface): Boolean = surface.isValid

    override fun blitBitmap(surface: Surface, bitmap: Bitmap) {
        val canvas = surface.lockCanvas(null)
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val dst = Rect(0, 0, canvas.width, canvas.height)
            canvas.drawBitmap(bitmap, null, dst, blitPaint)
        } finally {
            surface.unlockCanvasAndPost(canvas)
        }
    }

    override fun clear(surface: Surface) {
        val canvas = surface.lockCanvas(null)
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        } finally {
            surface.unlockCanvasAndPost(canvas)
        }
    }
}

/**
 * Single-writer owner of a transparent subtitle [SurfaceEntity]'s [Surface].
 *
 * All writes from both [LibassRenderer] (direct worker-thread calls) and [XrSurfaceCueRenderer]
 * (async main-thread bitmap posts) serialize through one worker queue (`libassRenderer.workerHandler`
 * when available, or a dedicated single-thread [HandlerThread] for 3D stereo / no-libass playback).
 *
 * A narrow `surfaceLock` wraps only the short (< 2 ms) lock/draw/unlock critical section and
 * surface detach, so [detachSurface] completes deterministically without waiting behind slow
 * `libass` native rendering.
 */
class SubtitleSurfacePresenter(
    private val postToWorker: (() -> Unit) -> Boolean,
    private val ownsWorkerThread: Boolean = false,
    private val quitWorkerThread: () -> Unit = {},
    private val canvasWriter: SubtitleSurfaceCanvasWriter = CpuSubtitleSurfaceCanvasWriter,
    private val dispatchErrorToMain: (() -> Unit) -> Unit = { block ->
        val mainLooper = Looper.getMainLooper()
        if (mainLooper != null && Looper.myLooper() != mainLooper) {
            Handler(mainLooper).post(block)
        } else {
            block()
        }
    },
    private val maxConsecutiveFailures: Int = DEFAULT_MAX_CONSECUTIVE_FAILURES,
) : SubtitleSurfaceSink {
    companion object {
        const val DEFAULT_MAX_CONSECUTIVE_FAILURES = 3

        fun create(
            sharedWorkerHandler: Handler? = null,
            canvasWriter: SubtitleSurfaceCanvasWriter = CpuSubtitleSurfaceCanvasWriter,
        ): SubtitleSurfacePresenter {
            if (sharedWorkerHandler != null) {
                return SubtitleSurfacePresenter(
                    postToWorker = { block -> sharedWorkerHandler.post(block) },
                    ownsWorkerThread = false,
                    canvasWriter = canvasWriter,
                )
            }
            val thread = HandlerThread("xr-subtitle-presenter").also { it.start() }
            val handler = Handler(thread.looper)
            return SubtitleSurfacePresenter(
                postToWorker = { block -> handler.post(block) },
                ownsWorkerThread = true,
                quitWorkerThread = { thread.quitSafely() },
                canvasWriter = canvasWriter,
            )
        }
    }

    private val surfaceLock = Any()
    @Volatile private var activeSurface: Surface? = null
    @Volatile private var onSurfaceError: ((Throwable) -> Unit)? = null
    @Volatile private var released: Boolean = false
    private var consecutiveFailures: Int = 0
    private var lastFrameHadContent: Boolean = false

    val hasAttachedSurface: Boolean
        get() = activeSurface != null && !released

    /**
     * Attaches [surface] as the presentation target and resets the transient failure counter.
     * Clears the newly attached surface to transparent on the worker thread so no stale pixels appear.
     */
    fun attachSurface(surface: Surface, onError: (Throwable) -> Unit) {
        if (released) return
        synchronized(surfaceLock) {
            activeSurface = surface
            onSurfaceError = onError
            consecutiveFailures = 0
            lastFrameHadContent = false
        }
        postToWorker {
            if (!released) {
                clearOnWorker(force = true)
            }
        }
    }

    /**
     * Detaches the active [Surface] synchronously under the narrow `surfaceLock` (< 2 ms) so no
     * further `lockCanvas`/`unlockCanvasAndPost` calls can run after this method returns.
     */
    fun detachSurface() {
        synchronized(surfaceLock) {
            activeSurface = null
            onSurfaceError = null
            consecutiveFailures = 0
            lastFrameHadContent = false
        }
    }

    /**
     * Called directly on the single worker thread by [LibassRenderer] after copying a frame.
     */
    override fun presentBitmapOnWorker(bitmap: Bitmap) {
        if (released) return
        var errorToReport: Throwable? = null
        var callbackToReport: ((Throwable) -> Unit)? = null

        synchronized(surfaceLock) {
            val surface = activeSurface ?: return
            if (!canvasWriter.isSurfaceValid(surface)) {
                Timber.v("XR_SUBTITLE: skipping blit while Surface is not valid")
                return
            }
            try {
                canvasWriter.blitBitmap(surface, bitmap)
                consecutiveFailures = 0
                lastFrameHadContent = true
            } catch (t: Throwable) {
                consecutiveFailures++
                Timber.w(
                    t,
                    "XR_SUBTITLE: Surface blit failed (%d/%d)",
                    consecutiveFailures,
                    maxConsecutiveFailures,
                )
                if (consecutiveFailures >= maxConsecutiveFailures) {
                    callbackToReport = onSurfaceError
                    errorToReport = t
                    activeSurface = null
                    onSurfaceError = null
                    lastFrameHadContent = false
                }
            }
        }

        val err = errorToReport
        val cb = callbackToReport
        if (err != null && cb != null) {
            dispatchErrorToMain { cb(err) }
        }
    }

    /**
     * Called directly on the single worker thread to clear the surface to transparent.
     * When [force] is false, skips redundant clears if the surface is already cleared.
     */
    override fun clearOnWorker(force: Boolean) {
        if (released) return
        var errorToReport: Throwable? = null
        var callbackToReport: ((Throwable) -> Unit)? = null

        synchronized(surfaceLock) {
            val surface = activeSurface ?: return
            if (!force && !lastFrameHadContent) return
            if (!canvasWriter.isSurfaceValid(surface)) {
                Timber.v("XR_SUBTITLE: skipping clear while Surface is not valid")
                return
            }
            try {
                canvasWriter.clear(surface)
                consecutiveFailures = 0
                lastFrameHadContent = false
            } catch (t: Throwable) {
                consecutiveFailures++
                Timber.w(
                    t,
                    "XR_SUBTITLE: Surface clear failed (%d/%d)",
                    consecutiveFailures,
                    maxConsecutiveFailures,
                )
                if (consecutiveFailures >= maxConsecutiveFailures) {
                    callbackToReport = onSurfaceError
                    errorToReport = t
                    activeSurface = null
                    onSurfaceError = null
                    lastFrameHadContent = false
                }
            }
        }

        val err = errorToReport
        val cb = callbackToReport
        if (err != null && cb != null) {
            dispatchErrorToMain { cb(err) }
        }
    }

    /**
     * Posts a main-thread rendered software [Bitmap] (e.g., from [XrSurfaceCueRenderer]) onto the
     * single writer thread for presentation.
     */
    fun presentBitmapAsync(bitmap: Bitmap) {
        if (released || activeSurface == null) return
        postToWorker {
            if (!released) {
                presentBitmapOnWorker(bitmap)
            }
        }
    }

    /**
     * Posts an async clear onto the single writer thread.
     */
    fun clearAsync(force: Boolean = false) {
        if (released || activeSurface == null) return
        postToWorker {
            if (!released) {
                clearOnWorker(force = force)
            }
        }
    }

    /**
     * Detaches the active surface and shuts down the worker thread if owned by this presenter.
     */
    fun release() {
        if (released) return
        released = true
        detachSurface()
        if (ownsWorkerThread) {
            quitWorkerThread()
        }
    }
}
