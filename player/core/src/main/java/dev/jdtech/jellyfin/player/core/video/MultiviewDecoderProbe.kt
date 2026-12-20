package dev.jdtech.jellyfin.player.core.video

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build

/**
 * Capability probe determining whether this device advertises a hardware MV-HEVC multiview
 * video decoder (`"video/mv-hevc"`). Cached once per process; live Gate 3a testing confirmed
 * `false` on Pixel 11 Pro Fold (`yogi`).
 */
object MultiviewDecoderProbe {

    private const val MIME_MV_HEVC = "video/mv-hevc"

    data class CodecDescriptor(
        val name: String,
        val isEncoder: Boolean,
        val isSoftwareOnly: Boolean,
        val supportedTypes: List<String>,
    )

    @Volatile
    private var cachedResult: Boolean? = null

    fun supportsHardwareMultiviewHevc(): Boolean {
        cachedResult?.let { return it }
        val result = evaluateCodecs(querySystemCodecs())
        cachedResult = result
        return result
    }

    internal fun evaluateCodecs(codecs: List<CodecDescriptor>): Boolean =
        codecs.any { codec ->
            !codec.isEncoder &&
                !codec.isSoftwareOnly &&
                codec.supportedTypes.any { it.equals(MIME_MV_HEVC, ignoreCase = true) }
        }

    internal fun resetCacheForTesting() {
        cachedResult = null
    }

    private fun querySystemCodecs(): List<CodecDescriptor> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        return runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.map { info: MediaCodecInfo ->
                CodecDescriptor(
                    name = info.name,
                    isEncoder = info.isEncoder,
                    isSoftwareOnly = info.isSoftwareOnly,
                    supportedTypes = info.supportedTypes.toList(),
                )
            }
        }.getOrDefault(emptyList())
    }
}
