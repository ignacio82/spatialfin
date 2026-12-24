package dev.jdtech.jellyfin.player.xr

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import dev.jdtech.jellyfin.network.SafeUrlPolicy
import dev.jdtech.jellyfin.network.UrlTargetPolicy
import dev.jdtech.jellyfin.player.core.extractor.mkv.MatroskaPixelCropReader
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * Per-frame matte black-bar measurement expressed as normalized `[0, 1)` edge fractions
 * relative to a single-eye video rectangle.
 */
internal data class FrameCropMeasurement(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    /** Non-null when detected via non-black uniform matte color (e.g. raw Dolby Vision Profile 5). */
    val uniformBorderRgb: Int? = null,
)

/**
 * Off-path automatic black-bar detector for XR Full Space playback.
 *
 * Design invariants:
 * - **Zero impact on playback pipeline**: runs strictly on [Dispatchers.IO] / [Dispatchers.Default]
 *   after the first video frame renders and NEVER attaches a Media3 `GlEffect` / `VideoGraph` to
 *   `ExoPlayer`, keeping hardware zero-copy decode, HDR10/HLG/Dolby Vision metadata, and
 *   `SuperSampling.PENTAGON` untouched.
 * - **Conservative envelope (`min` across valid non-dark frames)**: takes the outermost active
 *   picture boundary across multiple interior timestamps so dark scenes, fades, night skies, and
 *   shifting IMAX aspect ratios are NEVER cropped into.
 * - **Source-agnostic**: checks Matroska `PixelCrop*` container headers first, then samples low-res
 *   interior keyframes via [MediaMetadataRetriever] (transparently supporting local files,
 *   `content://`, AES-CTR encrypted downloads, USB OTG vault, SMB/NFS proxy, and HTTP direct
 *   streams via [DataSource.Factory]), and falls back to Jellyfin Trickplay thumbnails for HLS/DASH
 *   streams. Widevine DRM (`isDrmProtected`) streams are skipped cleanly.
 */
@UnstableApi
internal object XrBlackBarDetector {

    private const val TAG = "XrBlackBarDetector"

    // Luma / RGB channel thresholds for compressed matte black pixels (accounts for limited-range
    // YUV 16..235 expansion and slight H.264/HEVC/JPEG edge ringing).
    internal const val BLACK_LUMA_THRESHOLD = 20
    internal const val BLACK_CHANNEL_THRESHOLD = 26
    internal const val BLACK_OUTLIER_LUMA_THRESHOLD = 32
    internal const val BRIGHT_PIXEL_LUMA_THRESHOLD = 36

    // Minimum fraction of bright interior pixels required to treat a sampled frame as usable
    // (rejects fade-to-black, dark title cards, and pitch-black night scenes).
    internal const val MIN_BRIGHT_PIXEL_RATIO = 0.12f

    // Fraction of pixels in a row/column that must be below BLACK_LUMA_THRESHOLD to classify it
    // as a matte bar row/column.
    internal const val BAR_LINE_DARK_RATIO = 0.97f
    internal const val BAR_LINE_SOFT_RATIO = 0.99f

    // Ignore tiny overscan borders (< 1.5%, ~16 px on 1080p) while still catching theatrical 1.85:1
    // inside 16:9 (~1.95% top/bottom).
    internal const val MIN_DETECTABLE_BAR_FRACTION = 0.015f

    // When opposite edges agree within 1.2%, snap symmetrically to the tighter (smaller) edge so
    // downscale rounding never trims an extra active pixel.
    internal const val SYMMETRY_SNAP_TOLERANCE = 0.012f

    // Minimum number of non-dark frames required to trust a detected crop.
    internal const val MIN_VALID_FRAMES = 3

    private const val SAMPLE_TARGET_WIDTH = 480
    private const val SAMPLE_TARGET_HEIGHT = 270
    private const val MAX_VALID_FRAMES_NEEDED = 5
    private const val DETECTION_TIMEOUT_MS = 6_000L

    /**
     * Picks well-spaced interior sample timestamps (in ms), avoiding opening studio logos and
     * closing credits where aspect ratios often differ from the feature presentation.
     */
    fun sampleTimestampsMs(durationMs: Long): List<Long> {
        if (durationMs <= 0L) return emptyList()
        val fractions = when {
            durationMs >= 60_000L -> floatArrayOf(0.14f, 0.26f, 0.38f, 0.50f, 0.62f, 0.74f, 0.84f)
            durationMs >= 10_000L -> floatArrayOf(0.15f, 0.35f, 0.55f, 0.75f, 0.85f)
            else -> floatArrayOf(0.20f, 0.50f, 0.80f)
        }
        return fractions
            .map { (durationMs * it).toLong().coerceIn(500L, (durationMs - 500L).coerceAtLeast(500L)) }
            .distinct()
    }

