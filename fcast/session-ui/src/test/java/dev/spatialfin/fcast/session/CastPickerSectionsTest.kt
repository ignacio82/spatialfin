package dev.spatialfin.fcast.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CastPickerSectionsTest {

    @Test
    fun hidesTheaterAudioAvrWhenSplitAvIsOff() {
        val sections = resolveCastPickerSections(
            showSplitAvOption = true,
            splitAvMode = false,
            allowTheaterAudioProtocol = true,
            allowFCastProtocol = true,
            allowGoogleCastProtocol = true,
            allowAirPlayProtocol = true,
            hasGoogleCastReceivers = true,
            hasAirPlayReceivers = true,
        )

        assertFalse(sections.splitAvActive)
        assertFalse(sections.showTheaterAudio)
        assertTrue(sections.showFCast)
        assertFalse(sections.showSpatialFinSplitClientsHeader)
        assertTrue(sections.showGoogleCast)
        assertTrue(sections.showAirPlay)
    }

    @Test
    fun showsTheaterAudioAvrAndAlternativeSpatialFinClientsWhenSplitAvIsOn() {
        val sections = resolveCastPickerSections(
            showSplitAvOption = true,
            splitAvMode = true,
            allowTheaterAudioProtocol = true,
            allowFCastProtocol = true,
            allowGoogleCastProtocol = true,
            allowAirPlayProtocol = true,
            hasGoogleCastReceivers = true,
            hasAirPlayReceivers = true,
        )

        assertTrue(sections.splitAvActive)
        assertTrue(sections.showTheaterAudio)
        assertTrue(sections.showFCast)
        assertTrue(sections.showSpatialFinSplitClientsHeader)
        assertFalse(sections.showGoogleCast)
        assertFalse(sections.showAirPlay)
    }

    @Test
    fun hidesSplitAvAndTheaterAudioWhenSplitAvOptionDisabled() {
        val sections = resolveCastPickerSections(
            showSplitAvOption = false,
            splitAvMode = true,
            allowTheaterAudioProtocol = true,
            allowFCastProtocol = true,
            allowGoogleCastProtocol = true,
            allowAirPlayProtocol = false,
            hasGoogleCastReceivers = true,
            hasAirPlayReceivers = false,
        )

        assertFalse(sections.splitAvActive)
        assertFalse(sections.showTheaterAudio)
        assertFalse(sections.showSpatialFinSplitClientsHeader)
        assertTrue(sections.showGoogleCast)
    }

    @Test
    fun guideUrlPointsToTheaterAudioGuide() {
        assertEquals(
            "https://spatialfin.martinez.fyi/guides/theater-audio/",
            THEATER_AUDIO_GUIDE_URL,
        )
    }
}
