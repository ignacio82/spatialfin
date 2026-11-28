package dev.jdtech.jellyfin.player.xr.voice

import dev.jdtech.jellyfin.models.MediaStreamLanguage
import dev.jdtech.jellyfin.player.session.voice.PlayerStateSnapshot
import dev.jdtech.jellyfin.player.session.voice.TheaterRoomChoice
import dev.jdtech.jellyfin.player.session.voice.VoiceScreenContext
import dev.jdtech.jellyfin.player.session.voice.XrPlayerAction
import java.util.Locale

/**
 * Deterministic offline voice grammar for Theater Audio (Split A/V AVR) commands during
 * active Galaxy XR Full Space playback.
 *
 * Scoped strictly to `VoiceScreenContext.PLAYER && playerState.theaterAudioActive`. Runs
 * inside [SpatialCommandCoordinator.parse] after [MusicVoiceGrammar.match] and before
 * `exactKeywordMatch` so Theater AVR volume, mute, room switching, EQ bypass, upmix mode,
 * and headset fold-back resolve offline with zero LLM overhead and without mutating local
 * Android `STREAM_MUSIC`.
 */
internal object TheaterVoiceGrammar {

    private val HEADSET_FOLD_BACK_PHRASES: Set<String> = setOf(
        "switch back to headset",
        "switch back to headset audio",
        "switch to headset",
        "switch to headset audio",
        "switch audio to headset",
        "switch audio back to headset",
        "return to headset",
        "return to headset audio",
        "headset audio",
        "use headset",
        "use headset speakers",
        "use headset audio",
        "disconnect theater audio",
        "disconnect theater",
        "stop theater audio",
        "local audio",
        "switch to local audio",
        "play on headset",
    )

    private val MUTE_EXACT_PHRASES: Set<String> = setOf(
        "mute",
        "mute audio",
        "mute theater",
        "mute theater audio",
        "mute volume",
        "mute the volume",
        "mute speakers",
        "mute the speakers",
    )

    private val UNMUTE_EXACT_PHRASES: Set<String> = setOf(
        "unmute",
        "unmute audio",
        "unmute theater",
        "unmute theater audio",
        "unmute volume",
        "unmute the volume",
        "unmute speakers",
        "unmute the speakers",
    )

    private val SWITCH_ROOM_REGEX = Regex(
        "^(?:please\\s+)?(?:switch|move|change|route)\\s+(?:the\\s+)?(?:(theater|avr)\\s+)?(?:(room)\\s+to|audio\\s+to)\\s+(?:the\\s+)?(.+)$",
    )

    private val PLAY_IN_ROOM_REGEX = Regex(
        "^(?:please\\s+)?play\\s+(?:(?:theater|avr)\\s+)?audio\\s+in\\s+(?:the\\s+)?(.+)$",
    )

    private val NON_ALNUM = Regex("[^a-z0-9\\s]")
    private val MULTI_SPACE = Regex("\\s+")

    fun match(normalized: String, playerState: PlayerStateSnapshot): XrPlayerAction? {
        if (playerState.screenContext != VoiceScreenContext.PLAYER || !playerState.theaterAudioActive) {
            return null
        }

        // 1. Headset Fold-Back
        if (normalized in HEADSET_FOLD_BACK_PHRASES) {
            return XrPlayerAction.ReturnToHeadsetAudio
        }

        // 2. Room Switching (yield to audio language tracks when no explicit room/theater keyword is spoken)
        matchRoomSwitch(normalized, playerState)?.let { return it }

        // 3. EQ Bypass (anchored on eq / equalizer / room eq)
        matchEqBypass(normalized)?.let { return it }

        // 4. Upmix Mode (native, all_channel_stereo, dts_height_upmix, neural_height)
        matchUpmixMode(normalized)?.let { return it }

        // 5. AVR Volume & Mute
        matchVolumeOrMute(normalized)?.let { return it }

        return null
    }

    private fun matchRoomSwitch(
        normalized: String,
        playerState: PlayerStateSnapshot,
    ): XrPlayerAction? {
        val explicitRoomOrTheater: Boolean
        val rawTarget: String
        val sw = SWITCH_ROOM_REGEX.matchEntire(normalized)
        if (sw != null) {
            explicitRoomOrTheater = sw.groupValues[1].isNotEmpty() || sw.groupValues[2].isNotEmpty()
            rawTarget = sw.groupValues[3].trim()
        } else {
            val playIn = PLAY_IN_ROOM_REGEX.matchEntire(normalized) ?: return null
            explicitRoomOrTheater = normalized.contains("theater") || normalized.contains("avr")
            rawTarget = playIn.groupValues[1].trim()
        }

        val cleanedTarget = rawTarget
            .removeSuffix(" room")
            .takeIf { it.isNotBlank() }
            ?: rawTarget
        if (cleanedTarget.isBlank()) return null

        // Yield to audio track language selection unless user explicitly said "room" / "theater" / "avr"
        if (!explicitRoomOrTheater && isLikelyAudioTrackOrLanguage(rawTarget, playerState)) {
            return null
        }

        val matchedRoom = resolveRoomChoice(rawTarget, cleanedTarget, playerState) ?: return null
        return XrPlayerAction.SwitchTheaterRoom(
            receiverId = matchedRoom.receiverId,
            roomName = matchedRoom.roomName,
        )
    }