    /**
     * Analyzes an ARGB pixel buffer of size [width] × [height] for baked-in black bars on a single
     * eye region (left half for `sbs`, top half for `top_bottom`, full frame for `mono`/`multiview`).
     *
     * Returns `null` when the frame is too dark (fade-to-black / dark scene) or too small to scan.
     */
    fun analyzeArgbFrame(
        pixels: IntArray,
        width: Int,
        height: Int,
        stereoMode: String = "mono",
    ): FrameCropMeasurement? {
        if (width < 32 || height < 32 || pixels.size < width * height) return null

        val eyeX0 = 0
        val eyeY0 = 0
        val eyeW = when (stereoMode) {
            "sbs" -> (width / 2).coerceAtLeast(1)
            else -> width
        }
        val eyeH = when (stereoMode) {
            "top_bottom" -> (height / 2).coerceAtLeast(1)
            else -> height
        }
        if (eyeW < 24 || eyeH < 24) return null

        // 1. Reject dark / fade-to-black frames via a fast grid sample across the eye interior.
        val gridStepX = max(1, eyeW / 40)
        val gridStepY = max(1, eyeH / 30)
        var totalSamples = 0
        var brightSamples = 0
        var gy = eyeY0 + eyeH / 10
        val gyEnd = eyeY0 + eyeH - eyeH / 10
        val gxStart = eyeX0 + eyeW / 10
        val gxEnd = eyeX0 + eyeW - eyeW / 10
        while (gy < gyEnd) {
            val rowOffset = gy * width
            var gx = gxStart
            while (gx < gxEnd) {
                val argb = pixels[rowOffset + gx]
                if (lumaOf(argb) > BRIGHT_PIXEL_LUMA_THRESHOLD) {
                    brightSamples++
                }
                totalSamples++
                gx += gridStepX
            }
            gy += gridStepY
        }
        if (totalSamples == 0 || brightSamples.toFloat() / totalSamples < MIN_BRIGHT_PIXEL_RATIO) {
            return null
        }

        // 2. Scan horizontal rows from top and bottom across [5%..95%] of eye width.
        val rowXStart = eyeX0 + (eyeW * 0.05f).roundToInt()
        val rowXEnd = (eyeX0 + eyeW - (eyeW * 0.05f).roundToInt()).coerceAtLeast(rowXStart + 1)
        val maxVerticalScan = (eyeH * NormalizedCropRect.MAX_SINGLE_EDGE_CROP).toInt()

        var topPx = 0
        while (topPx < maxVerticalScan && isBlackRow(pixels, width, eyeY0 + topPx, rowXStart, rowXEnd)) {
            topPx++
        }

        var bottomPx = 0
        while (
            bottomPx < maxVerticalScan &&
            topPx + bottomPx < eyeH - 16 &&
            isBlackRow(pixels, width, eyeY0 + eyeH - 1 - bottomPx, rowXStart, rowXEnd)
        ) {
            bottomPx++
        }

        // 3. Scan vertical columns from left and right inside the active vertical span
        // (excluding detected top/bottom bars so 4-sided windowboxing works cleanly).
        val activeYStart = eyeY0 + topPx
        val activeYEnd = (eyeY0 + eyeH - bottomPx).coerceAtLeast(activeYStart + 1)
        val activeH = activeYEnd - activeYStart
        val colYStart = activeYStart + (activeH * 0.05f).roundToInt()
        val colYEnd = (activeYEnd - (activeH * 0.05f).roundToInt()).coerceAtLeast(colYStart + 1)
        val maxHorizontalScan = (eyeW * NormalizedCropRect.MAX_SINGLE_EDGE_CROP).toInt()

        var leftPx = 0
        while (leftPx < maxHorizontalScan && isBlackColumn(pixels, width, eyeX0 + leftPx, colYStart, colYEnd)) {
            leftPx++
        }

        var rightPx = 0
        while (
            rightPx < maxHorizontalScan &&
            leftPx + rightPx < eyeW - 16 &&
            isBlackColumn(pixels, width, eyeX0 + eyeW - 1 - rightPx, colYStart, colYEnd)
        ) {
            rightPx++
        }

        val blackMeasurement = FrameCropMeasurement(
            left = leftPx.toFloat() / eyeW.toFloat(),
            top = topPx.toFloat() / eyeH.toFloat(),
            right = rightPx.toFloat() / eyeW.toFloat(),
            bottom = bottomPx.toFloat() / eyeH.toFloat(),
        )
        if (
            blackMeasurement.left >= MIN_DETECTABLE_BAR_FRACTION ||
            blackMeasurement.top >= MIN_DETECTABLE_BAR_FRACTION ||
            blackMeasurement.right >= MIN_DETECTABLE_BAR_FRACTION ||
            blackMeasurement.bottom >= MIN_DETECTABLE_BAR_FRACTION
        ) {
            return blackMeasurement
        }

        // 4. Fallback for raw Dolby Vision Profile 5 (IPTPQc2) frames decoded without DV tone-mapping:
        // matte bars appear as a flat uniform non-black color (e.g. solid green/magenta) rather than
        // RGB(0,0,0). Only emitted when the outer edges share a flat uniform color; aggregateMeasurements
        // further verifies that the exact same border RGB repeats across >= 3 unrelated scenes.
        val uniformMeasurement = analyzeUniformColorBars(
            pixels = pixels,
            stride = width,
            eyeX0 = eyeX0,
            eyeY0 = eyeY0,
            eyeW = eyeW,
            eyeH = eyeH,
            rowXStart = rowXStart,
            rowXEnd = rowXEnd,
            maxVerticalScan = maxVerticalScan,
            maxHorizontalScan = maxHorizontalScan,
        )
        return uniformMeasurement ?: blackMeasurement
    }

