package dev.jdtech.jellyfin.player.beam.video

import android.content.Context
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

/**
 * Gate-3a-confirmed HDR->SDR [MediaCodecVideoRenderer] for external SDR DisplayPort glasses.
 *
 * Live verification on Pixel 11 Pro Fold (`yogi`) + Air 2 Pro confirmed that:
 * - HWC3 reports synthetic HDR capabilities (`supportedHdrTypes=[2,3,4]`) on the SDR Air 2 Pro.
 * - `c2.google.hevc.decoder` **honors** `KEY_COLOR_TRANSFER_REQUEST = COLOR_TRANSFER_SDR_VIDEO`
 *   in hardware for **HLG** (`outTransfer = 3 SDR_VIDEO`, `outStd = 1 BT.709`), keeping HLG zero-copy.
 * - `c2.google.hevc.decoder` **ignores** `KEY_COLOR_TRANSFER_REQUEST` for **HDR10 PQ**
 *   (`outTransfer = 6 PQ`, `outStd = 6 BT.2020`).
 *
 * Consequently, the process-scoped in-memory rejection cache is keyed on
 * `(decoderName, inputColorTransfer)` so HLG stays zero-copy on Tier 0 while HDR10 PQ routes
 * to Tier 1 `DefaultVideoFrameProcessor` SDR tone-mapping.
 */
@UnstableApi
class SdrTargetMediaCodecVideoRenderer(
    context: Context,
    mediaCodecSelector: MediaCodecSelector,
    allowedJoiningTimeMs: Long,
    eventHandler: Handler?,
    eventListener: VideoRendererEventListener?,
    maxDroppedFramesToNotify: Int,
    private val shouldRequestSdrTransfer: () -> Boolean,
    private val onSdrTransferRejected: (decoderName: String, inputColorTransfer: Int) -> Unit,
) : MediaCodecVideoRenderer(
    Builder(context)
        .setMediaCodecSelector(mediaCodecSelector)
        .setAllowedJoiningTimeMs(allowedJoiningTimeMs)
        .setEventHandler(eventHandler)
        .setEventListener(eventListener)
        .setMaxDroppedFramesToNotify(maxDroppedFramesToNotify),
) {

    @Volatile
    private var lastRequestedInputTransfer: Int = Format.NO_VALUE

    @Volatile
    private var activeDecoderName: String = ""

    @Volatile
    private var requestedSdrForCurrentCodec: Boolean = false

    override fun getMediaFormat(
        format: Format,
        codecMimeType: String,
        codecMaxValues: CodecMaxValues,
        codecOperatingRate: Float,
        deviceNeedsNoPostProcessWorkaround: Boolean,
        tunnelingAudioSessionId: Int,
    ): MediaFormat {
        val mediaFormat = super.getMediaFormat(
            format,
            codecMimeType,
            codecMaxValues,
            codecOperatingRate,
            deviceNeedsNoPostProcessWorkaround,
            tunnelingAudioSessionId,
        )
        val inputTransfer = format.colorInfo?.colorTransfer ?: Format.NO_VALUE
        lastRequestedInputTransfer = inputTransfer
        val isHdrInput = isHdrTransfer(inputTransfer)
        val shouldRequest = isHdrInput && shouldRequestSdrTransfer()
        requestedSdrForCurrentCodec = shouldRequest
        if (shouldRequest) {
            mediaFormat.setInteger(
                MediaFormat.KEY_COLOR_TRANSFER_REQUEST,
                MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
            )
            Timber.i(
                "GLASSES_RENDER requested hardware SDR tone-map inputTransfer=%d mime=%s",
                inputTransfer,
                codecMimeType,
            )
        }
        return mediaFormat
    }

    override fun onCodecInitialized(
        name: String,
        codec: MediaCodecAdapter.Configuration,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) {
        activeDecoderName = name
        super.onCodecInitialized(name, codec, initializedTimestampMs, initializationDurationMs)
    }

    override fun onOutputFormatChanged(format: Format, mediaFormat: MediaFormat?) {
        super.onOutputFormatChanged(format, mediaFormat)
        if (!requestedSdrForCurrentCodec || mediaFormat == null) return
        val inputTransfer = lastRequestedInputTransfer
        if (!isHdrTransfer(inputTransfer)) return
        val outputTransfer = if (mediaFormat.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
            mediaFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
        } else {
            Format.NO_VALUE
        }
        val decoder = activeDecoderName.ifBlank { codecInfo?.name.orEmpty() }
        if (isStillHdrOutput(outputTransfer)) {
            val newlyAdded = markDecoderTransferRejected(decoder, inputTransfer)
            Timber.i(
                "GLASSES_RENDER hardware SDR request ignored decoder=%s inTransfer=%d outTransfer=%d newlyRecorded=%s",
                decoder,
                inputTransfer,
                outputTransfer,
                newlyAdded,
            )
            onSdrTransferRejected(decoder, inputTransfer)
        } else if (outputTransfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO) {
            Timber.i(
                "GLASSES_RENDER hardware SDR tone-map active decoder=%s inTransfer=%d -> SDR",
                decoder,
                inputTransfer,
            )
        }
    }

    companion object {
        private val rejectedDecoderTransfers = ConcurrentHashMap.newKeySet<String>()

        fun cacheKey(decoderName: String, inputColorTransfer: Int): String =
            "${decoderName.trim().lowercase()}:$inputColorTransfer"

        fun markDecoderTransferRejected(decoderName: String, inputColorTransfer: Int): Boolean {
            if (decoderName.isBlank()) return false
            return rejectedDecoderTransfers.add(cacheKey(decoderName, inputColorTransfer))
        }

        fun isDecoderTransferRejected(decoderName: String, inputColorTransfer: Int): Boolean =
            decoderName.isNotBlank() &&
                cacheKey(decoderName, inputColorTransfer) in rejectedDecoderTransfers

        /**
         * Returns `true` if any hardware decoder in this process already rejected SDR transfer
         * for [inputColorTransfer] (e.g., `C.COLOR_TRANSFER_ST2084`), allowing subsequent launches
         * to pre-arm Tier 1 `DefaultVideoFrameProcessor` SDR tone-mapping before `prepare()`.
         */
        fun isInputTransferKnownRejected(inputColorTransfer: Int): Boolean {
            val suffix = ":$inputColorTransfer"
            return rejectedDecoderTransfers.any { it.endsWith(suffix) }
        }

        fun isHdrTransfer(transfer: Int): Boolean =
            transfer == C.COLOR_TRANSFER_ST2084 || transfer == C.COLOR_TRANSFER_HLG

        internal fun isStillHdrOutput(mediaFormatColorTransfer: Int): Boolean =
            mediaFormatColorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 ||
                mediaFormatColorTransfer == MediaFormat.COLOR_TRANSFER_HLG

        internal fun clearRejectedCacheForTesting() {
            rejectedDecoderTransfers.clear()
        }
    }
}
