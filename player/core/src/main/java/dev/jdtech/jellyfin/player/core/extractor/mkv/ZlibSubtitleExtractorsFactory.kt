package dev.jdtech.jellyfin.player.core.extractor.mkv

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import dev.jdtech.jellyfin.network.NetworkStreamProxy
import dev.jdtech.jellyfin.player.core.external.PluginHttpDataSourceFactory

/**
 * ExtractorsFactory that drops embedded MKV text tracks so only sideloaded subtitle
 * tracks (from Jellyfin's Subtitles endpoint) reach the player.
 *
 * Media3 1.10's MatroskaExtractor has two broken interactions with ASS/SSA blocks:
 *
 *   1. It wraps each block in a synthetic "Dialogue: H:MM:SS:CC,H:MM:SS:CC," prefix
 *      without first applying the MKV ContentEncoding. For tracks with zlib
 *      ContentCompAlgo=0, the result is `Dialogue: ...,<raw zlib bytes>` — the zlib
 *      stream survives but is sometimes truncated where the prefix synthesis bumps
 *      against the block-size budget.
 *   2. For files whose ContentEncoding declares an empty ContentCompression, Media3
 *      forwards raw zlib-compressed block payloads as subtitle samples.
 *
 * Both paths produce garbage samples. Rather than decompressing on the fly (which
 * requires reaching inside Media3's private extractor output), we drop the text
 * tracks and rely on Jellyfin's `/Subtitles/{streamIndex}/{startTimeTicks}/Stream.ass`
 * endpoint, which serves fully-decompressed ASS.
 */
@UnstableApi
class ZlibSubtitleExtractorsFactory(
    subtitleParserFactory: SubtitleParser.Factory? = null,
) : ExtractorsFactory {

    private val delegate: DefaultExtractorsFactory = DefaultExtractorsFactory().apply {
        if (subtitleParserFactory != null) setSubtitleParserFactory(subtitleParserFactory)
    }

    override fun setSubtitleParserFactory(factory: SubtitleParser.Factory): ZlibSubtitleExtractorsFactory {
        delegate.setSubtitleParserFactory(factory)
        return this
    }

    @Deprecated("See Media3 DefaultExtractorsFactory", level = DeprecationLevel.WARNING)
    @Suppress("DEPRECATION")
    @androidx.annotation.OptIn(androidx.media3.common.util.ExperimentalApi::class)
    override fun experimentalSetTextTrackTranscodingEnabled(enabled: Boolean): ZlibSubtitleExtractorsFactory {
        delegate.experimentalSetTextTrackTranscodingEnabled(enabled)
        return this
    }

    override fun createExtractors(): Array<Extractor> =
        delegate.createExtractors().map(::wrap).toTypedArray()

    override fun createExtractors(
        uri: android.net.Uri,
        responseHeaders: Map<String, List<String>>,
    ): Array<Extractor> =
        delegate.createExtractors(uri, responseHeaders).map(::wrap).toTypedArray()

    private fun wrap(extractor: Extractor): Extractor {
        val name = extractor.javaClass.simpleName
        return if (name.contains("Matroska", ignoreCase = true)) {
            DropTextTracksExtractor(extractor)
        } else {
            extractor
        }
    }
}

/**
 * Routes only MediaItems with sideloaded subtitle files through [ZlibSubtitleExtractorsFactory].
 *
 * Jellyfin playback supplies decompressed subtitle delivery URLs via
 * [MediaItem.SubtitleConfiguration], so dropping embedded MKV text tracks avoids Media3's zlib
 * ASS/SSA bug without losing subtitles. Local and network-share MKVs do not have those sidecars;
 * they must use the normal extractor so their embedded text tracks remain visible.
 */
