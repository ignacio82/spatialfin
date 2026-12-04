package dev.jdtech.jellyfin.core.diagnostics

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CrashContextSnapshotTest {
    @Before
    fun setUp() {
        CrashContextSnapshot.resetForTesting()
    }

    @After
    fun tearDown() {
        CrashContextSnapshot.resetForTesting()
    }

    @Test
    fun `ring buffer retains only the last 20 routes in FIFO order`() {
        for (i in 1..25) {
            CrashContextSnapshot.recordRoute("dev.spatialfin.Route$i")
        }

        val routes = CrashContextSnapshot.snapshotRoutesForTesting()
        assertEquals(20, routes.size)
        assertEquals("Route6", routes.first())
        assertEquals("Route25", routes.last())
    }

    @Test
    fun `recordRoute strips package prefixes and rejects URLs and arguments`() {
        CrashContextSnapshot.recordRoute("dev.spatialfin.ShowRoute(showId=1234)")
        CrashContextSnapshot.recordRoute("https://user:pass@server.local/items/123?api_key=secret")
        CrashContextSnapshot.recordRoute("BeamNavEntry.Home")

        val routes = CrashContextSnapshot.snapshotRoutesForTesting()
        assertEquals(listOf("ShowRoute", "Home"), routes)

        val formatted = CrashContextSnapshot.format()
        assertFalse(formatted.contains("1234"))
        assertFalse(formatted.contains("secret"))
        assertFalse(formatted.contains("server.local"))
    }

    @Test
    fun `format includes deviceClass xrSpaceMode sessionMode and recent routes`() {
        CrashContextSnapshot.updateContext(
            deviceClass = "XR",
            xrSpaceMode = "FULL",
            sessionMode = "SERVER_AUTHENTICATED",
        )
        CrashContextSnapshot.recordRoute("HomeRoute")
        CrashContextSnapshot.recordRoute("ShowRoute")

        val formatted = CrashContextSnapshot.format()
        assertTrue(formatted.contains("DeviceClass: XR"))
        assertTrue(formatted.contains("XrSpaceMode: FULL"))
        assertTrue(formatted.contains("SessionMode: SERVER_AUTHENTICATED"))
        assertTrue(formatted.contains("HomeRoute -> ShowRoute"))
    }
}
