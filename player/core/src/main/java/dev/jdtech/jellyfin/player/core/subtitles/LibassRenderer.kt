package dev.jdtech.jellyfin.player.core.subtitles

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import androidx.core.graphics.createBitmap
import timber.log.Timber

/**
 * Result of a single subtitle render call.
 *
 * @param hasContent true if there are visible subtitles at this timestamp.
 * @param bitmap the composited ARGB_8888 subtitle overlay, or null when using a [SubtitleSurfaceSink]
 *   or when no content is visible.
 * @param dirtyX/dirtyY/dirtyW/dirtyH bounding box of changed pixels.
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
 * Single-writer bitmap sink implemented by XR's `SubtitleSurfacePresenter`.
 * Kept in `:player:core` so `:player:core` has zero dependency on AndroidX XR.
 */
interface SubtitleSurfaceSink {
    fun presentBitmapOnWorker(bitmap: Bitmap)
    fun clearOnWorker(force: Boolean = false)
}

/**
 * Kotlin bridge to the native libass subtitle renderer.
 * All native calls execute sequentially on a single background thread (`"libass-renderer"`).
 *
 * Renders directly into Android [Bitmap]s via `AndroidBitmap_lockPixels` (no intermediate
 * native `pixel_buffer`), writing either to a thread-private bitmap for [SubtitleSurfaceSink]
 * (XR primary path) or into a 3-slot `Bitmap` ring (Beam, TV, FCast, and XR fallback).
 */
