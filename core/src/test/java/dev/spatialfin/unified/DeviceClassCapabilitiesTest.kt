package dev.spatialfin.unified

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit test — validates the capability facade so callers don't have to test their own
 * `when (deviceClass)` branches. If a new capability is added, the expected values for each form
 * factor should land here too.
 */
class DeviceClassCapabilitiesTest {
    @Test fun `XR has voice, persisted panel pose, image crossfades, and deferred LLM init`() {
        val caps = DeviceClassCapabilities(DeviceClass.XR)
        assertTrue(caps.isXr)
        assertFalse(caps.isTv)
        assertFalse(caps.isPhone)
        assertTrue(caps.hasVoiceUi)
        assertFalse(caps.hasLeanback)
        assertTrue(caps.hasPersistedPanelPose)
        assertFalse(caps.canDisplayScannableQr)
        assertTrue(caps.useImageCrossfades)
        assertEquals(64, caps.defaultImageCacheSizeMb)
        assertFalse(caps.eagerInitLlm)
    }

    @Test fun `TV has Leanback, no voice UI, no crossfades, no eager LLM`() {
        val caps = DeviceClassCapabilities(DeviceClass.TV)
        assertTrue(caps.isTv)
        assertTrue(caps.hasLeanback)
        assertFalse(caps.hasVoiceUi)
        assertFalse(caps.useImageCrossfades)
        assertEquals(32, caps.defaultImageCacheSizeMb)
        assertFalse(caps.eagerInitLlm)
        assertFalse(caps.hasPersistedPanelPose)
        assertTrue(caps.canDisplayScannableQr)
    }

    @Test fun `Phone has voice UI, crossfades, and eager LLM`() {
        val caps = DeviceClassCapabilities(DeviceClass.PHONE)
        assertTrue(caps.isPhone)
        assertTrue(caps.hasVoiceUi)
        assertTrue(caps.useImageCrossfades)
        assertEquals(64, caps.defaultImageCacheSizeMb)
        assertTrue(caps.eagerInitLlm)
        assertFalse(caps.hasLeanback)
        assertFalse(caps.hasPersistedPanelPose)
        assertTrue(caps.canDisplayScannableQr)
    }
}
