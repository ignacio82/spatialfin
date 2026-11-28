package dev.jdtech.jellyfin.player.xr.voice

import dev.jdtech.jellyfin.player.session.voice.PlayerStateSnapshot
import dev.jdtech.jellyfin.player.session.voice.TheaterRoomChoice
import dev.jdtech.jellyfin.player.session.voice.VoiceScreenContext
import dev.jdtech.jellyfin.player.session.voice.XrPlayerAction
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TheaterVoiceGrammarTest {

    private fun activeTheaterState(
        screenContext: VoiceScreenContext = VoiceScreenContext.PLAYER,
        active: Boolean = true,
        currentRoom: String = "Living Room",
        audioTracks: List<String> = listOf("English - TrueHD 7.1", "Japanese - Stereo"),
    ): PlayerStateSnapshot = PlayerStateSnapshot(
        screenContext = screenContext,
        theaterAudioActive = active,
        theaterRoomName = currentRoom,
        theaterAvailableRooms = persistentListOf(
            TheaterRoomChoice("avr:living", "Living Room"),
            TheaterRoomChoice("avr:bedroom", "Big Bedroom"),
            TheaterRoomChoice("avr:studio", "Studio"),
        ),
        audioTrackNames = persistentListOf(*audioTracks.toTypedArray()),
    )

    @Test
    fun `returns null when Theater Audio is inactive or in Home Space`() {
        val inactive = activeTheaterState(active = false)
        assertNull(TheaterVoiceGrammar.match("switch audio to big bedroom", inactive))
        assertNull(TheaterVoiceGrammar.match("turn theater volume down 10 percent", inactive))
        assertNull(TheaterVoiceGrammar.match("toggle eq bypass", inactive))
        assertNull(TheaterVoiceGrammar.match("set upmix to neural height", inactive))
        assertNull(TheaterVoiceGrammar.match("switch back to headset audio", inactive))

        val homeSpace = activeTheaterState(screenContext = VoiceScreenContext.HOME, active = true)
        assertNull(TheaterVoiceGrammar.match("switch audio to big bedroom", homeSpace))
        assertNull(TheaterVoiceGrammar.match("mute", homeSpace))
    }

    @Test
    fun `matches headset fold-back phrases`() {
        val state = activeTheaterState()
        assertEquals(XrPlayerAction.ReturnToHeadsetAudio, TheaterVoiceGrammar.match("switch back to headset audio", state))
        assertEquals(XrPlayerAction.ReturnToHeadsetAudio, TheaterVoiceGrammar.match("headset audio", state))
        assertEquals(XrPlayerAction.ReturnToHeadsetAudio, TheaterVoiceGrammar.match("use headset speakers", state))
        assertEquals(XrPlayerAction.ReturnToHeadsetAudio, TheaterVoiceGrammar.match("disconnect theater audio", state))
        assertEquals(XrPlayerAction.ReturnToHeadsetAudio, TheaterVoiceGrammar.match("local audio", state))
    }

    @Test
    fun `matches room switch and yields to audio language tracks when room keyword omitted`() {
        val state = activeTheaterState()
        assertEquals(
            XrPlayerAction.SwitchTheaterRoom("avr:bedroom", "Big Bedroom"),
            TheaterVoiceGrammar.match("switch audio to big bedroom", state),
        )
        assertEquals(
            XrPlayerAction.SwitchTheaterRoom("avr:bedroom", "Big Bedroom"),
            TheaterVoiceGrammar.match("move theater audio to bedroom", state),
        )
        assertEquals(
            XrPlayerAction.SwitchTheaterRoom("avr:studio", "Studio"),
            TheaterVoiceGrammar.match("switch room to studio", state),
        )
        // Language / audio track names must NOT be swallowed by TheaterVoiceGrammar
        assertNull(TheaterVoiceGrammar.match("switch audio to japanese", state))
        assertNull(TheaterVoiceGrammar.match("switch audio to english", state))
        assertNull(TheaterVoiceGrammar.match("switch audio to spanish", state))
        // Unknown room name returns null
        assertNull(TheaterVoiceGrammar.match("switch room to kitchen", state))
    }

    @Test
    fun `matches AVR volume relative absolute and anchored mute commands`() {
        val state = activeTheaterState()
        assertEquals(
            XrPlayerAction.AdjustTheaterVolume(delta = -0.10f, muted = false),
            TheaterVoiceGrammar.match("turn theater volume down 10 percent", state),
        )
        assertEquals(
            XrPlayerAction.AdjustTheaterVolume(delta = 0.15f, muted = false),
            TheaterVoiceGrammar.match("turn volume up 15", state),
        )
        assertEquals(
            XrPlayerAction.AdjustTheaterVolume(percentage = 0.65f, muted = false),
            TheaterVoiceGrammar.match("set theater volume to 65 percent", state),
        )
        assertEquals(
            XrPlayerAction.AdjustTheaterVolume(delta = 0.10f, muted = false),
            TheaterVoiceGrammar.match("volume up", state),
        )
        assertEquals(
            XrPlayerAction.AdjustTheaterVolume(muted = true),
            TheaterVoiceGrammar.match("mute", state),
        )
        assertEquals(
            XrPlayerAction.AdjustTheaterVolume(muted = false),
            TheaterVoiceGrammar.match("unmute", state),
        )
        // Non-anchored casual sentence mentioning mute must not trigger
        assertNull(TheaterVoiceGrammar.match("why is this scene so mute right now", state))
    }

    @Test
    fun `matches anchored EQ bypass and all four upmix modes including native`() {
        val state = activeTheaterState()
        assertEquals(XrPlayerAction.SetTheaterEqBypass(null), TheaterVoiceGrammar.match("toggle eq bypass", state))
        assertEquals(XrPlayerAction.SetTheaterEqBypass(true), TheaterVoiceGrammar.match("enable eq bypass", state))
        assertEquals(XrPlayerAction.SetTheaterEqBypass(false), TheaterVoiceGrammar.match("disable eq bypass", state))
        assertEquals(XrPlayerAction.SetTheaterEqBypass(true), TheaterVoiceGrammar.match("turn off room eq", state))
        assertEquals(XrPlayerAction.SetTheaterEqBypass(false), TheaterVoiceGrammar.match("turn on room eq", state))

        assertEquals(XrPlayerAction.SetTheaterUpmixMode("neural_height"), TheaterVoiceGrammar.match("set upmix to neural height", state))
        assertEquals(XrPlayerAction.SetTheaterUpmixMode("dts_height_upmix"), TheaterVoiceGrammar.match("set upmix to dts height", state))
        assertEquals(XrPlayerAction.SetTheaterUpmixMode("all_channel_stereo"), TheaterVoiceGrammar.match("set upmix to all channel stereo", state))
        assertEquals(XrPlayerAction.SetTheaterUpmixMode("native"), TheaterVoiceGrammar.match("set upmix to native", state))
        assertEquals(XrPlayerAction.SetTheaterUpmixMode("native"), TheaterVoiceGrammar.match("turn off upmix", state))
        assertEquals(XrPlayerAction.SetTheaterUpmixMode("native"), TheaterVoiceGrammar.match("set upmix to direct", state))
        // Casual "native" without upmix context must not misfire
        assertNull(TheaterVoiceGrammar.match("is this native resolution", state))
    }
}
