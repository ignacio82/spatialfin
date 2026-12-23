package dev.jdtech.jellyfin.player.core.external

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.MediaDrmCallback
import androidx.media3.exoplayer.drm.MediaDrmCallbackException
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import dev.jdtech.jellyfin.player.core.subtitles.Json3SubtitleConverter
import dev.jdtech.jellyfin.plugins.contract.PluginAudioSource
import dev.jdtech.jellyfin.plugins.contract.PluginErrorCode
import dev.jdtech.jellyfin.plugins.contract.PluginNetworkPolicy
import dev.jdtech.jellyfin.plugins.contract.PluginPlaybackPlan
import dev.jdtech.jellyfin.plugins.contract.PluginPlaybackSessionGateway
import dev.jdtech.jellyfin.plugins.contract.PluginRuntimeException
import dev.jdtech.jellyfin.plugins.contract.PluginSubtitle
import dev.jdtech.jellyfin.plugins.contract.PluginVideoSource
import java.io.ByteArrayInputStream
import java.util.UUID
import kotlinx.coroutines.runBlocking

/**
 * Unified Media3 [MediaSource] builder for universal plugin playback across Phone/Beam, TV, and XR.
 *
 * - Supports codec-family-grouped synthetic DASH, non-range UnMux `MergingMediaSource`, raw DASH/HLS,
 *   standard HLS/DASH/progressive/audio-only streams, lazy JSON3 + VTT/SRT/TTML/ASS external subtitles,
 *   `libass` extractor-stage subtitle-transcoding bypass, and Widevine DRM with automatic L1 -> L3 retry.
 * - Rejects `byteSkip > 0` with `SOURCE_UNSUPPORTED` in v1.
 */