    /**
     * Aggregates per-frame measurements using the **conservative minimum** (outermost active
     * picture envelope) across all valid non-dark frames.
     *
     * Because the minimum is taken across multiple interior scenes, a single bright full-frame
     * scene (e.g., an IMAX sequence) prevents cropping, while a constant letterboxed or
     * pillarboxed presentation produces its exact matte bounds without ever trimming real picture.
     */
    fun aggregateMeasurements(
        measurements: List<FrameCropMeasurement>,
        minValidFrames: Int = MIN_VALID_FRAMES,
    ): NormalizedCropRect {
        if (measurements.size < minValidFrames.coerceAtLeast(1)) {
            return NormalizedCropRect.NONE
        }

        // If any measurement used non-black uniform-color matte detection (DV Profile 5), require
        // EVERY sampled frame to share that exact uniform border color within ±12 RGB per channel
        // so an ordinary solid sky/wall in one scene can never trigger a false crop.
        val uniformColors = measurements.mapNotNull { it.uniformBorderRgb }
        if (uniformColors.isNotEmpty()) {
            if (uniformColors.size < measurements.size) {
                return NormalizedCropRect.NONE
            }
            val ref = uniformColors.first()
            if (uniformColors.any { !rgbApproximatelyEqual(it, ref, maxChannelDiff = 12) }) {
                return NormalizedCropRect.NONE
            }
        }

        var left = measurements.minOf { it.left }
        var top = measurements.minOf { it.top }
        var right = measurements.minOf { it.right }
        var bottom = measurements.minOf { it.bottom }

        if (left < MIN_DETECTABLE_BAR_FRACTION) left = 0f
        if (top < MIN_DETECTABLE_BAR_FRACTION) top = 0f
        if (right < MIN_DETECTABLE_BAR_FRACTION) right = 0f
        if (bottom < MIN_DETECTABLE_BAR_FRACTION) bottom = 0f

        // Snap near-symmetric opposite bars to the smaller (more conservative) edge so the
        // resulting cropped frame is cleanly centered and never cuts into active pixels.
        if (top > 0f && bottom > 0f && abs(top - bottom) <= SYMMETRY_SNAP_TOLERANCE) {
            val sym = min(top, bottom)
            top = sym
            bottom = sym
        }
        if (left > 0f && right > 0f && abs(left - right) <= SYMMETRY_SNAP_TOLERANCE) {
            val sym = min(left, right)
            left = sym
            right = sym
        }

        return NormalizedCropRect(
            left = left,
            top = top,
            right = right,
            bottom = bottom,
        ).sanitized()
    }

