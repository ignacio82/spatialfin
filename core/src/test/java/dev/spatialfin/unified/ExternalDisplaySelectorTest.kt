package dev.spatialfin.unified

import android.hardware.display.DeviceProductInfo
import android.view.Display
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalDisplaySelectorTest {

    @Test
    fun `evaluateEligibility rejects default, invalid, non-presentation, private, and internal sink displays`() {
        assertEquals(
            "default_display",
            ExternalDisplaySelector.evaluateEligibility(
                displayId = Display.DEFAULT_DISPLAY,
                isValid = true,
                flags = Display.FLAG_PRESENTATION,
                connectionToSinkType = DeviceProductInfo.CONNECTION_TO_SINK_DIRECT,
            ),
        )
        assertEquals(
            "invalid_display",
            ExternalDisplaySelector.evaluateEligibility(
                displayId = 2,
                isValid = false,
                flags = Display.FLAG_PRESENTATION,
                connectionToSinkType = DeviceProductInfo.CONNECTION_TO_SINK_DIRECT,
            ),
        )
        assertEquals(
            "missing_flag_presentation",
            ExternalDisplaySelector.evaluateEligibility(
                displayId = 2,
                isValid = true,
                flags = 0,
                connectionToSinkType = DeviceProductInfo.CONNECTION_TO_SINK_DIRECT,
            ),
        )
        assertEquals(
            "flag_private",
            ExternalDisplaySelector.evaluateEligibility(
                displayId = 2,
                isValid = true,
                flags = Display.FLAG_PRESENTATION or Display.FLAG_PRIVATE,
                connectionToSinkType = DeviceProductInfo.CONNECTION_TO_SINK_DIRECT,
            ),
        )
        // Pixel 11 Pro Fold dual-display internal secondary panel (dispId 3/5/6, built-in GGL/0)
        assertEquals(
            "internal_sink",
            ExternalDisplaySelector.evaluateEligibility(
                displayId = 5,
                isValid = true,
                flags = Display.FLAG_PRESENTATION,
                connectionToSinkType = DeviceProductInfo.CONNECTION_TO_SINK_BUILT_IN,
                displayName = "Outer Display",
                productInfoName = "Common Panel",
                candidatePnpId = "GGL",
                candidateProductId = "0",
                defaultDisplayPnpId = "GGL",
                defaultDisplayProductId = "0",
            ),
        )
        // Generic unnamed built-in panel with no external vendor PNP ID
        assertEquals(
            "internal_sink",
            ExternalDisplaySelector.evaluateEligibility(
                displayId = 6,
                isValid = true,
                flags = Display.FLAG_PRESENTATION,
                connectionToSinkType = DeviceProductInfo.CONNECTION_TO_SINK_BUILT_IN,
            ),
        )
    }

    @Test
    fun `evaluateEligibility accepts Rokid Max and other glasses reporting CONNECTION_TO_SINK_BUILT_IN`() {
        // Real hardware Rokid Max on Pixel 11 Pro Fold: FLAG_PRESENTATION, type EXTERNAL,
        // pnp=LBT, productId=18259, connectionToSinkType=CONNECTION_TO_SINK_BUILT_IN (1)
        assertNull(
            ExternalDisplaySelector.evaluateEligibility(
                displayId = 10,
                isValid = true,
                flags = Display.FLAG_PRESENTATION,
                connectionToSinkType = DeviceProductInfo.CONNECTION_TO_SINK_BUILT_IN,
                displayName = "Rokid Max",
                productInfoName = "Rokid Max",
                candidatePnpId = "LBT",
                candidateProductId = "18259",
                defaultDisplayPnpId = "GGL",
                defaultDisplayProductId = "0",
            ),
        )
        // Generic external glasses/monitor with distinct vendor PNP ID even when sink type is BUILT_IN
        assertNull(
            ExternalDisplaySelector.evaluateEligibility(
                displayId = 11,
                isValid = true,
                flags = Display.FLAG_PRESENTATION,
                connectionToSinkType = DeviceProductInfo.CONNECTION_TO_SINK_BUILT_IN,
                displayName = "VITURE Pro",
                productInfoName = "VITURE Pro",
                candidatePnpId = "VTR",
                candidateProductId = "1001",
                defaultDisplayPnpId = "GGL",
                defaultDisplayProductId = "0",
            ),
        )
    }

    @Test
    fun `evaluateEligibility accepts external presentation display including null DeviceProductInfo`() {
        assertNull(
            ExternalDisplaySelector.evaluateEligibility(
                displayId = 20,
                isValid = true,
                flags = Display.FLAG_PRESENTATION,
                connectionToSinkType = DeviceProductInfo.CONNECTION_TO_SINK_DIRECT,
            ),
        )
        assertNull(
            ExternalDisplaySelector.evaluateEligibility(
                displayId = 21,
                isValid = true,
                flags = Display.FLAG_PRESENTATION,
                connectionToSinkType = null,
            ),
        )
    }

    @Test
    fun `describeRaw identifies Air 2 Pro SDR panel and 1080p floor by EDID or USB PID`() {
        val byEdid = ExternalDisplaySelector.describeRaw(
            displayId = 20,
            width = 1920,
            height = 1080,
            refreshRateHz = 60f,
            displayName = "Air 2 Pro",
            pnpId = "MRG",
            productId = "12597",
            connectedUsbPid = null,
        )
        assertTrue(byEdid.isKnownSdrPanel)
        assertEquals(1920, byEdid.minAllowedWidth)
        assertEquals(1080, byEdid.minAllowedHeight)

        val genericMonitor = ExternalDisplaySelector.describeRaw(
            displayId = 21,
            width = 2560,
            height = 1440,
            refreshRateHz = 60f,
            displayName = "USB-C Monitor",
            pnpId = "DEL",
            productId = "41234",
            connectedUsbPid = null,
        )
        assertFalse(genericMonitor.isKnownSdrPanel)
        assertEquals(0, genericMonitor.minAllowedWidth)
        assertEquals(0, genericMonitor.minAllowedHeight)

        val air1ByPid = ExternalDisplaySelector.describeRaw(
            displayId = 22,
            width = 1920,
            height = 1080,
            refreshRateHz = 60f,
            displayName = "External Display",
            pnpId = null,
            productId = null,
            connectedUsbPid = ExternalDisplaySelector.XREAL_AIR_PID,
        )
        assertTrue(air1ByPid.isKnownSdrPanel)
        assertEquals(0, air1ByPid.minAllowedWidth)

        val rokidMax = ExternalDisplaySelector.describeRaw(
            displayId = 10,
            width = 1920,
            height = 1080,
            refreshRateHz = 60f,
            displayName = "Rokid Max",
            pnpId = "LBT",
            productId = "18259",
            connectedUsbPid = null,
        )
        assertTrue(rokidMax.isKnownSdrPanel)
        assertEquals(0, rokidMax.minAllowedWidth)
        assertEquals(0, rokidMax.minAllowedHeight)
    }

    @Test
    fun `shouldForceSdrToneMap respects auto, on, and off modes`() {
        val sdrProfile = ExternalDisplaySelector.describeRaw(
            displayId = 20,
            width = 1920,
            height = 1080,
            refreshRateHz = 60f,
            displayName = "Air 2 Pro",
            pnpId = "MRG",
            productId = "12597",
        )
        val nonSdrProfile = ExternalDisplaySelector.describeRaw(
            displayId = 21,
            width = 3840,
            height = 2160,
            refreshRateHz = 60f,
            displayName = "HDR Monitor",
            pnpId = "SAM",
            productId = "9999",
        )

        assertTrue(ExternalDisplaySelector.shouldForceSdrToneMap(sdrProfile, "auto"))
        assertFalse(ExternalDisplaySelector.shouldForceSdrToneMap(nonSdrProfile, "auto"))
        assertTrue(ExternalDisplaySelector.shouldForceSdrToneMap(nonSdrProfile, "on"))
        assertFalse(ExternalDisplaySelector.shouldForceSdrToneMap(sdrProfile, "off"))
    }

    @Test
    fun `matchesSamePhysicalPanelRaw matches PNP and productId or falls back to sole display`() {
        assertTrue(
            ExternalDisplaySelector.matchesSamePhysicalPanelRaw(
                prevPnpId = "MRG",
                prevProductId = "12597",
                candidatePnpId = "MRG",
                candidateProductId = "12597",
                solePresentationDisplay = false,
            ),
        )
        assertFalse(
            ExternalDisplaySelector.matchesSamePhysicalPanelRaw(
                prevPnpId = "MRG",
                prevProductId = "12597",
                candidatePnpId = "DEL",
                candidateProductId = "1000",
                solePresentationDisplay = true,
            ),
        )
        assertTrue(
            ExternalDisplaySelector.matchesSamePhysicalPanelRaw(
                prevPnpId = null,
                prevProductId = null,
                candidatePnpId = null,
                candidateProductId = null,
                solePresentationDisplay = true,
            ),
        )
        assertFalse(
            ExternalDisplaySelector.matchesSamePhysicalPanelRaw(
                prevPnpId = null,
                prevProductId = null,
                candidatePnpId = null,
                candidateProductId = null,
                solePresentationDisplay = false,
            ),
        )
    }
}