    private fun isLikelyAudioTrackOrLanguage(
        target: String,
        playerState: PlayerStateSnapshot,
    ): Boolean {
        val tokens = target.split(' ').filter { it.isNotBlank() }
        if (tokens.isEmpty()) return false
        if (MediaStreamLanguage.isKnownLanguage(target) || tokens.any { MediaStreamLanguage.isKnownLanguage(it) }) {
            return true
        }
        return playerState.audioTrackNames.any { track ->
            val normTrack = normalizeName(track)
            normTrack.isNotEmpty() && (normTrack == target || normTrack.contains(target))
        }
    }

    private fun resolveRoomChoice(
        rawTarget: String,
        cleanedTarget: String,
        playerState: PlayerStateSnapshot,
    ): TheaterRoomChoice? {
        val rooms = playerState.theaterAvailableRooms
        if (rooms.isEmpty()) return null
        val currentName = playerState.theaterRoomName?.let(::normalizeName)

        // Prefer non-current rooms on ties so "switch audio to bedroom" jumps away from current room if ambiguous
        val ordered = rooms.sortedBy { room ->
            if (currentName != null && normalizeName(room.roomName) == currentName) 1 else 0
        }

        // Tier 1: Exact case-insensitive / normalized match
        ordered.firstOrNull { room ->
            val norm = normalizeName(room.roomName)
            norm == rawTarget || norm == cleanedTarget
        }?.let { return it }

        // Tier 2: Token or substring match (ignoring rooms whose normalized name is blank)
        val targetTokens = cleanedTarget.split(' ').filter { it.isNotBlank() }.toSet()
        return ordered.firstOrNull { room ->
            val norm = normalizeName(room.roomName)
            if (norm.isBlank()) return@firstOrNull false
            val roomTokens = norm.split(' ').filter { it.isNotBlank() }.toSet()
            norm.contains(cleanedTarget) ||
                (norm.length >= 3 && rawTarget.contains(norm)) ||
                (targetTokens.isNotEmpty() && targetTokens.all { it in roomTokens })
        }
    }

    private fun matchEqBypass(normalized: String): XrPlayerAction? {
        val mentionsEq = Regex("\\b(?:room\\s+)?(?:eq|equalizer)\\b").containsMatchIn(normalized)
        if (!mentionsEq) return null

        val mentionsBypass = normalized.contains("bypass")
        return when {
            normalized.contains("toggle") -> XrPlayerAction.SetTheaterEqBypass(enabled = null)
            mentionsBypass && (normalized.contains("off") || normalized.contains("disable")) ->
                XrPlayerAction.SetTheaterEqBypass(enabled = false)
            mentionsBypass -> XrPlayerAction.SetTheaterEqBypass(enabled = true)
            normalized.contains("off") || normalized.contains("disable") ->
                XrPlayerAction.SetTheaterEqBypass(enabled = true)
            normalized.contains("on") || normalized.contains("enable") ->
                XrPlayerAction.SetTheaterEqBypass(enabled = false)
            else -> null
        }
    }

    private fun matchUpmixMode(normalized: String): XrPlayerAction? {
        val mentionsUpmixContext = normalized.contains("upmix") ||
            normalized.contains("up mix") ||
            normalized.contains("upmixer") ||
            normalized.contains("surround mode") ||
            normalized.contains("sound mode")

        return when {
            normalized.contains("neural height") ||
                normalized.contains("neural upmix") ||
                (mentionsUpmixContext && normalized.contains("neural")) ->
                XrPlayerAction.SetTheaterUpmixMode("neural_height")

            normalized.contains("dts height") ||
                normalized.contains("dts upmix") ||
                normalized.contains("dts neural") ||
                (mentionsUpmixContext && normalized.contains("dts")) ->
                XrPlayerAction.SetTheaterUpmixMode("dts_height_upmix")

            normalized.contains("all channel stereo") ||
                normalized.contains("multi channel stereo") ||
                normalized.contains("multichannel stereo") ||
                (mentionsUpmixContext && normalized.contains("stereo")) ->
                XrPlayerAction.SetTheaterUpmixMode("all_channel_stereo")

            normalized in setOf(
                "native upmix",
                "turn off upmix",
                "disable upmix",
                "upmix off",
                "no upmix",
                "direct upmix",
            ) || (
                mentionsUpmixContext && (
                    normalized.contains("native") ||
                        normalized.contains("direct") ||
                        normalized.contains("off") ||
                        normalized.contains("disable") ||
                        normalized.contains("none")
                    )
                ) ->
                XrPlayerAction.SetTheaterUpmixMode("native")

            else -> null
        }
    }

    private fun matchVolumeOrMute(normalized: String): XrPlayerAction? {
        if (normalized in MUTE_EXACT_PHRASES) {
            return XrPlayerAction.AdjustTheaterVolume(muted = true)
        }
        if (normalized in UNMUTE_EXACT_PHRASES) {
            return XrPlayerAction.AdjustTheaterVolume(muted = false)
        }

        val parsed = SpatialCommandCoordinator.parseVolumeAdjustmentSpec(normalized) ?: return null
        return XrPlayerAction.AdjustTheaterVolume(
            percentage = parsed.percentage,
            delta = parsed.delta,
            muted = false,
        )
    }

    private fun normalizeName(raw: String): String =
        raw.trim()
            .lowercase(Locale.US)
            .replace(NON_ALNUM, " ")
            .replace(MULTI_SPACE, " ")
            .trim()
}