@UnstableApi
class PluginMediaSourceFactory(
    private val gateway: PluginPlaybackSessionGateway,
    private val drmProviderFactory: (forceL3: Boolean) -> ExoMediaDrm.Provider = { forceL3 ->
        ExoMediaDrm.Provider { uuid ->
            FrameworkMediaDrm.newInstance(uuid).apply {
                if (forceL3) {
                    runCatching { setPropertyString("securityLevel", "L3") }
                }
            }
        }
    },
) {
    data class BuiltMediaSource(
        val mediaSource: MediaSource,
        val isUnMuxVariantSwitchable: Boolean,
        val selectedVideoIndex: Int,
        val selectedAudioIndex: Int,
        val isMultiPeriod: Boolean = false,
    )

    fun build(
        plan: PluginPlaybackPlan,
        activeLibass: Boolean,
        selectedVideoIndex: Int = 0,
        selectedAudioIndex: Int = 0,
        forceWidevineL3: Boolean = false,
    ): BuiltMediaSource {
        rejectUnsupportedModifiers(plan)

        val policy = PluginNetworkPolicy(
            pluginId = plan.pluginId,
            allowUrls = plan.allowUrls,
            allowLanAccess = plan.allowLanAccess,
            useAuth = plan.scopedAuthHeadersByHost.isNotEmpty(),
        )
        val httpFactory = PluginHttpDataSourceFactory.createForPlugin(
            policy = policy,
            requestModifiersByUriPrefix = plan.requestModifiersByUriPrefix,
            scopedAuthHeadersByHost = plan.scopedAuthHeadersByHost,
        )

        val widevineSource = plan.videoSources.filterIsInstance<PluginVideoSource.Widevine>().firstOrNull()
        val drmManager: DrmSessionManager? = if (widevineSource != null || plan.isDrmProtected) {
            buildWidevineDrmManager(plan.playbackSessionId, widevineSource, forceWidevineL3)
        } else {
            null
        }

        val mediaId = UUID.nameUUIDFromBytes("universal:${plan.pluginId}:${plan.videoUrl}".toByteArray()).toString()
        val (primarySource, unMuxSwitchable, isMultiPeriod) = buildPrimarySource(
            plan = plan,
            mediaId = mediaId,
            httpFactory = httpFactory,
            drmManager = drmManager,
            activeLibass = activeLibass,
            selectedVideoIndex = selectedVideoIndex,
            selectedAudioIndex = selectedAudioIndex,
        )

        val finalSource = attachExternalSubtitles(
            primary = primarySource,
            subtitles = plan.subtitles,
            httpFactory = httpFactory,
            activeLibass = activeLibass,
            durationSeconds = plan.durationSeconds,
            isLive = plan.isLive,
            isMultiPeriod = isMultiPeriod,
        )

        return BuiltMediaSource(
            mediaSource = finalSource,
            isUnMuxVariantSwitchable = unMuxSwitchable,
            selectedVideoIndex = selectedVideoIndex,
            selectedAudioIndex = selectedAudioIndex,
            isMultiPeriod = isMultiPeriod,
        )
    }

    private fun rejectUnsupportedModifiers(plan: PluginPlaybackPlan) {
        val hasByteSkip = plan.videoSources.any { (it.requestModifier?.byteSkip ?: 0) > 0 } ||
            plan.audioSources.any { (it.requestModifier?.byteSkip ?: 0) > 0 } ||
            plan.requestModifiersByUriPrefix.values.any { it.byteSkip > 0 }
        if (hasByteSkip) {
            throw PluginRuntimeException(
                code = PluginErrorCode.SOURCE_UNSUPPORTED,
                message = "RequestModifier.byteSkip > 0 is unsupported in v1",
                pluginId = plan.pluginId,
            )
        }
    }

    private fun buildPrimarySource(
        plan: PluginPlaybackPlan,
        mediaId: String,
        httpFactory: DataSource.Factory,
        drmManager: DrmSessionManager?,
        activeLibass: Boolean,
        selectedVideoIndex: Int,
        selectedAudioIndex: Int,
    ): Triple<MediaSource, Boolean, Boolean> {
        // 1. Widevine explicit source
        val widevine = plan.videoSources.filterIsInstance<PluginVideoSource.Widevine>().firstOrNull()
        if (widevine != null) {
            val mediaItem = MediaItem.Builder()
                .setMediaId(mediaId)
                .setUri(widevine.url)
                .build()
            val src = if (widevine.isDash) {
                DashMediaSource.Factory(httpFactory)
                    .apply {
                        if (drmManager != null) setDrmSessionManagerProvider { drmManager }
                        @Suppress("DEPRECATION")
                        experimentalParseSubtitlesDuringExtraction(!activeLibass)
                    }
                    .createMediaSource(mediaItem)
            } else {
                HlsMediaSource.Factory(httpFactory)
                    .apply {
                        if (drmManager != null) setDrmSessionManagerProvider { drmManager }
                        @Suppress("DEPRECATION")
                        experimentalParseSubtitlesDuringExtraction(!activeLibass)
                    }
                    .createMediaSource(mediaItem)
            }
            return Triple(src, false, false)
        }

        // 2. Synthetic DASH for range-based UnMux sources
        val rangeVideos = plan.videoSources.filterIsInstance<PluginVideoSource.UrlRange>()
        val rangeAudios = plan.audioSources.filterIsInstance<PluginAudioSource.UrlRange>()
        if (rangeVideos.isNotEmpty() || rangeAudios.isNotEmpty()) {
            val mpdXml = SyntheticDashMpdCompiler.compileOrNull(
                durationSeconds = plan.durationSeconds,
                isLive = plan.isLive,
                videoSources = rangeVideos,
                audioSources = rangeAudios,
            )
            if (mpdXml != null) {
                val manifest = DashManifestParser().parse(
                    Uri.parse("https://spatialfin-synthetic.invalid/manifest.mpd"),
                    ByteArrayInputStream(mpdXml.toByteArray(Charsets.UTF_8)),
                )
                val dashItem = MediaItem.Builder()
                    .setMediaId(mediaId)
                    .setUri("https://spatialfin-synthetic.invalid/manifest.mpd")
                    .build()
                val dashSource = DashMediaSource.Factory(httpFactory)
                    .apply {
                        if (drmManager != null) setDrmSessionManagerProvider { drmManager }
                        @Suppress("DEPRECATION")
                        experimentalParseSubtitlesDuringExtraction(!activeLibass)
                    }
                    .createMediaSource(manifest, dashItem)
                return Triple(dashSource, false, manifest.periodCount > 1)
            }
        }

        // 3. Raw DASH XML
        val rawDash = plan.videoSources.filterIsInstance<PluginVideoSource.DashManifestRaw>().firstOrNull()
        if (rawDash != null) {
            val baseUri = Uri.parse(rawDash.url.ifBlank { "https://spatialfin-raw.invalid/manifest.mpd" })
            val manifest = DashManifestParser().parse(
                baseUri,
                ByteArrayInputStream(rawDash.manifestXml.toByteArray(Charsets.UTF_8)),
            )
            val dashItem = MediaItem.Builder()
                .setMediaId(mediaId)
                .setUri(baseUri)
                .build()
            val dashSource = DashMediaSource.Factory(httpFactory)
                .apply {
                    if (drmManager != null) setDrmSessionManagerProvider { drmManager }
                    @Suppress("DEPRECATION")
                    experimentalParseSubtitlesDuringExtraction(!activeLibass)
                }
                .createMediaSource(manifest, dashItem)
            return Triple(dashSource, false, manifest.periodCount > 1)
        }

        // 4. Raw HLS M3U8 via base-URL rewriter + Media3's built-in ByteArrayDataSource
        val rawHls = plan.videoSources.filterIsInstance<PluginVideoSource.HlsManifestRaw>().firstOrNull()
        if (rawHls != null) {
            val rewritten = HlsManifestUriRewriter.rewrite(rawHls.manifestText, rawHls.baseUrl ?: rawHls.url)
            val syntheticUri = Uri.parse("spatialfin-hls://inline/master.m3u8")
            val manifestBytes = rewritten.toByteArray(Charsets.UTF_8)
            val dispatchingFactory = DataSource.Factory {
                object : DataSource {
                    private var delegate: DataSource? = null
                    override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) = Unit
                    override fun open(dataSpec: androidx.media3.datasource.DataSpec): Long {
                        val d = if (dataSpec.uri == syntheticUri) {
                            ByteArrayDataSource(manifestBytes)
                        } else {
                            httpFactory.createDataSource()
                        }
                        delegate = d
                        return d.open(dataSpec)
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                        delegate?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
                    override fun getUri(): Uri? = delegate?.uri
                    override fun close() {
                        delegate?.close()
                        delegate = null
                    }
                }
            }
            val hlsItem = MediaItem.Builder()
                .setMediaId(mediaId)
                .setUri(syntheticUri)
                .build()
            val hlsSource = HlsMediaSource.Factory(dispatchingFactory)
                .apply {
                    if (drmManager != null) setDrmSessionManagerProvider { drmManager }
                    @Suppress("DEPRECATION")
                    experimentalParseSubtitlesDuringExtraction(!activeLibass)
                }
                .createMediaSource(hlsItem)
            return Triple(hlsSource, false, false)
        }

        // 5. Audio-only playback
        if (plan.videoSources.isEmpty() && plan.audioSources.isNotEmpty()) {
            val chosenAudio = plan.audioSources.getOrElse(selectedAudioIndex) { plan.audioSources.first() }
            val audioSource = createSingleSource(mediaId, chosenAudio.url, chosenAudio.container, httpFactory, drmManager, activeLibass)
            return Triple(audioSource, plan.audioSources.size > 1, false)
        }

        // 6. Non-range UnMux (separate video + audio URLs)
        if (plan.videoSources.isNotEmpty() && plan.audioSources.isNotEmpty()) {
            val chosenVideo = plan.videoSources.getOrElse(selectedVideoIndex) { plan.videoSources.first() }
            val chosenAudio = plan.audioSources.getOrElse(selectedAudioIndex) { plan.audioSources.first() }
            val vSource = createSingleSource(mediaId, chosenVideo.url, chosenVideo.container, httpFactory, drmManager, activeLibass)
            val aSource = createSingleSource(mediaId, chosenAudio.url, chosenAudio.container, httpFactory, drmManager, activeLibass)
            val merged = MergingMediaSource(
                /* adjustPeriodTimeOffsets = */ true,
                /* clipDurations = */ true,
                vSource,
                aSource,
            )
            val switchable = plan.videoSources.size > 1 || plan.audioSources.size > 1
            return Triple(merged, switchable, false)
        }

        // 7. Single muxed video source (HLS / DASH / Progressive)
        val chosenVideo = plan.videoSources.getOrElse(selectedVideoIndex) {
            throw PluginRuntimeException(PluginErrorCode.RESOLVE_EMPTY, "No playable sources in plan", plan.pluginId)
        }
        val single = createSingleSource(mediaId, chosenVideo.url, chosenVideo.container, httpFactory, drmManager, activeLibass)
        return Triple(single, plan.videoSources.size > 1, false)
    }

    private fun createSingleSource(
        mediaId: String,
        url: String,
        containerMime: String?,
        httpFactory: DataSource.Factory,
        drmManager: DrmSessionManager?,
        activeLibass: Boolean,
    ): MediaSource {
        val clean = url.substringBefore('?')
        val item = MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(url)
            .apply { if (!containerMime.isNullOrBlank()) setMimeType(containerMime) }
            .build()
        return when {
            clean.endsWith(".m3u8", ignoreCase = true) || containerMime?.contains("mpegurl", ignoreCase = true) == true -> {
                HlsMediaSource.Factory(httpFactory)
                    .apply {
                        if (drmManager != null) setDrmSessionManagerProvider { drmManager }
                        @Suppress("DEPRECATION")
                        experimentalParseSubtitlesDuringExtraction(!activeLibass)
                    }
                    .createMediaSource(item)
            }
            clean.endsWith(".mpd", ignoreCase = true) || containerMime?.contains("dash", ignoreCase = true) == true -> {
                DashMediaSource.Factory(httpFactory)
                    .apply {
                        if (drmManager != null) setDrmSessionManagerProvider { drmManager }
                        @Suppress("DEPRECATION")
                        experimentalParseSubtitlesDuringExtraction(!activeLibass)
                    }
                    .createMediaSource(item)
            }
            else -> {
                val factory = DefaultMediaSourceFactory(httpFactory).apply {
                    if (drmManager != null) setDrmSessionManagerProvider { drmManager }
                    @Suppress("DEPRECATION")
                    experimentalParseSubtitlesDuringExtraction(!activeLibass)
                }
                factory.createMediaSource(item)
            }
        }
    }

    private fun attachExternalSubtitles(
        primary: MediaSource,
        subtitles: List<PluginSubtitle>,
        httpFactory: DataSource.Factory,
        activeLibass: Boolean,
        durationSeconds: Long,
        isLive: Boolean,
        isMultiPeriod: Boolean,
    ): MediaSource {
        if (subtitles.isEmpty() || isMultiPeriod) return primary
        val durationUs = if (isLive || durationSeconds <= 0L) C.TIME_UNSET else durationSeconds * 1_000_000L
        val lazyJson3Factory = Json3SubtitleConverter.LazyJson3DataSource.Factory(httpFactory, activeLibass)

        val subSources = subtitles.map { sub ->
            val isJson3 = sub.format.contains("json3", ignoreCase = true) ||
                sub.url.substringBefore('?').endsWith(".json3", ignoreCase = true)
            val mimeType = if (isJson3) {
                if (activeLibass) MimeTypes.TEXT_SSA else MimeTypes.TEXT_VTT
            } else {
                normalizeSubtitleMime(sub.format, sub.url)
            }
            val subConfig = MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub.url))
                .setMimeType(mimeType)
                .setLanguage(sub.language)
                .setLabel(sub.name)
                .build()
            val factory = if (isJson3) lazyJson3Factory else httpFactory
            @Suppress("DEPRECATION")
            SingleSampleMediaSource.Factory(factory)
                .createMediaSource(subConfig, durationUs)
        }
        return MergingMediaSource(
            /* adjustPeriodTimeOffsets = */ true,
            /* clipDurations = */ !isLive && durationUs != C.TIME_UNSET,
            primary,
            *subSources.toTypedArray(),
        )
    }

    private fun buildWidevineDrmManager(
        playbackSessionId: String,
        widevine: PluginVideoSource.Widevine?,
        forceL3: Boolean,
    ): DrmSessionManager {
        val callback = object : MediaDrmCallback {
            override fun executeProvisionRequest(uuid: UUID, request: ExoMediaDrm.ProvisionRequest): MediaDrmCallback.Response {
                val url = "${request.defaultUrl}&signedRequest=${String(request.data, Charsets.UTF_8)}"
                return MediaDrmCallback.Response(
                    executeDrm(playbackSessionId, isProvisioning = true, url = url, body = ByteArray(0)),
                )
            }

            override fun executeKeyRequest(uuid: UUID, request: ExoMediaDrm.KeyRequest): MediaDrmCallback.Response {
                val url = request.licenseServerUrl.takeIf { it.isNotBlank() } ?: widevine?.licenseUrl.orEmpty()
                return MediaDrmCallback.Response(
                    executeDrm(playbackSessionId, isProvisioning = false, url = url, body = request.data),
                )
            }
        }
        return DefaultDrmSessionManager.Builder()
            .setUuidAndExoMediaDrmProvider(C.WIDEVINE_UUID, drmProviderFactory(forceL3))
            .build(callback)
    }

    private fun executeDrm(
        playbackSessionId: String,
        isProvisioning: Boolean,
        url: String,
        body: ByteArray,
    ): ByteArray {
        val res = runBlocking {
            gateway.executeWidevineDrm(
                playbackSessionId = playbackSessionId,
                isProvisioning = isProvisioning,
                url = url,
                requestBody = body,
            )
        }
        val response = res.getOrElse { err ->
            throw MediaDrmCallbackException(
                androidx.media3.datasource.DataSpec(Uri.parse(url.ifBlank { "https://drm.invalid" })),
                Uri.parse(url.ifBlank { "https://drm.invalid" }),
                emptyMap(),
                0L,
                err,
            )
        }
        if (response.httpCode !in 200..299) {
            throw MediaDrmCallbackException(
                androidx.media3.datasource.DataSpec(Uri.parse(url.ifBlank { "https://drm.invalid" })),
                Uri.parse(url.ifBlank { "https://drm.invalid" }),
                emptyMap(),
                0L,
                PluginRuntimeException(
                    PluginErrorCode.DRM_LICENSE_FAILED,
                    "DRM server returned HTTP ${response.httpCode}",
                ),
            )
        }
        return response.body
    }

    companion object {
        fun normalizeSubtitleMime(format: String, url: String): String {
            val f = format.trim().lowercase()
            val cleanUrl = url.substringBefore('?').lowercase()
            return when {
                f.contains("ssa") || f.contains("ass") || cleanUrl.endsWith(".ass") || cleanUrl.endsWith(".ssa") -> MimeTypes.TEXT_SSA
                f.contains("srt") || f.contains("subrip") || cleanUrl.endsWith(".srt") -> MimeTypes.APPLICATION_SUBRIP
                f.contains("ttml") || f.contains("xml") || cleanUrl.endsWith(".ttml") -> MimeTypes.APPLICATION_TTML
                else -> MimeTypes.TEXT_VTT
            }
        }
    }
}