class LibassRenderer(
    private var width: Int,
    private var height: Int,
) {
    companion object {
        const val EXPECTED_ABI_VERSION = 2
        private const val FALLBACK_BITMAP_POOL_SIZE = 3

        @Volatile private var availabilityChecked = false
        @Volatile private var libraryAvailable = false

        @JvmStatic
        private external fun nativeGetAbiVersion(): Int

        /**
         * Synchronously loads `libass_jni.so` and verifies ABI version parity.
         * Must be checked before constructing ExoPlayer so extraction transcoding and
         * `FallbackTextRenderer` stay consistent if the native library is missing or stale.
         */
        fun isAvailable(): Boolean {
            if (availabilityChecked) return libraryAvailable
            synchronized(this) {
                if (availabilityChecked) return libraryAvailable
                libraryAvailable =
                    try {
                        System.loadLibrary("ass_jni")
                        val abi = nativeGetAbiVersion()
                        if (abi != EXPECTED_ABI_VERSION) {
                            Timber.e(
                                "subtitle: libass_jni ABI mismatch expected=%d actual=%d — disabling libass",
                                EXPECTED_ABI_VERSION,
                                abi,
                            )
                            false
                        } else {
                            true
                        }
                    } catch (e: UnsatisfiedLinkError) {
                        Timber.w(e, "subtitle: libass_jni unavailable on this device")
                        false
                    }
                availabilityChecked = true
                return libraryAvailable
            }
        }
    }

    private var nativeCtx: Long = 0L
    private val thread = HandlerThread("libass-renderer").also { it.start() }
    private val handler = Handler(thread.looper)

    /** Public worker handler shared with XR's `SubtitleSurfacePresenter` for single-writer ordering. */
    val workerHandler: Handler
        get() = handler

    @Volatile private var destroyed = false

    @Volatile var renderWidth: Int = width
        private set

    @Volatile var renderHeight: Int = height
        private set

    private var surfaceSink: SubtitleSurfaceSink? = null

    @Volatile var surfaceOutputActive: Boolean = false
        private set

    // Thread-private bitmap reused exclusively on "libass-renderer" for direct-surface blits.
    private var directBitmap: Bitmap? = null

    // 3-slot ring buffer for Compose Canvas / Beam / TV / XR fallback so each changed frame
    // writes to a distinct slot without mutating a Bitmap Compose RenderThread may still sample.
    private val fallbackBitmapPool = arrayOfNulls<Bitmap>(FALLBACK_BITMAP_POOL_SIZE)
    private var fallbackPoolIndex: Int = 0

    @Volatile var hasActiveSubtitles: Boolean = false
        private set

    @Volatile var loadedFontCount: Int = 0
        private set

    @Volatile var loadedFontOrigin: String = "none"
        private set

    @Volatile private var latestFontEpoch: Long = 0L

    // Worker-thread state used for paused force-redraws without retaining a native pixel_buffer.
    private var lastRenderedTimeMs: Long = 0L
    private var hasRenderedOnce: Boolean = false
    private var activeDefaultFamily: String = "Roboto"
    private var activeLanguageTag: String = "en-US"

    @Volatile private var lastResult: RenderResult = RenderResult(hasContent = false)
    @Volatile private var renderInFlight: Boolean = false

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
        }
    }

    fun addFont(name: String, data: ByteArray) {
        postWork("addFont") {
            if (nativeCtx != 0L) nativeAddFont(nativeCtx, name, data)
        }
    }

    /**
     * Atomically replaces all episode embedded fonts on `"libass-renderer"` while preserving
     * lightweight Latin system weights and re-resolving script fallback via NDK `AFontMatcher`.
     * Stale epochs are dropped without touching the active track.
     */
    fun replaceEpisodeFonts(
        fontEpoch: Long,
        fonts: List<Pair<String, ByteArray>>,
        origin: String,
        defaultFamily: String? = null,
        languageTag: String? = null,
    ) {
        if (destroyed) return
        latestFontEpoch = maxOf(latestFontEpoch, fontEpoch)
        postWork("replaceEpisodeFonts") {
            if (nativeCtx == 0L || fontEpoch < latestFontEpoch) return@postWork
            nativeClearEpisodeFonts(nativeCtx)
            for ((name, data) in fonts) {
                nativeAddFont(nativeCtx, name, data)
            }
            if (!defaultFamily.isNullOrBlank()) activeDefaultFamily = defaultFamily
            if (!languageTag.isNullOrBlank()) activeLanguageTag = languageTag
            nativeReloadFonts(nativeCtx, activeDefaultFamily, activeLanguageTag)
            loadedFontCount = fonts.size
            loadedFontOrigin = origin
            Timber.i(
                "subtitle: applied %d episode fonts (epoch=%d origin=%s family=%s lang=%s)",
                fonts.size,
                fontEpoch,
                origin,
                activeDefaultFamily,
                activeLanguageTag,
            )
            if (hasRenderedOnce) {
                renderOnWorker(lastRenderedTimeMs, forceRedraw = true)
            }
        }
    }

    /** Updates active track locale/family and reloads libass's font selector without clearing fonts. */
    fun reloadFonts(
        defaultFamily: String = activeDefaultFamily,
        languageTag: String = activeLanguageTag,
    ) {
        if (destroyed) return
        postWork("reloadFonts") {
            activeDefaultFamily = defaultFamily.ifBlank { "Roboto" }
            activeLanguageTag = languageTag.ifBlank { "en-US" }
            if (nativeCtx != 0L) {
                nativeReloadFonts(nativeCtx, activeDefaultFamily, activeLanguageTag)
                if (hasRenderedOnce) {
                    renderOnWorker(lastRenderedTimeMs, forceRedraw = true)
                }
            }
        }
    }

    fun setDefaultFamily(family: String) {
        reloadFonts(defaultFamily = family, languageTag = activeLanguageTag)
    }

    fun setTrackData(codecPrivate: ByteArray) {
        postWork("setTrackData") {
            if (nativeCtx != 0L) nativeSetTrackData(nativeCtx, codecPrivate)
        }
    }

    fun loadAssFile(filePath: String) {
        postWork("loadAssFile") {
            if (nativeCtx != 0L) nativeLoadAssFile(nativeCtx, filePath)
        }
    }

    fun processChunk(data: ByteArray, startTimeMs: Long, durationMs: Long) {
        postWork("processChunk") {
            if (nativeCtx != 0L) nativeProcessChunk(nativeCtx, data, startTimeMs, durationMs)
        }
    }

    fun clearCache() {
        postWork("clearCache") {
            if (nativeCtx != 0L) nativeClearCache(nativeCtx)
        }
    }

    /**
     * Attaches or detaches a single-writer [SubtitleSurfaceSink] (XR transparent `SurfaceEntity`).
     * Uses `forceRedraw = true` on [lastRenderedTimeMs] so static paused frames appear immediately
     * without retaining an intermediate native pixel buffer or flushing events.
     */
    fun setSurfaceSink(sink: SubtitleSurfaceSink?) {
        if (destroyed) return
        surfaceOutputActive = sink != null
        postWork("setSurfaceSink") {
            surfaceSink = sink
            if (hasRenderedOnce && hasActiveSubtitles && nativeCtx != 0L) {
                renderOnWorker(lastRenderedTimeMs, forceRedraw = true)
            } else if (sink != null) {
                sink.clearOnWorker(force = true)
            }
        }
    }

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
            if (hasRenderedOnce && hasActiveSubtitles && nativeCtx != 0L) {
                renderOnWorker(lastRenderedTimeMs, forceRedraw = true)
            }
        }
    }

    fun runtimeSummary(sinkLabel: String? = null, sawMedia3Cues: Boolean = false): String {
        val base = buildString {
            append("libass JNI")
            if (sinkLabel != null) append(" (").append(sinkLabel).append(")")
            if (loadedFontCount > 0) {
                append(" · ").append(loadedFontCount).append(" fonts")
                if (loadedFontOrigin != "none") append(" [").append(loadedFontOrigin).append("]")
            }
            if (sawMedia3Cues) append(" · WARN: Media3 cues")
        }
        return base
    }

    private fun acquireDirectBitmap(): Bitmap {
        val existing = directBitmap
        if (existing != null && existing.width == width && existing.height == height) {
            return existing
        }
        return createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            it.setHasAlpha(true)
            directBitmap = it
        }
    }

    private fun peekNextFallbackBitmap(): Bitmap {
        val slot = fallbackPoolIndex
        val existing = fallbackBitmapPool[slot]
        if (existing != null && existing.width == width && existing.height == height) {
            return existing
        }
        return createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            it.setHasAlpha(true)
            fallbackBitmapPool[slot] = it
        }
    }

    private fun advanceFallbackPool() {
        fallbackPoolIndex = (fallbackPoolIndex + 1) % FALLBACK_BITMAP_POOL_SIZE
    }

    private fun renderOnWorker(timeMs: Long, forceRedraw: Boolean) {
        if (destroyed || nativeCtx == 0L) return
        lastRenderedTimeMs = timeMs
        hasRenderedOnce = true

        val activeSink = surfaceSink
        val targetBitmap = if (activeSink != null) acquireDirectBitmap() else peekNextFallbackBitmap()
        val nativeResult = nativeRenderToBitmap(nativeCtx, timeMs, targetBitmap, forceRedraw) ?: return

        val nativeErrors = nativeConsumeErrorCount(nativeCtx)
        if (nativeErrors > 0) {
            Timber.w("subtitle: libass reported %d native error(s) during render", nativeErrors)
        }

        val hasContent = nativeResult[0] != 0
        val hadContent = hasActiveSubtitles
        hasActiveSubtitles = hasContent
        if (!hasContent) {
            if (activeSink != null && (hadContent || forceRedraw)) {
                activeSink.clearOnWorker(force = forceRedraw)
            }
            lastResult = RenderResult(hasContent = false, bitmap = null)
            return
        }

        if (activeSink != null) {
            activeSink.presentBitmapOnWorker(targetBitmap)
            lastResult = RenderResult(
                hasContent = true,
                bitmap = null,
                dirtyX = nativeResult[1],
                dirtyY = nativeResult[2],
                dirtyW = nativeResult[3],
                dirtyH = nativeResult[4],
            )
        } else {
            advanceFallbackPool()
            lastResult = RenderResult(
                hasContent = true,
                bitmap = targetBitmap,
                dirtyX = nativeResult[1],
                dirtyY = nativeResult[2],
                dirtyW = nativeResult[3],
                dirtyH = nativeResult[4],
            )
        }
    }

    fun renderFrame(timeMs: Long): RenderResult {
        if (destroyed) return RenderResult(hasContent = false)
        if (!renderInFlight) {
            renderInFlight = true
            val posted =
                handler.post {
                    try {
                        renderOnWorker(timeMs, forceRedraw = false)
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
                surfaceSink = null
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
            surfaceSink = null
            directBitmap = null
            fallbackBitmapPool.fill(null)
            if (nativeCtx != 0L) {
                nativeDestroy(nativeCtx)
                nativeCtx = 0L
            }
            thread.quitSafely()
        }
    }

    // --- Native methods (camelCase without underscores for nm -D parity verification) ---
    private external fun nativeInit(width: Int, height: Int): Long
    private external fun nativeSetTrackData(ctx: Long, codecPrivate: ByteArray)
    private external fun nativeLoadAssFile(ctx: Long, filePath: String)
    private external fun nativeProcessChunk(ctx: Long, data: ByteArray, startMs: Long, durationMs: Long)
    private external fun nativeRenderToBitmap(ctx: Long, timeMs: Long, bitmap: Bitmap, forceRedraw: Boolean): IntArray?
    private external fun nativeAddFont(ctx: Long, name: String, data: ByteArray)
    private external fun nativeClearEpisodeFonts(ctx: Long)
    private external fun nativeReloadFonts(ctx: Long, family: String, languageTag: String)
    private external fun nativeSetDefaultFamily(ctx: Long, family: String)
    private external fun nativeResize(ctx: Long, width: Int, height: Int, storageW: Int, storageH: Int)
    private external fun nativeClearCache(ctx: Long)
    private external fun nativeConsumeErrorCount(ctx: Long): Int
    private external fun nativeDestroy(ctx: Long)
}