    /** Analyzes an Android [Bitmap] without recycling it (caller retains ownership). */
    fun analyzeBitmap(
        bitmap: Bitmap,
        stereoMode: String = "mono",
    ): FrameCropMeasurement? {
        if (bitmap.isRecycled) return null
        val w = bitmap.width
        val h = bitmap.height
        if (w < 32 || h < 32) return null
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        return analyzeArgbFrame(pixels, w, h, stereoMode)
    }

    /**
     * Detects baked-in black bars directly from already-loaded Jellyfin Trickplay thumbnails
     * (never recycles shared thumbnails owned by `PlayerViewModel`).
     */
    fun detectFromTrickplay(
        trickplayImages: List<Bitmap>,
        stereoMode: String = "mono",
    ): NormalizedCropRect {
        if (trickplayImages.size < MIN_VALID_FRAMES) return NormalizedCropRect.NONE
        val fractions = floatArrayOf(0.12f, 0.22f, 0.32f, 0.42f, 0.52f, 0.62f, 0.72f, 0.80f, 0.86f)
        val indices = fractions
            .map { (it * (trickplayImages.size - 1)).roundToInt().coerceIn(0, trickplayImages.lastIndex) }
            .distinct()
        val measurements = ArrayList<FrameCropMeasurement>(indices.size)
        for (idx in indices) {
            val m = runCatching { analyzeBitmap(trickplayImages[idx], stereoMode) }.getOrNull()
            if (m != null) measurements.add(m)
        }
        return aggregateMeasurements(measurements)
    }

    /**
     * Runs the full off-path XR black-bar detection cascade for a playing media item:
     * 1. Matroska `PixelCrop*` container header (fast zero-decode check when [dataSourceFactory] is provided).
     * 2. Multi-timestamp low-res keyframe sampling via [MediaMetadataRetriever] (for non-manifest seekable streams).
     * 3. Jellyfin Trickplay thumbnail fallback (for HLS/DASH streams or if retriever fails).
     */
    suspend fun detectForMedia(
        context: Context,
        mediaUri: Uri?,
        durationMs: Long,
        stereoMode: String = "mono",
        isDrmProtected: Boolean = false,
        dataSourceFactory: DataSource.Factory? = null,
        trickplayImages: List<Bitmap> = emptyList(),
    ): NormalizedCropRect {
        if (isDrmProtected) return NormalizedCropRect.NONE

        return withContext(Dispatchers.IO) {
            // If playback is a Jellyfin HLS transcode (master.m3u8 / main.m3u8), derive the
            // seekable static direct-stream URL for the underlying source file so we can probe
            // keyframes with zero transcode CPU and without disturbing the active PlaySessionId.
            val probeUri = if (mediaUri != null && isStreamingManifestUri(mediaUri)) {
                deriveJellyfinStaticStreamUri(mediaUri)
            } else {
                mediaUri
            }
            Timber.i(
                "$TAG: starting probe isManifest=%b hasDerivedProbe=%b durationMs=%d stereo=%s trickplayCount=%d",
                mediaUri?.let(::isStreamingManifestUri) == true,
                probeUri != null && probeUri != mediaUri,
                durationMs,
                stereoMode,
                trickplayImages.size,
            )

            // 1. Container-declared MKV PixelCrop* (fast header read, zero decode).
            if (probeUri != null && dataSourceFactory != null && !isStreamingManifestUri(probeUri)) {
                val mkvCrop = runCatching {
                    MatroskaPixelCropReader(dataSourceFactory).readPixelCrop(probeUri)
                }.getOrNull()
                if (mkvCrop != null && mkvCrop.hasCrop) {
                    val normalized = NormalizedCropRect(
                        left = mkvCrop.leftFraction,
                        top = mkvCrop.topFraction,
                        right = mkvCrop.rightFraction,
                        bottom = mkvCrop.bottomFraction,
                    ).sanitized()
                    if (normalized.isActive) {
                        Timber.i(
                            "$TAG: applied Matroska PixelCrop header l=%.3f t=%.3f r=%.3f b=%.3f",
                            normalized.left,
                            normalized.top,
                            normalized.right,
                            normalized.bottom,
                        )
                        return@withContext normalized
                    }
                }
            }

            // 2. Multi-timestamp low-res keyframe sampling via MediaMetadataRetriever.
            if (probeUri != null && !isStreamingManifestUri(probeUri)) {
                val retrieved = withTimeoutOrNull(DETECTION_TIMEOUT_MS) {
                    detectViaRetriever(
                        context = context,
                        mediaUri = probeUri,
                        durationMs = durationMs,
                        stereoMode = stereoMode,
                        dataSourceFactory = dataSourceFactory,
                    )
                }
                if (retrieved != null) {
                    Timber.i(
                        "$TAG: retriever result active=%b l=%.3f t=%.3f r=%.3f b=%.3f",
                        retrieved.isActive,
                        retrieved.left,
                        retrieved.top,
                        retrieved.right,
                        retrieved.bottom,
                    )
                    return@withContext retrieved
                }
            }

            // 3. Fallback to Trickplay thumbnails (essential for HLS/DASH transcodes without direct probe).
            if (trickplayImages.size >= MIN_VALID_FRAMES) {
                val trickplayCrop = detectFromTrickplay(trickplayImages, stereoMode)
                Timber.i(
                    "$TAG: trickplay fallback active=%b l=%.3f t=%.3f r=%.3f b=%.3f",
                    trickplayCrop.isActive,
                    trickplayCrop.left,
                    trickplayCrop.top,
                    trickplayCrop.right,
                    trickplayCrop.bottom,
                )
                return@withContext trickplayCrop
            }

            Timber.i("$TAG: no probe source yielded enough frames; keeping original uncropped frame")
            NormalizedCropRect.NONE
        }
    }

