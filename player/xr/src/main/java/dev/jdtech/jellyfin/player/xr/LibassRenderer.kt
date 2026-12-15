package dev.jdtech.jellyfin.player.xr

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import java.nio.ByteBuffer
import timber.log.Timber

/**
 * Result of a single subtitle render call.
 *
 * @param hasContent true if there are visible subtitles at this timestamp.
 *   When false, the caller MUST remove the subtitle SpatialPanel from the
 *   Subspace composition to avoid blocking raycasts (XR-critical).
 * @param bitmap the composited ARGB_8888 subtitle overlay, or null if unchanged / empty.
 * @param dirtyX/dirtyY/dirtyW/dirtyH bounding box of changed pixels (for partial update optimization).
 */
data class RenderResult(
    val hasContent: Boolean,
    val bitmap: Bitmap? = null,
    val dirtyX: Int = 0,
    val dirtyY: Int = 0,
    val dirtyW: Int = 0,
    val dirtyH: Int = 0,
)

/**
 * Kotlin bridge to the native libass subtitle renderer.
 * All native calls are dispatched to a single background thread (`"libass-renderer"`) in FIFO order.
 *
 * Supports two output paths:
 * - Direct surface output via [SubtitleSurfacePresenter] (primary XR path): blits directly into the
 *   transparent `SurfaceEntity` on the worker thread without publishing Compose `Bitmap`s.
 * - Emergency fallback 3-slot `Bitmap` ring (when no presenter is attached): writes each new frame
 *   to the next ring slot instead of mutating the previous frame's `Bitmap` in place.
 */
