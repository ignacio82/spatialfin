package dev.spatialfin.unified.remote

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemotePlaybackArbitrationTest {

    @Test
    fun `local playback active emits true immediately and debounces false by 1500ms`() = runTest {
        val video = MutableStateFlow(false)
        val ma = MutableStateFlow(false)
        val jfAudio = MutableStateFlow(false)
        val cast = MutableStateFlow(false)
        val fcastIn = MutableStateFlow(false)
        val sendspin = MutableStateFlow(false)

        val emissions = mutableListOf<Boolean>()
        val job = launch {
            isLocalPlaybackActiveFlow(
                activeVideoFlow = video,
                maPlayingFlow = ma,
                jellyfinAudioPlayingFlow = jfAudio,
                castActiveFlow = cast,
                fcastInboundActiveFlow = fcastIn,
                sendspinPlayingFlow = sendspin,
                releaseDebounceMs = 1_500L,
            ).collect { emissions.add(it) }
        }

        // Initial false arrives after 1500ms debounce
        advanceTimeBy(1_500L)
        runCurrent()
        assertEquals(listOf(false), emissions)

        // Any active local playback flips to true immediately
        ma.value = true
        runCurrent()
        assertEquals(listOf(false, true), emissions)

        // Inter-track gap (<1500ms) does not drop back to false
        ma.value = false
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(listOf(false, true), emissions)

        ma.value = true
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(listOf(false, true), emissions)

        // Sustained stop (>=1500ms) releases local occupancy
        ma.value = false
        advanceTimeBy(1_500L)
        runCurrent()
        assertEquals(listOf(false, true, false), emissions)

        // Each remaining engine triggers occupancy immediately
        sendspin.value = true
        runCurrent()
        assertEquals(true, emissions.last())

        job.cancel()
    }

    @Test
    fun `decideRemoteMediaSessionBinding enforces foreground start, keeps notification alive when paused from shade, and unbinds if backgrounded while paused`() {
        // Never starts from background when not yet bound
        assertFalse(
            decideRemoteMediaSessionBinding(
                RemoteMediaBindingInput(
                    isCurrentlyBound = false,
                    isAppInForeground = false,
                    hasOwnUserSession = true,
                    isRemotePaused = false,
                    wasBackgroundedWhilePaused = false,
                    isBackgroundPausedIdleExpired = false,
                    isLocalPlaybackActive = false,
                    isAppLocked = false,
                    isNotificationEnabled = true,
                    isSuppressedForCurrentSession = false,
                ),
            ),
        )

        // Starts in foreground when own-user session exists and unlocked
        assertTrue(
            decideRemoteMediaSessionBinding(
                RemoteMediaBindingInput(
                    isCurrentlyBound = false,
                    isAppInForeground = true,
                    hasOwnUserSession = true,
                    isRemotePaused = true,
                    wasBackgroundedWhilePaused = false,
                    isBackgroundPausedIdleExpired = false,
                    isLocalPlaybackActive = false,
                    isAppLocked = false,
                    isNotificationEnabled = true,
                    isSuppressedForCurrentSession = false,
                ),
            ),
        )

        // Remains bound in background while actively playing
        assertTrue(
            decideRemoteMediaSessionBinding(
                RemoteMediaBindingInput(
                    isCurrentlyBound = true,
                    isAppInForeground = false,
                    hasOwnUserSession = true,
                    isRemotePaused = false,
                    wasBackgroundedWhilePaused = false,
                    isBackgroundPausedIdleExpired = false,
                    isLocalPlaybackActive = false,
                    isAppLocked = false,
                    isNotificationEnabled = true,
                    isSuppressedForCurrentSession = false,
                ),
            ),
        )

        // Tapping Pause from the notification shade while already in background keeps session alive so Play works
        assertTrue(
            decideRemoteMediaSessionBinding(
                RemoteMediaBindingInput(
                    isCurrentlyBound = true,
                    isAppInForeground = false,
                    hasOwnUserSession = true,
                    isRemotePaused = true,
                    wasBackgroundedWhilePaused = false,
                    isBackgroundPausedIdleExpired = false,
                    isLocalPlaybackActive = false,
                    isAppLocked = false,
                    isNotificationEnabled = true,
                    isSuppressedForCurrentSession = false,
                ),
            ),
        )

        // Immediately unbinds when backgrounded while already paused OR when background paused idle timeout expires
        assertFalse(
            decideRemoteMediaSessionBinding(
                RemoteMediaBindingInput(
                    isCurrentlyBound = true,
                    isAppInForeground = false,
                    hasOwnUserSession = true,
                    isRemotePaused = true,
                    wasBackgroundedWhilePaused = true,
                    isBackgroundPausedIdleExpired = false,
                    isLocalPlaybackActive = false,
                    isAppLocked = false,
                    isNotificationEnabled = true,
                    isSuppressedForCurrentSession = false,
                ),
            ),
        )
        assertFalse(
            decideRemoteMediaSessionBinding(
                RemoteMediaBindingInput(
                    isCurrentlyBound = true,
                    isAppInForeground = false,
                    hasOwnUserSession = true,
                    isRemotePaused = true,
                    wasBackgroundedWhilePaused = false,
                    isBackgroundPausedIdleExpired = true,
                    isLocalPlaybackActive = false,
                    isAppLocked = false,
                    isNotificationEnabled = true,
                    isSuppressedForCurrentSession = false,
                ),
            ),
        )

        // Unbinds on App Lock, local playback, disabled setting, or local Stop suppression
        val baseBound = RemoteMediaBindingInput(
            isCurrentlyBound = true,
            isAppInForeground = true,
            hasOwnUserSession = true,
            isRemotePaused = false,
            wasBackgroundedWhilePaused = false,
            isBackgroundPausedIdleExpired = false,
            isLocalPlaybackActive = false,
            isAppLocked = false,
            isNotificationEnabled = true,
            isSuppressedForCurrentSession = false,
        )
        assertFalse(decideRemoteMediaSessionBinding(baseBound.copy(isAppLocked = true)))
        assertFalse(decideRemoteMediaSessionBinding(baseBound.copy(isLocalPlaybackActive = true)))
        assertFalse(decideRemoteMediaSessionBinding(baseBound.copy(isNotificationEnabled = false)))
        assertFalse(decideRemoteMediaSessionBinding(baseBound.copy(isSuppressedForCurrentSession = true)))
        assertFalse(decideRemoteMediaSessionBinding(baseBound.copy(hasOwnUserSession = false)))
    }
}