    private fun detectViaRetriever(
        context: Context,
        mediaUri: Uri,
        durationMs: Long,
        stereoMode: String,
        dataSourceFactory: DataSource.Factory?,
    ): NormalizedCropRect? {
        val retriever = MediaMetadataRetriever()
        var customMediaDataSource: DataSourceMediaDataSource? = null
        return try {
            val scheme = mediaUri.scheme?.lowercase().orEmpty()
            var attached = false
            if (dataSourceFactory != null) {
                val mds = DataSourceMediaDataSource(dataSourceFactory, mediaUri)
                if (mds.size > 0L) {
                    customMediaDataSource = mds
                    retriever.setDataSource(mds)
                    attached = true
                } else {
                    mds.close()
                }
            }
            if (!attached) {
                attached = when (scheme) {
                    "content", "file" -> {
                        retriever.setDataSource(context, mediaUri)
                        true
                    }
                    "http", "https" -> {
                        val rawUrl = mediaUri.toString()
                        val safe = runCatching {
                            SafeUrlPolicy.validateInitialUrl(rawUrl, UrlTargetPolicy.PUBLIC_OR_LAN)
                            true
                        }.getOrDefault(false)
                        if (safe) {
                            retriever.setDataSource(rawUrl, emptyMap())
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            }
            if (!attached) return null

            val resolvedDurationMs = if (durationMs > 0L) {
                durationMs
            } else {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                    ?: 0L
            }
            val timestamps = sampleTimestampsMs(resolvedDurationMs)
            if (timestamps.isEmpty()) return null

            val measurements = ArrayList<FrameCropMeasurement>(timestamps.size)
            for (timeMs in timestamps) {
                val frame = runCatching {
                    retriever.getScaledFrameAtTime(
                        timeMs * 1_000L,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        SAMPLE_TARGET_WIDTH,
                        SAMPLE_TARGET_HEIGHT,
                    )
                }.getOrNull() ?: continue
                try {
                    val measurement = analyzeBitmap(frame, stereoMode)
                    if (measurement != null) {
                        measurements.add(measurement)
                        // Early exit once enough bright frames agree that there are no bars at all.
                        if (measurements.size >= MAX_VALID_FRAMES_NEEDED) break
                        if (
                            measurements.size >= MIN_VALID_FRAMES &&
                            measurements.minOf { it.left } < MIN_DETECTABLE_BAR_FRACTION &&
                            measurements.minOf { it.top } < MIN_DETECTABLE_BAR_FRACTION &&
                            measurements.minOf { it.right } < MIN_DETECTABLE_BAR_FRACTION &&
                            measurements.minOf { it.bottom } < MIN_DETECTABLE_BAR_FRACTION
                        ) {
                            return NormalizedCropRect.NONE
                        }
                    }
                } finally {
                    if (!frame.isRecycled) frame.recycle()
                }
            }

            val requiredFrames = if (resolvedDurationMs in 1L..14_999L) 2 else MIN_VALID_FRAMES
            if (measurements.size < requiredFrames) return null
            aggregateMeasurements(measurements, minValidFrames = requiredFrames)
        } catch (t: Throwable) {
            Timber.d(t, "$TAG: MediaMetadataRetriever probe failed cleanly")
            null
        } finally {
            runCatching { retriever.release() }
            runCatching { customMediaDataSource?.close() }
        }
    }

    internal fun isStreamingManifestUri(uri: Uri): Boolean {
        val path = uri.path?.lowercase().orEmpty()
        val full = uri.toString().lowercase()
        return path.endsWith(".m3u8") ||
            path.endsWith(".mpd") ||
            full.contains(".m3u8?") ||
            full.contains(".mpd?") ||
            path.contains("/master.m3u8") ||
            path.contains("/main.m3u8")
    }

    /**
     * Derives the seekable static direct-stream URL (`/Videos/{itemId}/stream?static=true...`)
     * from a Jellyfin HLS transcode URL (`/videos/{itemId}/master.m3u8?...`), preserving any
     * reverse-proxy path prefix, `MediaSourceId`, and `ApiKey` without touching `PlaySessionId`.
     */
    internal fun deriveJellyfinStaticStreamUri(uri: Uri): Uri? {
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val path = uri.encodedPath ?: return null
        val match = JELLYFIN_HLS_PATH_REGEX.matchEntire(path) ?: return null
        val prefix = match.groupValues[1]
        val itemId = match.groupValues[2]
        val apiKey = uri.getQueryParameter("ApiKey") ?: uri.getQueryParameter("api_key")
        val mediaSourceId = uri.getQueryParameter("MediaSourceId") ?: uri.getQueryParameter("mediaSourceId")

        val builder = uri.buildUpon()
            .encodedPath("$prefix/Videos/$itemId/stream")
            .clearQuery()
            .appendQueryParameter("static", "true")
        if (!mediaSourceId.isNullOrBlank()) {
            builder.appendQueryParameter("MediaSourceId", mediaSourceId)
        }
        if (!apiKey.isNullOrBlank()) {
            builder.appendQueryParameter("api_key", apiKey)
        }
        return builder.build()
    }

    private val JELLYFIN_HLS_PATH_REGEX = Regex(
        """^(.*)/videos/([^/]+)/(?:master|main)\.m3u8$""",
        RegexOption.IGNORE_CASE,
    )

    private fun analyzeUniformColorBars(
        pixels: IntArray,
        stride: Int,
        eyeX0: Int,
        eyeY0: Int,
        eyeW: Int,
        eyeH: Int,
        rowXStart: Int,
        rowXEnd: Int,
        maxVerticalScan: Int,
        maxHorizontalScan: Int,
    ): FrameCropMeasurement? {
        // Check symmetric top/bottom uniform bars first.
        val topRef = pixels[eyeY0 * stride + (rowXStart + rowXEnd) / 2]
        val bottomRef = pixels[(eyeY0 + eyeH - 1) * stride + (rowXStart + rowXEnd) / 2]
        var topPx = 0
        var bottomPx = 0
        var borderRgb: Int? = null

        if (
            rgbApproximatelyEqual(topRef, bottomRef, maxChannelDiff = 8) &&
            isUniformColorRow(pixels, stride, eyeY0, rowXStart, rowXEnd, topRef) &&
            isUniformColorRow(pixels, stride, eyeY0 + eyeH - 1, rowXStart, rowXEnd, topRef)
        ) {
            while (topPx < maxVerticalScan && isUniformColorRow(pixels, stride, eyeY0 + topPx, rowXStart, rowXEnd, topRef)) {
                topPx++
            }
            while (
                bottomPx < maxVerticalScan &&
                topPx + bottomPx < eyeH - 16 &&
                isUniformColorRow(pixels, stride, eyeY0 + eyeH - 1 - bottomPx, rowXStart, rowXEnd, topRef)
            ) {
                bottomPx++
            }
            if (topPx.toFloat() / eyeH >= MIN_DETECTABLE_BAR_FRACTION && bottomPx.toFloat() / eyeH >= MIN_DETECTABLE_BAR_FRACTION) {
                borderRgb = topRef
            } else {
                topPx = 0
                bottomPx = 0
            }
        }

        // Check symmetric left/right uniform bars inside the active vertical span.
        val activeYStart = eyeY0 + topPx
        val activeYEnd = (eyeY0 + eyeH - bottomPx).coerceAtLeast(activeYStart + 1)
        val activeH = activeYEnd - activeYStart
        val colYStart = activeYStart + (activeH * 0.05f).roundToInt()
        val colYEnd = (activeYEnd - (activeH * 0.05f).roundToInt()).coerceAtLeast(colYStart + 1)
        val midY = (colYStart + colYEnd) / 2
        val leftRef = pixels[midY * stride + eyeX0]
        val rightRef = pixels[midY * stride + eyeX0 + eyeW - 1]
        var leftPx = 0
        var rightPx = 0

        if (
            rgbApproximatelyEqual(leftRef, rightRef, maxChannelDiff = 8) &&
            (borderRgb == null || rgbApproximatelyEqual(leftRef, borderRgb, maxChannelDiff = 10)) &&
            isUniformColorColumn(pixels, stride, eyeX0, colYStart, colYEnd, leftRef) &&
            isUniformColorColumn(pixels, stride, eyeX0 + eyeW - 1, colYStart, colYEnd, leftRef)
        ) {
            while (leftPx < maxHorizontalScan && isUniformColorColumn(pixels, stride, eyeX0 + leftPx, colYStart, colYEnd, leftRef)) {
                leftPx++
            }
            while (
                rightPx < maxHorizontalScan &&
                leftPx + rightPx < eyeW - 16 &&
                isUniformColorColumn(pixels, stride, eyeX0 + eyeW - 1 - rightPx, colYStart, colYEnd, leftRef)
            ) {
                rightPx++
            }
            if (leftPx.toFloat() / eyeW >= MIN_DETECTABLE_BAR_FRACTION && rightPx.toFloat() / eyeW >= MIN_DETECTABLE_BAR_FRACTION) {
                if (borderRgb == null) borderRgb = leftRef
            } else {
                leftPx = 0
                rightPx = 0
            }
        }

        val resolvedBorder = borderRgb ?: return null
        return FrameCropMeasurement(
            left = leftPx.toFloat() / eyeW.toFloat(),
            top = topPx.toFloat() / eyeH.toFloat(),
            right = rightPx.toFloat() / eyeW.toFloat(),
            bottom = bottomPx.toFloat() / eyeH.toFloat(),
            uniformBorderRgb = resolvedBorder,
        )
    }

    private fun isUniformColorRow(
        pixels: IntArray,
        stride: Int,
        y: Int,
        xStart: Int,
        xEnd: Int,
        refRgb: Int,
    ): Boolean {
        val rowOffset = y * stride
        val span = xEnd - xStart
        if (span <= 0) return false
        val step = max(1, span / 120)
        var total = 0
        var matching = 0
        var x = xStart
        while (x < xEnd) {
            if (rgbApproximatelyEqual(pixels[rowOffset + x], refRgb, maxChannelDiff = 8)) {
                matching++
            }
            total++
            x += step
        }
        return total > 0 && matching.toFloat() / total >= 0.98f
    }

    private fun isUniformColorColumn(
        pixels: IntArray,
        stride: Int,
        x: Int,
        yStart: Int,
        yEnd: Int,
        refRgb: Int,
    ): Boolean {
        val span = yEnd - yStart
        if (span <= 0) return false
        val step = max(1, span / 120)
        var total = 0
        var matching = 0
        var y = yStart
        while (y < yEnd) {
            if (rgbApproximatelyEqual(pixels[y * stride + x], refRgb, maxChannelDiff = 8)) {
                matching++
            }
            total++
            y += step
        }
        return total > 0 && matching.toFloat() / total >= 0.98f
    }

    private fun rgbApproximatelyEqual(a: Int, b: Int, maxChannelDiff: Int): Boolean {
        val dr = abs(((a ushr 16) and 0xFF) - ((b ushr 16) and 0xFF))
        val dg = abs(((a ushr 8) and 0xFF) - ((b ushr 8) and 0xFF))
        val db = abs((a and 0xFF) - (b and 0xFF))
        return dr <= maxChannelDiff && dg <= maxChannelDiff && db <= maxChannelDiff
    }

    private fun isBlackRow(
        pixels: IntArray,
        stride: Int,
        y: Int,
        xStart: Int,
        xEnd: Int,
    ): Boolean {
        val rowOffset = y * stride
        val span = xEnd - xStart
        if (span <= 0) return false
        val step = max(1, span / 120)
        var total = 0
        var dark = 0
        var soft = 0
        var x = xStart
        while (x < xEnd) {
            val argb = pixels[rowOffset + x]
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            val luma = (77 * r + 150 * g + 29 * b) ushr 8
            val maxCh = max(r, max(g, b))
            if (luma <= BLACK_LUMA_THRESHOLD && maxCh <= BLACK_CHANNEL_THRESHOLD) {
                dark++
            }
            if (luma <= BLACK_OUTLIER_LUMA_THRESHOLD) {
                soft++
            }
            total++
            x += step
        }
        return total > 0 &&
            dark.toFloat() / total >= BAR_LINE_DARK_RATIO &&
            soft.toFloat() / total >= BAR_LINE_SOFT_RATIO
    }

    private fun isBlackColumn(
        pixels: IntArray,
        stride: Int,
        x: Int,
        yStart: Int,
        yEnd: Int,
    ): Boolean {
        val span = yEnd - yStart
        if (span <= 0) return false
        val step = max(1, span / 120)
        var total = 0
        var dark = 0
        var soft = 0
        var y = yStart
        while (y < yEnd) {
            val argb = pixels[y * stride + x]
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            val luma = (77 * r + 150 * g + 29 * b) ushr 8
            val maxCh = max(r, max(g, b))
            if (luma <= BLACK_LUMA_THRESHOLD && maxCh <= BLACK_CHANNEL_THRESHOLD) {
                dark++
            }
            if (luma <= BLACK_OUTLIER_LUMA_THRESHOLD) {
                soft++
            }
            total++
            y += step
        }
        return total > 0 &&
            dark.toFloat() / total >= BAR_LINE_DARK_RATIO &&
            soft.toFloat() / total >= BAR_LINE_SOFT_RATIO
    }

    private fun lumaOf(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (77 * r + 150 * g + 29 * b) ushr 8
    }

    /**
     * Random-access [MediaDataSource] adapter over a Media3 [DataSource.Factory] so
     * [MediaMetadataRetriever] can probe local, AES-CTR encrypted, USB OTG, SMB/NFS proxy, and
     * HTTP streams through SpatialFin's unified data-source security & decryption layer.
     */
    private class DataSourceMediaDataSource(
        private val factory: DataSource.Factory,
        private val uri: Uri,
    ) : MediaDataSource() {
        private var dataSource: DataSource? = null
        private var currentPosition: Long = -1L
        private var resolvedSize: Long = Long.MIN_VALUE

        @Synchronized
        override fun getSize(): Long {
            if (resolvedSize != Long.MIN_VALUE) return resolvedSize
            val ds = factory.createDataSource()
            resolvedSize = runCatching {
                val len = ds.open(DataSpec.Builder().setUri(uri).setPosition(0L).build())
                if (len > 0L && len != C.LENGTH_UNSET.toLong()) {
                    dataSource = ds
                    currentPosition = 0L
                    len
                } else {
                    runCatching { ds.close() }
                    -1L
                }
            }.getOrElse {
                runCatching { ds.close() }
                -1L
            }
            return resolvedSize
        }

        @Synchronized
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (size == 0) return 0
            val total = getSize()
            if (total <= 0L || position < 0L || position >= total) return -1
            if (!seekTo(position)) return -1

            val toRead = min(size.toLong(), total - position).toInt()
            var filled = 0
            while (filled < toRead) {
                val ds = dataSource ?: break
                val n = ds.read(buffer, offset + filled, toRead - filled)
                if (n == C.RESULT_END_OF_INPUT || n <= 0) break
                filled += n
                currentPosition += n
            }
            return if (filled > 0) filled else -1
        }

        private fun seekTo(position: Long): Boolean {
            if (dataSource != null && currentPosition == position) return true
            if (dataSource != null && currentPosition in 0L until position && (position - currentPosition) <= 8192L) {
                val skip = (position - currentPosition).toInt()
                val scratch = ByteArray(min(skip, 2048))
                var remaining = skip
                while (remaining > 0) {
                    val n = dataSource!!.read(scratch, 0, min(remaining, scratch.size))
                    if (n == C.RESULT_END_OF_INPUT || n <= 0) break
                    remaining -= n
                    currentPosition += n
                }
                if (remaining == 0) return true
            }
            closeStream()
            val ds = factory.createDataSource()
            return runCatching {
                val opened = ds.open(DataSpec.Builder().setUri(uri).setPosition(position).build())
                if (opened == 0L) {
                    runCatching { ds.close() }
                    false
                } else {
                    dataSource = ds
                    currentPosition = position
                    true
                }
            }.getOrElse {
                runCatching { ds.close() }
                false
            }
        }

        private fun closeStream() {
            dataSource?.let { runCatching { it.close() } }
            dataSource = null
            currentPosition = -1L
        }

        @Synchronized
        override fun close() {
            closeStream()
        }
    }
}
