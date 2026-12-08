@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.jdtech.jellyfin.settings.domain

import android.content.SharedPreferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AppPreferencesObserveTest {

    private lateinit var mainPrefs: InMemorySharedPreferences
    private lateinit var xrPrefs: InMemorySharedPreferences
    private lateinit var appPreferences: AppPreferences

    @Before
    fun setUp() {
        mainPrefs = InMemorySharedPreferences()
        xrPrefs = InMemorySharedPreferences()
        appPreferences = AppPreferences(mainPrefs, xrPrefs)
    }

    @Test
    fun `defaults for remote control preferences match design`() {
        assertFalse(appPreferences.getValue(appPreferences.remoteControlOtherUsers))
        assertTrue(appPreferences.getValue(appPreferences.remoteControlNotificationEnabled))
    }

    @Test
    fun `observe emits initial value and subsequent updates including SharedPreferences clear`() = runTest {
        val collected = mutableListOf<Boolean>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            appPreferences.observe(appPreferences.remoteControlOtherUsers)
                .take(3)
                .toList(collected)
        }

        appPreferences.setValue(appPreferences.remoteControlOtherUsers, true)
        mainPrefs.edit().clear().commit()

        job.join()
        assertEquals(listOf(false, true, false), collected)
    }

    @Test
    fun `observe routes XR player preference keys to xrPlayerSharedPreferences`() = runTest {
        assertEquals(
            appPreferences.getValue(appPreferences.xrPlayerPassthroughOpacity),
            appPreferences.observe(appPreferences.xrPlayerPassthroughOpacity).first(),
        )

        val collected = mutableListOf<Float>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            appPreferences.observe(appPreferences.xrPlayerPassthroughOpacity)
                .take(2)
                .toList(collected)
        }

        appPreferences.setValue(appPreferences.xrPlayerPassthroughOpacity, 0.42f)
        job.join()
        assertEquals(2, collected.size)
        assertEquals(0.42f, collected.last(), 0.001f)
    }

    @Test
    fun `remote control keys are main-process non-XR device-local keys`() {
        assertEquals("pref_remote_control_other_users", appPreferences.remoteControlOtherUsers.backendName)
        assertEquals(
            "pref_remote_control_notification_enabled",
            appPreferences.remoteControlNotificationEnabled.backendName,
        )
        assertFalse(appPreferences.remoteControlOtherUsers.backendName in AppPreferences.XR_PLAYER_PREF_KEYS)
        assertFalse(appPreferences.remoteControlNotificationEnabled.backendName in AppPreferences.XR_PLAYER_PREF_KEYS)
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()
        private val listeners = LinkedHashSet<SharedPreferences.OnSharedPreferenceChangeListener>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {
            if (listener != null) listeners.add(listener)
        }

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {
            if (listener != null) listeners.remove(listener)
        }

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }

            override fun commit(): Boolean {
                val changedKeys = ArrayList<String?>()
                if (clearAll) {
                    map.clear()
                    changedKeys.add(null)
                }
                for ((k, v) in pending) {
                    if (v == null) map.remove(k) else map[k] = v
                    changedKeys.add(k)
                }
                val snapshot = listeners.toList()
                for (key in changedKeys) {
                    for (listener in snapshot) {
                        listener.onSharedPreferenceChanged(this@InMemorySharedPreferences, key)
                    }
                }
                return true
            }

            override fun apply() {
                commit()
            }
        }
    }
}
