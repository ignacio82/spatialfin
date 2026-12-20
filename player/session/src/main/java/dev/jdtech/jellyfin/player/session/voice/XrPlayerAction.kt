package dev.jdtech.jellyfin.player.session.voice

sealed interface XrPlayerAction {
    data object Play : XrPlayerAction

    data object Pause : XrPlayerAction

    data object TogglePlayPause : XrPlayerAction

    data class SeekForward(val seconds: Int = 15) : XrPlayerAction

    data class SeekBackward(val seconds: Int = 10) : XrPlayerAction

    data class SeekTo(val positionSeconds: Long) : XrPlayerAction

    data object SkipIntro : XrPlayerAction

    data object SkipOutro : XrPlayerAction

    data object NextEpisode : XrPlayerAction

    data object PreviousEpisode : XrPlayerAction

    data class SetSpeed(val speed: Float) : XrPlayerAction

    data class SetQuality(val maxBitrate: Long) : XrPlayerAction

    data class SelectAudioTrack(
        val language: String? = null,
        val index: Int? = null,
        val secondaryAction: XrPlayerAction? = null,
    ) : XrPlayerAction

    data class SelectSubtitleTrack(
        val language: String? = null,
        val index: Int? = null,
        val secondaryAction: XrPlayerAction? = null,
    ) : XrPlayerAction

    data class ResolveDisambiguation(
        val query: String,
        val originalTranscript: String,
    ) : XrPlayerAction


    data object DisableSubtitles : XrPlayerAction

    data class Search(val query: String, val autoPlay: Boolean = false) : XrPlayerAction

    data class SelectOption(val index: Int) : XrPlayerAction

    data object OpenSyncPlay : XrPlayerAction

    data object CreateSyncPlayGroup : XrPlayerAction

    data class JoinSyncPlayGroup(
        val groupName: String? = null,
        val selectionIndex: Int? = null,
    ) : XrPlayerAction

    data object LeaveSyncPlayGroup : XrPlayerAction

    data object RefreshSyncPlay : XrPlayerAction

    data class AdjustVolume(val percentage: Float? = null, val delta: Float? = null) : XrPlayerAction

    data class AdjustScale(val delta: Float? = null, val reset: Boolean = false) : XrPlayerAction

    data class AdjustDistance(val delta: Float? = null, val reset: Boolean = false) : XrPlayerAction

    data object ResetScreenPlacement : XrPlayerAction

    data object GoHome : XrPlayerAction

    data object CloseApp : XrPlayerAction

    data object GoBack : XrPlayerAction

    data object ShowControls : XrPlayerAction

    data object HideControls : XrPlayerAction

    data object ReportCurrentTime : XrPlayerAction

    data object ReportRemainingTime : XrPlayerAction

    data object ReportEndTime : XrPlayerAction

    data object ReportCurrentMedia : XrPlayerAction

    data object ReportPassthroughStatus : XrPlayerAction

    data class SetPassthrough(val enabled: Boolean) : XrPlayerAction

    data object TogglePassthrough : XrPlayerAction

    data class SetPassthroughOpacity(val opacity: Float) : XrPlayerAction

    data class SetCurvedScreen(val enabled: Boolean) : XrPlayerAction

    data object ToggleCurvedScreen : XrPlayerAction

    data class SetScreenCurvePreset(val presetKey: String) : XrPlayerAction

    data class AdjustSubtitleOffset(val deltaMs: Long? = null, val reset: Boolean = false) : XrPlayerAction

    data class AdjustAudioOffset(val deltaMs: Long? = null, val reset: Boolean = false) : XrPlayerAction

    data object ResetSyncOffsets : XrPlayerAction

    data class SetStatsForNerds(val enabled: Boolean) : XrPlayerAction

    data object ToggleStatsForNerds : XrPlayerAction

    data class ChatQuery(val query: String) : XrPlayerAction

    /**
     * Cast the currently-playing item to an FCast receiver.
     * - [name] is the receiver display name (mDNS instance name or user-configured alias).
     *   When null the resolver should prompt for a picker.
     * - [host] / [port] override discovery when supplied — used by manual-IP entry.
     */
    data class CastToFCastReceiver(
        val name: String? = null,
        val host: String? = null,
        val port: Int? = null,
    ) : XrPlayerAction

    /** Stop casting and clean up the FCast sender connection. No-op if nothing is being cast. */
    data object StopFCastCasting : XrPlayerAction

    // --- Music Assistant transport ------------------------------------------
    // Distinct from the video Play/Pause/Next* actions: these target the active
    // Music Assistant player (the audio surface) rather than the video player,
    // so the dispatch never collides with on-screen playback. Resolved when
    // music is the active surface (HOME) — see MusicVoiceGrammar.

    /** Toggle play/pause on the active Music Assistant player. */
    data object MusicPlayPause : XrPlayerAction

    /** Pause the active Music Assistant player. */
    data object MusicPause : XrPlayerAction

    /** Resume the active Music Assistant player. */
    data object MusicResume : XrPlayerAction

    /** Skip to the next track on the active Music Assistant queue. */
    data object MusicNext : XrPlayerAction

    /** Skip to the previous track on the active Music Assistant queue. */
    data object MusicPrevious : XrPlayerAction

    /** Adjust the active Music Assistant player's volume (absolute [percentage] 0–1 or relative [delta]). */
    data class MusicAdjustVolume(val percentage: Float? = null, val delta: Float? = null) : XrPlayerAction

    /** Speak what's currently playing on Music Assistant ("what's playing", "what song is this"). */
    data object MusicReportNowPlaying : XrPlayerAction

    // --- Theater Audio (Split A/V AVR) controls -----------------------------
    data class SwitchTheaterRoom(
        val receiverId: String,
        val roomName: String,
    ) : XrPlayerAction

    data object ReturnToHeadsetAudio : XrPlayerAction

    data class AdjustTheaterVolume(
        val percentage: Float? = null,
        val delta: Float? = null,
        val muted: Boolean? = null,
    ) : XrPlayerAction

    data class SetTheaterEqBypass(
        val enabled: Boolean? = null,
    ) : XrPlayerAction

    data class SetTheaterUpmixMode(
        val mode: String,
    ) : XrPlayerAction

    // --- External DisplayPort / XREAL Air Glasses controls ------------------
    data class SetGlassesBrightness(val levelFraction: Float) : XrPlayerAction

    data class AdjustGlassesBrightness(val delta: Float) : XrPlayerAction

    data class SetGlassesTint(val level: String) : XrPlayerAction

    data class Unrecognized(val transcript: String) : XrPlayerAction
}
