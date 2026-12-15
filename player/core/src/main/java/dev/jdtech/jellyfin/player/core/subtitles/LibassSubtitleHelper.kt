package dev.jdtech.jellyfin.player.core.subtitles

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import timber.log.Timber

object LibassSubtitleHelper {

    fun shouldUseLibass(
        player: Player,
        preference: String,
    ): Boolean = shouldUseLibass(player = player, genres = emptyList(), preference = preference)

    fun shouldUseLibass(
        player: Player,
        genres: List<String> = emptyList(),
        preference: String = "auto",
    ): Boolean {
        if (!LibassRenderer.isAvailable()) {
            Timber.w("subtitle: useLibass=false — native libass library unavailable")
            return false
        }
        if (preference == "never") {
            Timber.i("subtitle: useLibass=false — pref=never")
            return false
        }

        val textGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        if (textGroups.isEmpty()) {
            Timber.i("subtitle: useLibass=false — no text tracks in media")
            return false
        }

        val selectedTextGroups =
            textGroups.filter { group ->
                (0 until group.length).any(group::isTrackSelected)
            }
        if (selectedTextGroups.isEmpty()) {
            Timber.i("subtitle: useLibass=false — subtitles not currently selected")
            return false
        }

        val hasCompatibleTrack =
            selectedTextGroups.any { group ->
                (0 until group.length).any { i ->
                    if (!group.isTrackSelected(i)) return@any false
                    val mime = group.getTrackFormat(i).sampleMimeType
                    isLibassCompatibleMime(mime)
                }
            }

        if (!hasCompatibleTrack) {
            val hasTranscodedTrack =
                selectedTextGroups.any { group ->
                    (0 until group.length).any { i ->
                        group.getTrackFormat(i).sampleMimeType == "application/x-media3-cues"
                    }
                }
            if (hasTranscodedTrack) {
                Timber.e(
                    "subtitle: useLibass=false — selected track shows application/x-media3-cues (Media3 subtitle transcoding active).",
                )
            } else {
                Timber.i("subtitle: useLibass=false — selected track is not libass-compatible (pref=%s)", preference)
            }
            return false
        }

        Timber.i(
            "subtitle: useLibass=true — selected compatible text track groups=%d pref=%s genres=%d",
            selectedTextGroups.size,
            preference,
            genres.size,
        )
        return true
    }

    internal fun isLibassCompatibleMime(mime: String?): Boolean =
        mime == MimeTypes.TEXT_SSA || mime == "text/x-ssa" ||
            mime == MimeTypes.APPLICATION_SUBRIP || mime == MimeTypes.TEXT_VTT ||
            mime == MimeTypes.APPLICATION_TX3G || mime == "application/x-quicktime-tx3g" ||
            mime == MimeTypes.APPLICATION_TTML
}
