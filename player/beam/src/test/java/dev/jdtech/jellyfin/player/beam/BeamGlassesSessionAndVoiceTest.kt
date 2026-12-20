package dev.jdtech.jellyfin.player.beam

import android.content.SharedPreferences
import dev.jdtech.jellyfin.core.diagnostics.CrashContextSnapshot
import dev.jdtech.jellyfin.player.beam.glasses.GlassesDisplayState
import dev.jdtech.jellyfin.player.beam.glasses.GlassesRenderTier
import dev.jdtech.jellyfin.player.beam.voice.BeamCommandCoordinator
import dev.jdtech.jellyfin.player.core.sync.AudioRouteSyncProfileCoordinator
import dev.jdtech.jellyfin.player.session.voice.XrPlayerAction
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.spatialfin.glasses.GlassesCapabilities
import dev.spatialfin.glasses.GlassesCommandResult
import dev.spatialfin.glasses.GlassesHardwareBridge
import dev.spatialfin.glasses.GlassesHardwareState
import dev.spatialfin.glasses.GlassesTintLevel
import dev.spatialfin.glasses.WearState
import dev.spatialfin.unified.SelectedExternalDisplay
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BeamGlassesSessionAndVoiceTest {

    @After
    fun tearDown() {
        CrashContextSnapshot.resetForTesting()
    }

    private fun createBinder(): BeamGlassesSessionBinder {
        val mockPrefs = mockk<SharedPreferences>(relaxed = true)
        every { mockPrefs.getString(any(), any()) } returns null
        val appPrefs = AppPreferences(mockPrefs)
        return BeamGlassesSessionBinder(
            appPreferences = appPrefs,
            routeSyncCoordinator = AudioRouteSyncProfileCoordinator(audioManager = null),
        )
    }

    @Test
    fun `PauseOwner arbitration keeps WEAR_SENSOR and HPD_SWITCH latched across onResume and onStop`() {
        val binder = createBinder()

        // Normal resume restores playWhenReady
        assertTrue(binder.shouldRestorePlayWhenReadyOnResume(savedPlayWhenReady = true))
        assertFalse(binder.shouldRestorePlayWhenReadyOnResume(savedPlayWhenReady = false))

        // Wear-sensor pause blocks onResume until explicit user play
        binder.addPauseOwner(PauseOwner.WEAR_SENSOR)
        assertFalse(binder.shouldRestorePlayWhenReadyOnResume(savedPlayWhenReady = true))
        binder.onExplicitUserPlay()
        assertTrue(binder.shouldRestorePlayWhenReadyOnResume(savedPlayWhenReady = true))

        // HPD pause preserves playWhenReady across onStop and resumes cleanly on completion
        binder.beginHpdPause(currentlyPlaying = true)
        assertFalse(binder.onActivityStopShouldRecordPlayWhenReady())
        assertFalse(binder.shouldRestorePlayWhenReadyOnResume(savedPlayWhenReady = true))
        assertTrue(binder.endHpdPauseShouldResume())
    }

    @Test
    fun `computeHasPhoneModalOpen covers all five phone modal sources`() {
        assertFalse(
            BeamGlassesSessionBinder.computeHasPhoneModalOpen(
                activeDialogNonNull = false,
                playbackErrorNonNull = false,
                transcodeInProgress = false,
                showBeamAutoSyncRationale = false,
                voiceSearchDialogActive = false,
            ),
        )
        assertTrue(BeamGlassesSessionBinder.computeHasPhoneModalOpen(true, false, false, false, false))
        assertTrue(BeamGlassesSessionBinder.computeHasPhoneModalOpen(false, true, false, false, false))
        assertTrue(BeamGlassesSessionBinder.computeHasPhoneModalOpen(false, false, true, false, false))
        assertTrue(BeamGlassesSessionBinder.computeHasPhoneModalOpen(false, false, false, true, false))
        assertTrue(BeamGlassesSessionBinder.computeHasPhoneModalOpen(false, false, false, false, true))
    }

    @Test
    fun `telemetry and CrashContextSnapshot report sanitized glasses metadata`() {
        val binder = createBinder()
        val display = SelectedExternalDisplay(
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
        assertNull(
            binder.buildTelemetry(
                displayState = GlassesDisplayState.PhoneOnly,
                renderTier = GlassesRenderTier.TIER_0_SURFACE_VIEW,
            ),
        )
        val telemetry = binder.buildTelemetry(
            displayState = GlassesDisplayState.ExternalActive(display),
            renderTier = GlassesRenderTier.TIER_0_SURFACE_VIEW,
        )
        assertNotNull(telemetry)
        assertEquals("1920x1080@60Hz (SDR)", telemetry?.displaySummary)

        binder.updateCrashContext(
            displayState = GlassesDisplayState.ExternalActive(display),
            renderTier = GlassesRenderTier.TIER_0_SURFACE_VIEW,
            connectedPid = 0x0432,
        )
        val formatted = CrashContextSnapshot.format()
        assertTrue(formatted.contains("GlassesState: EXTERNAL_ACTIVE"))
        assertTrue(formatted.contains("GlassesRenderTier: TIER_0_SURFACE_VIEW"))
        assertTrue(formatted.contains("GlassesPidHex: 0432"))
    }

    @Test
    fun `computeSingleEyeSubtitleSize caps Full-SBS and 2D to single-eye 1920x1080`() {
        assertEquals(1920 to 1080, computeSingleEyeSubtitleSize(3840, 1080, isFullSbs = true))
        assertEquals(1920 to 1080, computeSingleEyeSubtitleSize(1920, 1080, isFullSbs = false))
        assertEquals(1920 to 1080, computeSingleEyeSubtitleSize(3840, 2160, isFullSbs = false))
    }

    @Test
    fun `electrochromic tint precedence clears on modal and exit while preserving manual override`() {
        val binder = createBinder()

        // Playing with autoDim -> DARK
        assertEquals(
            GlassesTintLevel.DARK,
            binder.resolveTargetTint(
                isProjectingExternal = true,
                isStoppingOrLocked = false,
                hasPhoneModalOpen = false,
                autoDimEnabled = true,
                debouncedPlayWhenReady = true,
            ),
        )
        // Paused -> CLEAR
        assertEquals(
            GlassesTintLevel.CLEAR,
            binder.resolveTargetTint(
                isProjectingExternal = true,
                isStoppingOrLocked = false,
                hasPhoneModalOpen = false,
                autoDimEnabled = true,
                debouncedPlayWhenReady = false,
            ),
        )
        // Manual override -> MEDIUM even while paused
        binder.setManualSessionTintOverride(GlassesTintLevel.MEDIUM)
        assertEquals(
            GlassesTintLevel.MEDIUM,
            binder.resolveTargetTint(
                isProjectingExternal = true,
                isStoppingOrLocked = false,
                hasPhoneModalOpen = false,
                autoDimEnabled = true,
                debouncedPlayWhenReady = false,
            ),
        )
        // Phone modal temporarily forces CLEAR above manual override
        assertEquals(
            GlassesTintLevel.CLEAR,
            binder.resolveTargetTint(
                isProjectingExternal = true,
                isStoppingOrLocked = false,
                hasPhoneModalOpen = true,
                autoDimEnabled = true,
                debouncedPlayWhenReady = true,
            ),
        )
        // Phone output or stopping always forces CLEAR
        assertEquals(
            GlassesTintLevel.CLEAR,
            binder.resolveTargetTint(
                isProjectingExternal = false,
                isStoppingOrLocked = false,
                hasPhoneModalOpen = false,
                autoDimEnabled = true,
                debouncedPlayWhenReady = true,
            ),
        )
    }

    @Test
    fun `wear auto-pause is suppressed when off, in SyncPlay, in Split-AV, or on Phone output`() {
        val binder = createBinder()
        assertTrue(binder.canTriggerWearAutoPause(true, true, true, false, false))
        assertFalse(binder.canTriggerWearAutoPause(false, true, true, false, false))
        assertFalse(binder.canTriggerWearAutoPause(true, false, true, false, false))
        assertFalse(binder.canTriggerWearAutoPause(true, true, false, false, false))
        assertFalse(binder.canTriggerWearAutoPause(true, true, true, true, false))
        assertFalse(binder.canTriggerWearAutoPause(true, true, true, false, true))
    }

    @Test
    fun `voice parser distinguishes OLED brightness, lens tint, and passthrough`() {
        val coordinator = BeamCommandCoordinator(
            appContext = mockk(relaxed = true),
            nanoService = mockk(relaxed = true),
            cloudService = mockk(relaxed = true),
        )
        // Note: parse() strips '%' before keywordMatch
        assertEquals(
            XrPlayerAction.SetGlassesBrightness(0.8f),
            coordinator.extractGlassesCommand("glasses brightness 80"),
        )
        assertEquals(
            XrPlayerAction.SetGlassesBrightness(0.8f),
            coordinator.extractGlassesCommand("glasses brightness 80 percent"),
        )
        assertEquals(
            XrPlayerAction.SetGlassesTint("medium"),
            coordinator.extractGlassesCommand("lens tint medium"),
        )
        assertEquals(
            XrPlayerAction.SetGlassesTint("clear"),
            coordinator.extractGlassesCommand("clear glasses"),
        )
    }

    @Test
    fun `handleGlassesVoiceAction routes brightness, tint, and inverted passthrough opacity`() = runTest {
        val binder = createBinder()
        var lastBrightness: Int? = null
        var lastTint: GlassesTintLevel? = null
        val fakeBridge = object : GlassesHardwareBridge {
            override val state = MutableStateFlow<GlassesHardwareState>(
                GlassesHardwareState.Connected(0x0432, "XREAL Air 2 Pro", "09.1.00.180_20240507"),
            )
            override val capabilities = MutableStateFlow(
                GlassesCapabilities(
                    vendorId = 0x3318,
                    productId = 0x0432,
                    modelName = "XREAL Air 2 Pro",
                    supportsBrightness = true,
                    maxBrightnessSteps = 8,
                    supportsElectrochromicTint = true,
                    supportsWearSensor = true,
                ),
            )
            override val wearState = MutableStateFlow(WearState.WORN)
            override val currentBrightness = MutableStateFlow<Int?>(4)
            override val currentTint = MutableStateFlow<GlassesTintLevel?>(GlassesTintLevel.CLEAR)
            override suspend fun setBrightness(level: Int): GlassesCommandResult {
                lastBrightness = level
                currentBrightness.value = level
                return GlassesCommandResult.Success
            }
            override suspend fun setTint(level: GlassesTintLevel): GlassesCommandResult {
                lastTint = level
                currentTint.value = level
                return GlassesCommandResult.Success
            }
            override suspend fun requestDisplayMode(
                mode: dev.spatialfin.glasses.GlassesDisplayMode,
                switchTxId: String,
            ): GlassesCommandResult = GlassesCommandResult.Success
            override fun isConnectionHealthy(): Boolean = true
            override fun detach() = Unit
        }

        binder.handleGlassesVoiceAction(XrPlayerAction.SetGlassesBrightness(0.75f), fakeBridge, true)
        assertEquals(6, lastBrightness)

        // Passthrough opacity 0.0 -> DARK (inverted polarity)
        binder.handleGlassesVoiceAction(XrPlayerAction.SetPassthroughOpacity(0.0f), fakeBridge, true)
        assertEquals(GlassesTintLevel.DARK, lastTint)
        assertEquals(GlassesTintLevel.DARK, binder.manualSessionTintOverride.value)

        // Passthrough enabled = true -> CLEAR
        binder.handleGlassesVoiceAction(XrPlayerAction.SetPassthrough(true), fakeBridge, true)
        assertEquals(GlassesTintLevel.CLEAR, lastTint)
    }

    @Test
    fun `SdrTargetMediaCodecVideoRenderer memoizes rejections per decoderName and inputColorTransfer`() {
        dev.jdtech.jellyfin.player.beam.video.SdrTargetMediaCodecVideoRenderer.clearRejectedCacheForTesting()
        val pq = androidx.media3.common.C.COLOR_TRANSFER_ST2084
        val hlg = androidx.media3.common.C.COLOR_TRANSFER_HLG
        // Gate 3a yogi behavior: c2.google.hevc.decoder rejects PQ but honors HLG
        dev.jdtech.jellyfin.player.beam.video.SdrTargetMediaCodecVideoRenderer.markDecoderTransferRejected(
            "c2.google.hevc.decoder",
            pq,
        )
        assertTrue(
            dev.jdtech.jellyfin.player.beam.video.SdrTargetMediaCodecVideoRenderer.isDecoderTransferRejected(
                "c2.google.hevc.decoder",
                pq,
            ),
        )
        assertFalse(
            dev.jdtech.jellyfin.player.beam.video.SdrTargetMediaCodecVideoRenderer.isDecoderTransferRejected(
                "c2.google.hevc.decoder",
                hlg,
            ),
        )
        assertTrue(
            dev.jdtech.jellyfin.player.beam.video.SdrTargetMediaCodecVideoRenderer.isInputTransferKnownRejected(pq),
        )
        assertFalse(
            dev.jdtech.jellyfin.player.beam.video.SdrTargetMediaCodecVideoRenderer.isInputTransferKnownRejected(hlg),
        )
        dev.jdtech.jellyfin.player.beam.video.SdrTargetMediaCodecVideoRenderer.clearRejectedCacheForTesting()
    }

    @Test
    fun `StereoSubtitleDepthPolicy Full-SBS convergence offset and StereoRepackGlEffect aspect math`() {
        assertEquals(0, dev.jdtech.jellyfin.player.xr.StereoSubtitleDepthPolicy.computeFullSbsConvergenceOffsetPx(0, 1920))
        assertEquals(12, dev.jdtech.jellyfin.player.xr.StereoSubtitleDepthPolicy.computeFullSbsConvergenceOffsetPx(2, 1920))
        assertEquals(30, dev.jdtech.jellyfin.player.xr.StereoSubtitleDepthPolicy.computeFullSbsConvergenceOffsetPx(5, 1920))
        assertEquals(30, dev.jdtech.jellyfin.player.xr.StereoSubtitleDepthPolicy.computeFullSbsConvergenceOffsetPx(9, 1920))

        // 2.39:1 Half-SBS (1920x804) -> symmetric letterbox height ~804 on 3840x1080
        val boxH = dev.jdtech.jellyfin.player.beam.video.StereoRepackGlEffect.computeTier0HalfSbsBoxHeightPx(
            fullDisplayWidth = 3840,
            fullDisplayHeight = 1080,
            videoWidth = 1920,
            videoHeight = 804,
        )
        assertEquals(804, boxH)

        // 4:3 Full-SBS (2880x1080 -> 1.33 per eye < 16:9) requires Tier 1 per-eye pillarboxing
        assertTrue(
            dev.jdtech.jellyfin.player.beam.video.StereoRepackGlEffect.requiresTier1Repack(
                layout = dev.jdtech.jellyfin.player.core.StereoModeDetector.StereoLayout.FULL_SBS,
                videoWidth = 2880,
                videoHeight = 1080,
            ),
        )
        // 16:9 Half-SBS (1920x1080 -> 1.78 per eye >= 16:9) stays zero-copy Tier 0
        assertFalse(
            dev.jdtech.jellyfin.player.beam.video.StereoRepackGlEffect.requiresTier1Repack(
                layout = dev.jdtech.jellyfin.player.core.StereoModeDetector.StereoLayout.HALF_SBS,
                videoWidth = 1920,
                videoHeight = 1080,
            ),
        )
    }
}
