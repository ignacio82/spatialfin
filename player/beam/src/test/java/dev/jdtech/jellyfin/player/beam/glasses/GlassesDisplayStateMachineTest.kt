package dev.jdtech.jellyfin.player.beam.glasses

import dev.spatialfin.glasses.GlassesCapabilities
import dev.spatialfin.glasses.GlassesCommandResult
import dev.spatialfin.glasses.GlassesDisplayMode
import dev.spatialfin.glasses.GlassesHardwareBridge
import dev.spatialfin.glasses.GlassesHardwareState
import dev.spatialfin.glasses.GlassesTintLevel
import dev.spatialfin.glasses.WearState
import dev.spatialfin.unified.SelectedExternalDisplay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GlassesDisplayStateMachineTest {

    private val air2Pro1080p60 = SelectedExternalDisplay(
        displayId = 20,
        width = 1920,
        height = 1080,
        refreshRateHz = 60f,
        pnpId = "MRG",
        productId = "12597",
        isKnownSdrPanel = true,
        minAllowedWidth = 1920,
        minAllowedHeight = 1080,
    )

    private val air2Pro720pRejected = air2Pro1080p60.copy(
        displayId = 21,
        width = 1280,
        height = 720,
        refreshRateHz = 60f,
    )

    private val air2Pro120Hz = air2Pro1080p60.copy(
        displayId = 21,
        width = 1920,
        height = 1080,
        refreshRateHz = 120f,
    )

    private class FakeBridge(
        var healthy: Boolean = true,
        var modeResult: GlassesCommandResult = GlassesCommandResult.Success,
    ) : GlassesHardwareBridge {
        val requestedModes = mutableListOf<GlassesDisplayMode>()
        override val state = MutableStateFlow<GlassesHardwareState>(
            GlassesHardwareState.Connected(0x0432, "XREAL Air 2 Pro", "09.1.00.180_20240507"),
        )
        override val capabilities = MutableStateFlow(
            GlassesCapabilities(
                vendorId = 0x3318,
                productId = 0x0432,
                modelName = "XREAL Air 2 Pro",
                firmwareVersion = "09.1.00.180_20240507",
                supportsDisplayModeSwitch = true,
            ),
        )
        override val wearState = MutableStateFlow(WearState.WORN)
        override val currentBrightness = MutableStateFlow<Int?>(7)
        override val currentTint = MutableStateFlow<GlassesTintLevel?>(GlassesTintLevel.CLEAR)
        override suspend fun setBrightness(level: Int) = GlassesCommandResult.Success
        override suspend fun setTint(level: GlassesTintLevel) = GlassesCommandResult.Success
        override suspend fun requestDisplayMode(mode: GlassesDisplayMode, switchTxId: String): GlassesCommandResult {
            requestedModes.add(mode)
            return modeResult
        }
        override fun isConnectionHealthy(): Boolean = healthy
        override fun detach() = Unit
    }

    @Test
    fun `transitions cleanly between PhoneOnly and ExternalActive and honors Video Phone toggle`() {
        val sm = GlassesDisplayStateMachine()
        assertEquals(GlassesDisplayState.PhoneOnly, sm.state.value)
        assertFalse(sm.isProjectingExternally())

        sm.onExternalDisplayObserved(air2Pro1080p60)
        assertEquals(GlassesDisplayState.ExternalActive(air2Pro1080p60), sm.state.value)
        assertTrue(sm.isProjectingExternally())

        sm.setVideoOutputTarget(GlassesVideoOutputTarget.PHONE)
        assertEquals(GlassesDisplayState.PhoneOnly, sm.state.value)
        assertEquals(air2Pro1080p60, sm.attachedDisplay.value)
        assertFalse(sm.isProjectingExternally())

        sm.setVideoOutputTarget(GlassesVideoOutputTarget.GLASSES)
        assertEquals(GlassesDisplayState.ExternalActive(air2Pro1080p60), sm.state.value)
        assertTrue(sm.isProjectingExternally())

        sm.onExternalDisplayObserved(null)
        assertEquals(GlassesDisplayState.PhoneOnly, sm.state.value)
        assertEquals(null, sm.attachedDisplay.value)
    }

    @Test
    fun `yogi 1280x720 mismatch during HPD probe rolls back automatically to 1920x1080@60 without PhoneOnly bounce`() {
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        val sm = GlassesDisplayStateMachine(scope = scope, ioDispatcher = dispatcher)
        val bridge = FakeBridge()

        sm.onExternalDisplayObserved(air2Pro1080p60)
        assertTrue(sm.beginModeSwitch(GlassesDisplayMode.MODE_2D_120, bridge, requiresUserConfirmation = true))
        scope.runCurrent()
        assertTrue(sm.state.value is GlassesDisplayState.ModeSwitchPending)
        assertEquals(listOf(GlassesDisplayMode.MODE_2D_120), bridge.requestedModes)

        // Transient HPD drop must NOT bounce to PhoneOnly
        sm.onExternalDisplayObserved(null)
        assertTrue(sm.state.value is GlassesDisplayState.ModeSwitchPending)

        // yogi returns 1280x720@60 -> immediate mismatch rollback to MODE_2D_60
        sm.onExternalDisplayObserved(air2Pro720pRejected)
        scope.runCurrent()
        assertTrue(sm.state.value is GlassesDisplayState.RollbackPending)
        assertEquals(listOf(GlassesDisplayMode.MODE_2D_120, GlassesDisplayMode.MODE_2D_60), bridge.requestedModes)

        // Recovery completes at 1920x1080@60
        val recovered = air2Pro1080p60.copy(displayId = 22)
        sm.onExternalDisplayObserved(recovered)
        assertEquals(GlassesDisplayState.ExternalActive(recovered), sm.state.value)
    }

    @Test
    fun `unconfirmed Settings probe reverts automatically after 10 second countdown`() {
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        val sm = GlassesDisplayStateMachine(scope = scope, ioDispatcher = dispatcher)
        val bridge = FakeBridge()

        sm.onExternalDisplayObserved(air2Pro1080p60)
        assertTrue(sm.beginModeSwitch(GlassesDisplayMode.MODE_2D_120, bridge, requiresUserConfirmation = true))
        scope.runCurrent()

        sm.onExternalDisplayObserved(air2Pro120Hz)
        scope.runCurrent()
        assertTrue(sm.state.value is GlassesDisplayState.VerifyingMode)

        // Advance past 10 s without tapping "Keep Mode"
        scope.advanceTimeBy(11_000L)
        scope.runCurrent()
        assertTrue(sm.state.value is GlassesDisplayState.RollbackPending)
        assertEquals(GlassesDisplayMode.MODE_2D_60, bridge.requestedModes.last())
    }

    @Test
    fun `verified modes JSON codec round trips cleanly and detects 720p fallback`() {
        val entries = listOf(
            VerifiedModeEntry("host-a", 0x0432, "09.1.00.180_20240507", "1920x1080@120", 123456L),
        )
        val raw = GlassesDisplayStateMachine.encodeVerifiedModesJson(entries)
        val decoded = GlassesDisplayStateMachine.decodeVerifiedModesJson(raw)
        assertEquals(entries, decoded)
        assertTrue(GlassesDisplayStateMachine.decodeVerifiedModesJson("{broken").isEmpty())

        assertTrue(GlassesDisplayStateMachine.isStuckIn720pFallback(air2Pro720pRejected))
        assertFalse(GlassesDisplayStateMachine.isStuckIn720pFallback(air2Pro1080p60))
    }
}