class LibassRenderer(
    private var width: Int,
    private var height: Int,
) {
    companion object {
        private const val FALLBACK_BITMAP_POOL_SIZE = 3
        private var libraryLoaded = false

        fun isAvailable(): Boolean {
            if (libraryLoaded) return true
            return try {
                System.loadLibrary("ass_jni")
                libraryLoaded = true
                true
            } catch (e: UnsatisfiedLinkError) {
                false
            }
        }
    }

    private var nativeCtx: Long = 0L
    private val thread = HandlerThread("libass-renderer").also { it.start() }
    private val handler = Handler(thread.looper)
    internal val workerHandler: Handler
        get() = handler
    @Volatile private var destroyed = false

    @Volatile var renderWidth: Int = width
        private set
    @Volatile var renderHeight: Int = height
        private set

    // Single-writer presenter when rendering directly onto a transparent SurfaceEntity.
    // Mutated on the worker thread via setSurfacePresenter(); surfaceOutputActive reflects the
    // latest desired mode for non-blocking caller checks.
    private var surfacePresenter: SubtitleSurfacePresenter? = null
    @Volatile var surfaceOutputActive: Boolean = false
        private set

    // Thread-private bitmap reused exclusively on "libass-renderer" for direct-surface blits.
    private var directBitmap: Bitmap? = null

    // 3-slot ring buffer used strictly in emergency Compose SpatialPanel fallback mode so each
    // frame writes to a distinct slot rather than mutating the previous frame's Bitmap in place.
    // Never call Bitmap.recycle() eagerly: Compose/RenderThread may still sample a prior slot.
    private val fallbackBitmapPool = arrayOfNulls<Bitmap>(FALLBACK_BITMAP_POOL_SIZE)
    private var fallbackPoolIndex: Int = 0

    // Track whether the last render had content.
    @Volatile var hasActiveSubtitles: Boolean = false
        private set

    private fun postWork(name: String, block: () -> Unit): Boolean {
        if (destroyed) return false
        val posted =
            handler.post {
                if (destroyed) return@post
                block()
            }
        if (!posted) {
            Timber.w("%s: skipped because renderer thread is unavailable", name)
        }
        return posted
    }

    fun init() {
        if (!isAvailable() || destroyed) return
        Timber.i("init: %dx%d", width, height)
        postWork("init") {
            nativeCtx = nativeInit(width, height)
            Timber.i("init: nativeCtx=%d", nativeCtx)
            if (nativeCtx != 0L) registerSystemFonts()
        }
    }

    /**
     * Register every TTF/OTF/TTC under /system/fonts/ with libass. Without this,
     * `Fontname:` directives in ASS styles resolve only to the single fallback font
     * we passed to ass_set_fonts — every anime renders in Noto CJK regardless of
     * the author's intent. MKV-embedded fonts are registered later in
     * LibassTextRenderer.ensureFontsLoaded(); those take priority automatically
     * because libass matches by family name.
     */
    private fun registerSystemFonts() {
        val dir = java.io.File("/system/fonts")
        val files = dir.listFiles { f ->
            val lower = f.name.lowercase()
            lower.endsWith(".ttf") || lower.endsWith(".otf") || lower.endsWith(".ttc")
        } ?: return
        var ok = 0
        var bytes = 0L
        for (file in files) {
            runCatching {
                val data = file.readBytes()
                nativeAddFont(nativeCtx, file.nameWithoutExtension, data)
                ok++
                bytes += data.size
            }.onFailure {
                Timber.w(it, "registerSystemFonts: failed %s", file.name)
            }
        }
        Timber.i("registerSystemFonts: registered %d fonts (%d KB)", ok, bytes / 1024)
    }

    /**
     * Register an embedded font (from MKV attachments) BEFORE loading the track.
     */
    fun addFont(name: String, data: ByteArray) {
        postWork("addFont") {
            if (nativeCtx != 0L) nativeAddFont(nativeCtx, name, data)
        }
    }

    /**
     * Load the ASS header (codec private / initialization data).
     * Call this after addFont() calls are complete.
     */
    fun setTrackData(codecPrivate: ByteArray) {
        postWork("setTrackData") {
            if (nativeCtx != 0L) nativeSetTrackData(nativeCtx, codecPrivate)
        }
    }

    /**
     * Replace the current track by parsing the ASS file at [filePath] natively.
     * Libass reads and parses the file in a single C call using stdio — no Java
     * heap pressure for strings/events regardless of file size. Used by
     * [StreamingAssSubtitleSource] for full-typesetting ASS tracks that would
     * otherwise take minutes to dispatch event-by-event through JNI.
     */
    fun loadAssFile(filePath: String) {
        postWork("loadAssFile") {
            if (nativeCtx != 0L) nativeLoadAssFile(nativeCtx, filePath)
        }
    }

    /**
     * Feed a subtitle event (dialogue chunk) with its timing.
     */
    fun processChunk(data: ByteArray, startTimeMs: Long, durationMs: Long) {
        postWork("processChunk") {
            if (nativeCtx != 0L) nativeProcessChunk(nativeCtx, data, startTimeMs, durationMs)
        }
    }

    /**
     * Clear libass internal caches. MUST be called on seek to prevent
     * ghost subtitles or missed events after large time jumps.
     */
    fun clearCache() {
        postWork("clearCache") {
            if (nativeCtx != 0L) nativeClearCache(nativeCtx)
        }
    }

    /**
     * Attaches or detaches the single-writer [SubtitleSurfacePresenter].
     *
     * Because `libass_jni.c` returns `NULL` on unchanged timestamps (`changed == 0 &&
     * has_cached_frame == 1`), attaching a new presenter immediately re-blits the current native
     * pixel buffer when subtitles are active, and detaching back to emergency fallback immediately
     * publishes the current buffer into the 3-slot fallback ring — never invoking `clearCache()`
     * (which flushes active ASS events).
     */
    internal fun setSurfacePresenter(presenter: SubtitleSurfacePresenter?) {
        if (destroyed) return
        surfaceOutputActive = presenter != null
        postWork("setSurfacePresenter") {
            surfacePresenter = presenter
            if (hasActiveSubtitles && nativeCtx != 0L) {
                val buffer = nativeGetBuffer(nativeCtx)
                if (buffer != null) {
                    buffer.rewind()
                    if (presenter != null) {
                        val bmp = acquireDirectBitmap()
                        bmp.copyPixelsFromBuffer(buffer)
                        presenter.presentBitmapOnWorker(bmp)
                        lastResult = RenderResult(hasContent = true, bitmap = null)
                    } else {
                        val bmp = acquireNextFallbackBitmap()
                        bmp.copyPixelsFromBuffer(buffer)
                        lastResult = RenderResult(hasContent = true, bitmap = bmp)
                    }
                }
            } else if (presenter != null) {
                presenter.clearOnWorker(force = true)
            }
        }
    }

    /**
     * Update render resolution and storage size.
     * @param newWidth pixel width of the raster subtitle buffer.
     * @param newHeight pixel height of the raster subtitle buffer.
     * @param storageW display pixel width of the video (for exact ASS coordinate placement).
     * @param storageH display pixel height of the video.
     */
    fun resize(newWidth: Int, newHeight: Int, storageW: Int = 0, storageH: Int = 0) {
        if (destroyed) return
        val safeW = newWidth.coerceAtLeast(1)
        val safeH = newHeight.coerceAtLeast(1)
        Timber.d("subtitle: resize %dx%d → %dx%d storage=%dx%d", width, height, safeW, safeH, storageW, storageH)
        postWork("resize") {
            if (width == safeW && height == safeH && storageW == 0 && storageH == 0) return@postWork
            width = safeW
            height = safeH
            renderWidth = safeW
            renderHeight = safeH
            if (nativeCtx != 0L) nativeResize(nativeCtx, safeW, safeH, storageW, storageH)
            directBitmap = null
            fallbackBitmapPool.fill(null)
            fallbackPoolIndex = 0
        }
    }

    /**
     * Set the default font family for libass (used when the requested font is missing).
     * e.g. "Roboto", "Noto Sans Arabic", etc.
     */
    fun setDefaultFamily(family: String) {
        postWork("setDefaultFamily") {
            if (nativeCtx != 0L) nativeSetDefaultFamily(nativeCtx, family)
        }
    }

    private fun acquireDirectBitmap(): Bitmap {
        val existing = directBitmap
        if (existing != null && existing.width == width && existing.height == height) {
            return existing
        }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            it.setHasAlpha(true)
            directBitmap = it
        }
    }

    private fun acquireNextFallbackBitmap(): Bitmap {
        val slot = fallbackPoolIndex
        fallbackPoolIndex = (fallbackPoolIndex + 1) % FALLBACK_BITMAP_POOL_SIZE
        val existing = fallbackBitmapPool[slot]
        if (existing != null && existing.width == width && existing.height == height) {
            return existing
        }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            it.setHasAlpha(true)
            fallbackBitmapPool[slot] = it
        }
    }

    // Latest async render output. Updated by the renderer thread, read by callers on
    // the UI thread. @Volatile gives a torn-free reference read across threads.
    @Volatile private var lastResult: RenderResult = RenderResult(hasContent = false)
    // Single-slot dedup: if a render is already in flight, skip posting another. Without
    // this, heavy karaoke frames (50–70 ms native) queue up faster than they complete
    // and the handler backlog grows unboundedly.
    @Volatile private var renderInFlight: Boolean = false

    /**
     * Request a subtitle frame render at the given playback time.
     *
     * Non-blocking: posts work in FIFO order to the renderer thread (so lifecycle commands like
     * `setSurfacePresenter` and `resize` are never overtaken) and returns the most recently
     * completed frame.
     */
    fun renderFrame(timeMs: Long): RenderResult {
        if (destroyed) return RenderResult(hasContent = false)
        if (!renderInFlight) {
            renderInFlight = true
            val posted = handler.post {
                try {
                    if (destroyed || nativeCtx == 0L) return@post
                    val nativeResult = nativeRenderFrame(nativeCtx, timeMs) ?: return@post
                    val hasContent = nativeResult[0] != 0
                    val hadContent = hasActiveSubtitles
                    hasActiveSubtitles = hasContent
                    val activePresenter = surfacePresenter
                    if (!hasContent) {
                        if (activePresenter != null && hadContent) {
                            activePresenter.clearOnWorker()
                        }
                        lastResult = RenderResult(hasContent = false, bitmap = null)
                        return@post
                    }
                    val buffer = nativeGetBuffer(nativeCtx) ?: return@post
                    buffer.rewind()
                    if (activePresenter != null) {
                        val bitmap = acquireDirectBitmap()
                        bitmap.copyPixelsFromBuffer(buffer)
                        activePresenter.presentBitmapOnWorker(bitmap)
                        lastResult = RenderResult(
                            hasContent = true,
                            bitmap = null,
                            dirtyX = nativeResult[1],
                            dirtyY = nativeResult[2],
                            dirtyW = nativeResult[3],
                            dirtyH = nativeResult[4],
                        )
                    } else {
                        val bitmap = acquireNextFallbackBitmap()
                        bitmap.copyPixelsFromBuffer(buffer)
                        lastResult = RenderResult(
                            hasContent = true,
                            bitmap = bitmap,
                            dirtyX = nativeResult[1],
                            dirtyY = nativeResult[2],
                            dirtyW = nativeResult[3],
                            dirtyH = nativeResult[4],
                        )
                    }
                } finally {
                    renderInFlight = false
                }
            }
            if (!posted) {
                renderInFlight = false
                Timber.w("renderFrame: skipped because renderer thread is unavailable")
            }
        }
        return lastResult
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        surfaceOutputActive = false
        hasActiveSubtitles = false
        val posted =
            handler.post {
                surfacePresenter = null
                directBitmap = null
                fallbackBitmapPool.fill(null)
                if (nativeCtx != 0L) {
                    nativeDestroy(nativeCtx)
                    nativeCtx = 0L
                }
                thread.quitSafely()
            }
        if (!posted) {
            Timber.w("destroy: renderer thread already unavailable; destroying context on caller thread")
            surfacePresenter = null
            directBitmap = null
            fallbackBitmapPool.fill(null)
            if (nativeCtx != 0L) {
                nativeDestroy(nativeCtx)
                nativeCtx = 0L
            }
            thread.quitSafely()
        }
    }

    // --- Native methods ---
    private external fun nativeInit(width: Int, height: Int): Long
    private external fun nativeSetTrackData(ctx: Long, codecPrivate: ByteArray)
    private external fun nativeLoadAssFile(ctx: Long, filePath: String)
    private external fun nativeProcessChunk(ctx: Long, data: ByteArray, startMs: Long, durationMs: Long)
    // Returns [hasContent, dirtyX, dirtyY, dirtyW, dirtyH] or null on error
    private external fun nativeRenderFrame(ctx: Long, timeMs: Long): IntArray?
    private external fun nativeGetBuffer(ctx: Long): ByteBuffer?
    private external fun nativeAddFont(ctx: Long, name: String, data: ByteArray)
    private external fun nativeSetDefaultFamily(ctx: Long, family: String)
    private external fun nativeResize(ctx: Long, width: Int, height: Int, storageW: Int, storageH: Int)
    private external fun nativeClearCache(ctx: Long)
    private external fun nativeDestroy(ctx: Long)
}