@UnstableApi
class SideloadedSubtitleMediaSourceFactory(
    dataSourceFactory: DataSource.Factory,
    parseSubtitlesDuringExtraction: Boolean,
    private val stripEmbeddedSubtitlesWhenSideloaded: Boolean = true,
) : MediaSource.Factory {

    private val localDefaultFactory =
        DefaultMediaSourceFactory(dataSourceFactory)
            .experimentalParseSubtitlesDuringExtraction(parseSubtitlesDuringExtraction)

    private val localSideloadedFactory =
        DefaultMediaSourceFactory(dataSourceFactory, ZlibSubtitleExtractorsFactory())
            .experimentalParseSubtitlesDuringExtraction(parseSubtitlesDuringExtraction)

    private val httpDefaultFactory =
        DefaultMediaSourceFactory(PluginHttpDataSourceFactory.create(allowNetworkProxyLoopback = false))
            .experimentalParseSubtitlesDuringExtraction(parseSubtitlesDuringExtraction)

    private val httpSideloadedFactory =
        DefaultMediaSourceFactory(
            PluginHttpDataSourceFactory.create(allowNetworkProxyLoopback = false),
            ZlibSubtitleExtractorsFactory(),
        )
            .experimentalParseSubtitlesDuringExtraction(parseSubtitlesDuringExtraction)

    private val proxyHttpDefaultFactory =
        DefaultMediaSourceFactory(PluginHttpDataSourceFactory.create(allowNetworkProxyLoopback = true))
            .experimentalParseSubtitlesDuringExtraction(parseSubtitlesDuringExtraction)

    private val proxyHttpSideloadedFactory =
        DefaultMediaSourceFactory(
            PluginHttpDataSourceFactory.create(allowNetworkProxyLoopback = true),
            ZlibSubtitleExtractorsFactory(),
        )
            .experimentalParseSubtitlesDuringExtraction(parseSubtitlesDuringExtraction)

    private val allFactories = listOf(
        localDefaultFactory,
        localSideloadedFactory,
        httpDefaultFactory,
        httpSideloadedFactory,
        proxyHttpDefaultFactory,
        proxyHttpSideloadedFactory,
    )

    override fun setDrmSessionManagerProvider(
        drmSessionManagerProvider: DrmSessionManagerProvider,
    ): MediaSource.Factory {
        allFactories.forEach { it.setDrmSessionManagerProvider(drmSessionManagerProvider) }
        return this
    }

    override fun setLoadErrorHandlingPolicy(
        loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
    ): MediaSource.Factory {
        allFactories.forEach { it.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy) }
        return this
    }

    override fun getSupportedTypes(): IntArray = localDefaultFactory.supportedTypes

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val localConfig = mediaItem.localConfiguration
        val uri = localConfig?.uri
        val replacesEmbeddedSubtitles =
            mediaItem.mediaMetadata.extras?.getBoolean(EXTRA_REPLACES_EMBEDDED_SUBTITLES, true) ?: true
        val hasSideloadedSubtitles =
            stripEmbeddedSubtitlesWhenSideloaded &&
                replacesEmbeddedSubtitles &&
                localConfig?.subtitleConfigurations?.isNotEmpty() == true

        val isHttp = uri != null &&
            (uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true))

        if (isHttp && uri != null) {
            val isAuthorizedNetworkProxyLoopback =
                uri.scheme.equals("http", ignoreCase = true) &&
                    uri.host == "127.0.0.1" &&
                    ("127.0.0.1" to uri.port) in NetworkStreamProxy.activeLoopbackTargets()
            return if (isAuthorizedNetworkProxyLoopback) {
                if (hasSideloadedSubtitles) {
                    proxyHttpSideloadedFactory.createMediaSource(mediaItem)
                } else {
                    proxyHttpDefaultFactory.createMediaSource(mediaItem)
                }
            } else {
                if (hasSideloadedSubtitles) {
                    httpSideloadedFactory.createMediaSource(mediaItem)
                } else {
                    httpDefaultFactory.createMediaSource(mediaItem)
                }
            }
        }

        return if (hasSideloadedSubtitles) {
            localSideloadedFactory.createMediaSource(mediaItem)
        } else {
            localDefaultFactory.createMediaSource(mediaItem)
        }
    }

    companion object {
        /**
         * Boolean extra inside `MediaItem.mediaMetadata.extras`. Defaults to `true` (remote
         * Jellyfin sideloaded streams replace embedded MKV tracks). Local Watch Together Hosts
         * set `false` so embedded MKV ASS subtitles coexist with local `.srt` sidecars.
         */
        const val EXTRA_REPLACES_EMBEDDED_SUBTITLES: String =
            "dev.spatialfin.extra.REPLACES_EMBEDDED_SUBTITLES"
    }
}

@UnstableApi
internal class DropTextTracksExtractor(private val delegate: Extractor) : Extractor {
    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)
    override fun init(output: ExtractorOutput) = delegate.init(DropTextExtractorOutput(output))
    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int =
        delegate.read(input, seekPosition)
    override fun seek(position: Long, timeUs: Long) = delegate.seek(position, timeUs)
    override fun release() = delegate.release()
    override fun getUnderlyingImplementation(): Extractor = delegate
}

@UnstableApi
private class DropTextExtractorOutput(private val delegate: ExtractorOutput) : ExtractorOutput {
    override fun track(id: Int, type: Int): TrackOutput {
        return if (type == C.TRACK_TYPE_TEXT) NoOpTrackOutput else delegate.track(id, type)
    }
    override fun endTracks() = delegate.endTracks()
    override fun seekMap(seekMap: SeekMap) = delegate.seekMap(seekMap)
}

@UnstableApi
private object NoOpTrackOutput : TrackOutput {
    override fun format(format: Format) = Unit
    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean): Int {
        val skip = ByteArray(length)
        val n = input.read(skip, 0, length)
        if (n == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
            throw java.io.EOFException()
        }
        return n
    }
    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
        sampleData(input, length, allowEndOfInput)
    override fun sampleData(data: ParsableByteArray, length: Int) { data.skipBytes(length) }
    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) { data.skipBytes(length) }
    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) = Unit
}
