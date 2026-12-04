package dev.spatialfin

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XrNavHostMountTrackerTest {

    @Test
    fun normalMountUnmountCycleReusesCanonicalKey() {
        val tracker = XrNavHostMountTracker()

        val firstKey = tracker.selectAvailableKey()
        assertEquals(XrNavHostMountTracker.CANONICAL_KEY, firstKey)
        tracker.markMounted(firstKey)
        assertEquals(1, tracker.activeMounts.value)

        tracker.markUnmounted(firstKey)
        assertEquals(0, tracker.activeMounts.value)

        val secondKey = tracker.selectAvailableKey()
        assertEquals(XrNavHostMountTracker.CANONICAL_KEY, secondKey)
    }

    @Test
    fun overlappingMountSelectsUniqueFallbackKeyWithoutCollision() {
        val tracker = XrNavHostMountTracker()

        val firstKey = tracker.selectAvailableKey()
        tracker.markMounted(firstKey)

        // Simulates an outgoing SpatialComposeView that has not yet detached/disposed.
        val secondKey = tracker.selectAvailableKey()
        assertEquals("${XrNavHostMountTracker.CANONICAL_KEY}_fallback_1", secondKey)
        tracker.markMounted(secondKey)
        assertEquals(2, tracker.activeMounts.value)

        val thirdKey = tracker.selectAvailableKey()
        assertEquals("${XrNavHostMountTracker.CANONICAL_KEY}_fallback_2", thirdKey)

        // Once the first provider releases, canonical key is available again.
        tracker.markUnmounted(firstKey)
        assertEquals(XrNavHostMountTracker.CANONICAL_KEY, tracker.selectAvailableKey())

        tracker.markUnmounted(secondKey)
        assertEquals(0, tracker.activeMounts.value)
    }

    @Test
    fun awaitAllUnmountedSuspendsUntilOutgoingUnmountCommits() = runTest {
        val tracker = XrNavHostMountTracker()
        val key = tracker.selectAvailableKey()
        tracker.markMounted(key)

        val waiter = async { tracker.awaitAllUnmounted(timeoutMs = 1_000L) }
        delay(50L)
        assertFalse(waiter.isCompleted)

        tracker.markUnmounted(key)
        assertTrue(waiter.await())
    }

    @Test
    fun awaitAllUnmountedReturnsFalseOnTimeout() = runTest {
        val tracker = XrNavHostMountTracker()
        tracker.markMounted(XrNavHostMountTracker.CANONICAL_KEY)

        val cleared = tracker.awaitAllUnmounted(timeoutMs = 50L)
        assertFalse(cleared)
    }
}
