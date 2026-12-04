package dev.jdtech.jellyfin.settings.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class AppPreferencesCacheSizeTest {
    @Test
    fun `untouched installs resolve form factor default and valid overrides are preserved`() {
        val prefs = AppPreferences(FakeSharedPreferences())
        assertEquals(64, prefs.imageCacheSize.defaultValue)
        assertEquals(32, prefs.effectiveImageCacheSizeMb(defaultMb = 32))
        assertEquals(64, prefs.effectiveImageCacheSizeMb(defaultMb = 64))

        prefs.setValue(prefs.imageCacheSize, 128)
        assertEquals(128, prefs.effectiveImageCacheSizeMb(defaultMb = 32))
        assertEquals(128, prefs.effectiveImageCacheSizeMb(defaultMb = 64))

        prefs.setValue(prefs.imageCacheSize, 0)
        assertEquals(32, prefs.effectiveImageCacheSizeMb(defaultMb = 32))

        prefs.setValue(prefs.imageCacheSize, -10)
        assertEquals(64, prefs.effectiveImageCacheSizeMb(defaultMb = 64))
    }
}
