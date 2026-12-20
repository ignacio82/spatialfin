package dev.jdtech.jellyfin.settings.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppPreferencesGlassesTest {

    @Test
    fun `phase 1 glasses and route sync preferences round trip with expected defaults`() {
        val prefs = AppPreferences(FakeSharedPreferences())

        assertFalse(prefs.getValue(prefs.glassesLockLandscapeMirroring))
        assertEquals(1.0f, prefs.getValue(prefs.glassesVirtualScale), 0.0001f)
        assertNull(prefs.getValue(prefs.audioRouteSyncProfilesJson))
        assertFalse(prefs.getValue(prefs.glassesHidEnabled))
        assertTrue(prefs.getValue(prefs.glassesAutoDim))
        assertFalse(prefs.getValue(prefs.glassesWearAutoPause))
        assertEquals("auto", prefs.getValue(prefs.glassesForceSdrTonemap))
        assertFalse(prefs.getValue(prefs.glassesHpdModeSwitchEnabled))
        assertEquals(60, prefs.getValue(prefs.glassesPreferredRefreshHz))
        assertNull(prefs.getValue(prefs.glassesVerifiedModesJson))

        prefs.setValue(prefs.glassesLockLandscapeMirroring, true)
        prefs.setValue(prefs.glassesVirtualScale, 0.85f)
        prefs.setValue(prefs.audioRouteSyncProfilesJson, """{"v":1,"routes":{"BLUETOOTH":-180}}""")
        prefs.setValue(prefs.glassesHidEnabled, true)
        prefs.setValue(prefs.glassesAutoDim, false)
        prefs.setValue(prefs.glassesWearAutoPause, true)
        prefs.setValue(prefs.glassesForceSdrTonemap, "on")
        prefs.setValue(prefs.glassesHpdModeSwitchEnabled, true)
        prefs.setValue(prefs.glassesPreferredRefreshHz, 120)
        prefs.setValue(prefs.glassesVerifiedModesJson, """{"v":1,"verified":[]}""")

        assertTrue(prefs.getValue(prefs.glassesLockLandscapeMirroring))
        assertEquals(0.85f, prefs.getValue(prefs.glassesVirtualScale), 0.0001f)
        assertEquals(
            """{"v":1,"routes":{"BLUETOOTH":-180}}""",
            prefs.getValue(prefs.audioRouteSyncProfilesJson),
        )
        assertTrue(prefs.getValue(prefs.glassesHidEnabled))
        assertFalse(prefs.getValue(prefs.glassesAutoDim))
        assertTrue(prefs.getValue(prefs.glassesWearAutoPause))
        assertEquals("on", prefs.getValue(prefs.glassesForceSdrTonemap))
        assertTrue(prefs.getValue(prefs.glassesHpdModeSwitchEnabled))
        assertEquals(120, prefs.getValue(prefs.glassesPreferredRefreshHz))
        assertEquals("""{"v":1,"verified":[]}""", prefs.getValue(prefs.glassesVerifiedModesJson))
    }

    @Test
    fun `phase 1 glasses keys stay excluded from XR_PLAYER_PREF_KEYS and Companion sync`() {
        val prefs = AppPreferences(FakeSharedPreferences())
        val keys = listOf(
            prefs.glassesLockLandscapeMirroring.backendName,
            prefs.glassesVirtualScale.backendName,
            prefs.audioRouteSyncProfilesJson.backendName,
            prefs.glassesHidEnabled.backendName,
            prefs.glassesAutoDim.backendName,
            prefs.glassesWearAutoPause.backendName,
            prefs.glassesForceSdrTonemap.backendName,
            prefs.glassesHpdModeSwitchEnabled.backendName,
            prefs.glassesPreferredRefreshHz.backendName,
            prefs.glassesVerifiedModesJson.backendName,
        )
        assertEquals(15, AppPreferences.XR_PLAYER_PREF_KEYS.size)
        for (key in keys) {
            assertFalse("$key must not be in XR_PLAYER_PREF_KEYS", key in AppPreferences.XR_PLAYER_PREF_KEYS)
            assertFalse("$key must not be Companion-syncable", isSyncableCompanionPreferenceKey(key))
        }
    }
}
