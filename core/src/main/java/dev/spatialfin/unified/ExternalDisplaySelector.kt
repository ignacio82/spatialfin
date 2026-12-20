package dev.spatialfin.unified

import android.hardware.display.DeviceProductInfo
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import timber.log.Timber

/**
 * Snapshot describing a validated external presentation display and its panel capabilities.
 */
data class SelectedExternalDisplay(
    val displayId: Int,
    val width: Int,
    val height: Int,
    val refreshRateHz: Float,
    val pnpId: String?,
    val productId: String?,
    val isKnownSdrPanel: Boolean,
    val minAllowedWidth: Int,
    val minAllowedHeight: Int,
)

/**
 * Public-API external presentation display selector and panel capability profiler.
 *
 * Uses [DisplayManager.DISPLAY_CATEGORY_PRESENTATION] plus API 31+ [DeviceProductInfo]
 * sink-type checks to reject internal foldable secondary screens (e.g., Pixel Fold dual-display
 * postures) while continuing to accept generic USB-C monitors and DisplayPort adapters whose
 * EDID omits [DeviceProductInfo].
 */
object ExternalDisplaySelector {

    const val XREAL_AIR_PID = 0x0424
    const val XREAL_AIR_2_PID = 0x0428
    const val XREAL_AIR_2_PRO_PID = 0x0432

    private val KNOWN_SDR_USB_PIDS = setOf(
        XREAL_AIR_PID,
        XREAL_AIR_2_PID,
        XREAL_AIR_2_PRO_PID,
    )

    private val AIR_2_FLOOR_USB_PIDS = setOf(
        XREAL_AIR_2_PID,
        XREAL_AIR_2_PRO_PID,
    )

    private const val XREAL_PNP_ID = "MRG"
    private const val ROKID_PNP_ID = "LBT"
    private const val AIR_2_PRO_EDID_PRODUCT_ID = "12597"

    private val KNOWN_SDR_GLASSES_PNP_IDS = setOf(
        XREAL_PNP_ID,
        ROKID_PNP_ID,
    )

    private val KNOWN_SDR_GLASSES_NAME_TOKENS = listOf(
        "xreal",
        "nreal",
        "air 2",
        "rokid",
        "viture",
        "rayneo",
        "legion glasses",
        "goovis",
    )

    private val BUILT_IN_PANEL_NAME_TOKENS = listOf(
        "built-in",
        "inner display",
        "outer display",
        "cover display",
        "cover screen",
        "rear display",
        "common panel",
    )

    /**
     * Returns the first eligible external presentation [Display], or `null` if none is attached.
     */
    fun selectExternalPresentationDisplay(displayManager: DisplayManager): Display? {
        val candidates = displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
        val defaultProductInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.deviceProductInfo }.getOrNull()
        } else {
            null
        }
        return selectFromCandidates(
            candidates = candidates,
            defaultDisplayPnpId = defaultProductInfo?.manufacturerPnpId,
            defaultDisplayProductId = defaultProductInfo?.productId,
        )
    }

    internal fun selectFromCandidates(
        candidates: Array<Display>,
        defaultDisplayPnpId: String? = null,
        defaultDisplayProductId: String? = null,
    ): Display? {
        var bestCandidate: Display? = null
        var bestRank = Int.MIN_VALUE
        for (display in candidates) {
            val rejectionReason = rejectionReasonFor(
                display = display,
                defaultDisplayPnpId = defaultDisplayPnpId,
                defaultDisplayProductId = defaultDisplayProductId,
            )
            if (rejectionReason == null) {
                val productInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching { display.deviceProductInfo }.getOrNull()
                } else {
                    null
                }
                val rank = candidateRank(
                    isAwake = display.state != Display.STATE_OFF,
                    connectionToSinkType = productInfo?.connectionToSinkType,
                    hasProductIdentity = !productInfo?.manufacturerPnpId.isNullOrBlank(),
                )
                if (rank > bestRank) {
                    bestRank = rank
                    bestCandidate = display
                }
            } else {
                Timber.d(
                    "GLASSES_DISPLAY rejected displayId=%d name=%s reason=%s",
                    display.displayId,
                    display.name,
                    rejectionReason,
                )
            }
        }
        return bestCandidate
    }

    internal fun candidateRank(
        isAwake: Boolean,
        connectionToSinkType: Int?,
        hasProductIdentity: Boolean,
    ): Int {
        var score = 0
        if (isAwake) score += 100
        if (connectionToSinkType == DeviceProductInfo.CONNECTION_TO_SINK_DIRECT ||
            connectionToSinkType == DeviceProductInfo.CONNECTION_TO_SINK_TRANSITIVE
        ) {
            score += 40
        } else if (hasProductIdentity) {
            score += 20
        }
        return score
    }

    internal fun rejectionReasonFor(
        display: Display,
        defaultDisplayPnpId: String? = null,
        defaultDisplayProductId: String? = null,
    ): String? {
        val productInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { display.deviceProductInfo }.getOrNull()
        } else {
            null
        }
        return evaluateEligibility(
            displayId = display.displayId,
            isValid = display.isValid,
            flags = display.flags,
            connectionToSinkType = productInfo?.connectionToSinkType,
            displayName = display.name,
            productInfoName = productInfo?.name,
            candidatePnpId = productInfo?.manufacturerPnpId,
            candidateProductId = productInfo?.productId,
            defaultDisplayPnpId = defaultDisplayPnpId,
            defaultDisplayProductId = defaultDisplayProductId,
        )
    }

    /**
     * Evaluates whether a candidate display is an eligible external presentation sink.
     *
     * Key real-hardware behaviors handled across glasses brands and foldables:
     * 1. Accepts [Display.STATE_OFF] / [Display.STATE_DOZE] on valid external `FLAG_PRESENTATION`
     *    displays because Pixel Android 17 Connected Displays (`canHostTasks=true`) powers idle
     *    DisplayPort sinks down to `STATE_OFF` until `Presentation` attaches with `FLAG_KEEP_SCREEN_ON`.
     * 2. Many USB-C DisplayPort glasses (verified on Rokid Max: `pnp=LBT`, `productId=18259`,
     *    `type=EXTERNAL`, `FLAG_PRESENTATION`) omit the CEA-861 VSDB physical address in EDID,
     *    causing SurfaceFlinger to report `connectionToSinkType == CONNECTION_TO_SINK_BUILT_IN`.
     *    We only reject `CONNECTION_TO_SINK_BUILT_IN` when the display actually looks like a
     *    built-in foldable/secondary phone screen (matching built-in panel names, matching the
     *    default display's panel vendor/product identity, or lacking any distinct external vendor
     *    identity while marked `FLAG_SECURE`).
     */
    internal fun evaluateEligibility(
        displayId: Int,
        isValid: Boolean,
        flags: Int,
        connectionToSinkType: Int?,
        displayName: String? = null,
        productInfoName: String? = null,
        candidatePnpId: String? = null,
        candidateProductId: String? = null,
        defaultDisplayPnpId: String? = null,
        defaultDisplayProductId: String? = null,
    ): String? {
        if (displayId == Display.DEFAULT_DISPLAY) return "default_display"
        if (!isValid) return "invalid_display"
        if ((flags and Display.FLAG_PRESENTATION) == 0) return "missing_flag_presentation"
        if ((flags and Display.FLAG_PRIVATE) != 0) return "flag_private"
        if (connectionToSinkType == DeviceProductInfo.CONNECTION_TO_SINK_BUILT_IN &&
            isLikelyBuiltInFoldablePanel(
                flags = flags,
                displayName = displayName,
                productInfoName = productInfoName,
                candidatePnpId = candidatePnpId,
                candidateProductId = candidateProductId,
                defaultDisplayPnpId = defaultDisplayPnpId,
                defaultDisplayProductId = defaultDisplayProductId,
            )
        ) {
            return "internal_sink"
        }
        return null
    }

    internal fun isLikelyBuiltInFoldablePanel(
        flags: Int,
        displayName: String?,
        productInfoName: String?,
        candidatePnpId: String?,
        candidateProductId: String?,
        defaultDisplayPnpId: String?,
        defaultDisplayProductId: String?,
    ): Boolean {
        val names = listOfNotNull(displayName, productInfoName)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
        if (names.any { n -> BUILT_IN_PANEL_NAME_TOKENS.any { token -> n.contains(token) } }) {
            return true
        }
        val candPnp = candidatePnpId?.trim().orEmpty()
        val candPid = candidateProductId?.trim().orEmpty()
        val defPnp = defaultDisplayPnpId?.trim().orEmpty()
        val defPid = defaultDisplayProductId?.trim().orEmpty()
        if (candPnp.isNotEmpty() && defPnp.isNotEmpty() && candPnp.equals(defPnp, ignoreCase = true)) {
            if (candPid.isEmpty() || candPid == "0" || candPid.equals(defPid, ignoreCase = true)) {
                return true
            }
        }
        // If no distinct external vendor PNP ID is present at all on a BUILT_IN sink, treat it as internal.
        if (candPnp.isEmpty()) {
            return true
        }
        // Built-in foldable cover screens with no external name and FLAG_SECURE matching default vendor
        // are already caught above; external glasses with distinct PNP (e.g., Rokid LBT/18259) pass.
        return false
    }

    /**
     * Builds a [SelectedExternalDisplay] profile for [display], optionally enriched with a
     * connected XREAL Air-family USB [connectedUsbPid].
     *
     * Intentionally ignores [Display.getHdrCapabilities] because some host HWC3 implementations
     * (verified on Pixel 11 Pro Fold `yogi`) advertise synthetic HDR support on SDR glasses.
     */
    fun describe(display: Display, connectedUsbPid: Int? = null): SelectedExternalDisplay {
        val mode = display.mode
        val productInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { display.deviceProductInfo }.getOrNull()
        } else {
            null
        }
        return describeRaw(
            displayId = display.displayId,
            width = mode.physicalWidth,
            height = mode.physicalHeight,
            refreshRateHz = mode.refreshRate,
            displayName = display.name,
            pnpId = productInfo?.manufacturerPnpId,
            productId = productInfo?.productId,
            connectedUsbPid = connectedUsbPid,
        )
    }

    internal fun describeRaw(
        displayId: Int,
        width: Int,
        height: Int,
        refreshRateHz: Float,
        displayName: String?,
        pnpId: String?,
        productId: String?,
        connectedUsbPid: Int? = null,
    ): SelectedExternalDisplay {
        val normalizedName = displayName?.trim().orEmpty()
        val lowerName = normalizedName.lowercase()
        val isXrealEdid = pnpId.equals(XREAL_PNP_ID, ignoreCase = true)
        val isAir2ByEdid =
            (isXrealEdid && productId == AIR_2_PRO_EDID_PRODUCT_ID) ||
                normalizedName.contains("Air 2", ignoreCase = true)
        val isKnownGlassesPnp = pnpId != null && KNOWN_SDR_GLASSES_PNP_IDS.any { it.equals(pnpId, ignoreCase = true) }
        val isKnownGlassesName = KNOWN_SDR_GLASSES_NAME_TOKENS.any { lowerName.contains(it) }

        val isKnownSdrPanel =
            (connectedUsbPid != null && connectedUsbPid in KNOWN_SDR_USB_PIDS) ||
                isAir2ByEdid ||
                isKnownGlassesPnp ||
                isKnownGlassesName

        val requires1080pFloor =
            (connectedUsbPid != null && connectedUsbPid in AIR_2_FLOOR_USB_PIDS) ||
                isAir2ByEdid

        return SelectedExternalDisplay(
            displayId = displayId,
            width = width,
            height = height,
            refreshRateHz = refreshRateHz,
            pnpId = pnpId,
            productId = productId,
            isKnownSdrPanel = isKnownSdrPanel,
            minAllowedWidth = if (requires1080pFloor) 1920 else 0,
            minAllowedHeight = if (requires1080pFloor) 1080 else 0,
        )
    }

    /**
     * Selects the best mode ID meeting [profile]'s minimum resolution floor (e.g., excluding
     * patched `nyan` firmware's non-native `1280x720@60` mode on Air 2 / Air 2 Pro), or `null`
     * if no floor pin is needed or no mode satisfies the floor.
     */
    fun selectPreferredDisplayModeId(
        display: Display,
        profile: SelectedExternalDisplay,
    ): Int? {
        if (profile.minAllowedWidth <= 0 && profile.minAllowedHeight <= 0) return null
        val modes = display.supportedModes ?: return null
        val eligible = modes.filter { mode ->
            mode.physicalWidth >= profile.minAllowedWidth &&
                mode.physicalHeight >= profile.minAllowedHeight
        }
        if (eligible.isEmpty()) return null
        val active = display.mode
        if (eligible.any { it.modeId == active.modeId }) {
            return active.modeId
        }
        // Prefer highest pixel area, then highest refresh rate (e.g., 1920x1080@60 over 1280x720@60).
        return eligible
            .sortedWith(
                compareByDescending<Display.Mode> { it.physicalWidth.toLong() * it.physicalHeight.toLong() }
                    .thenByDescending { it.refreshRate },
            )
            .first()
            .modeId
    }

    /**
     * Returns whether [candidate] represents the same physical panel as [prev] across a
     * DisplayPort HPD reconnect (where Android assigns a new `displayId` and `uniqueId`).
     */
    fun matchesSamePhysicalPanel(
        prev: SelectedExternalDisplay,
        candidate: Display,
        solePresentationDisplay: Boolean,
    ): Boolean {
        if (rejectionReasonFor(candidate) != null) return false
        val productInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { candidate.deviceProductInfo }.getOrNull()
        } else {
            null
        }
        return matchesSamePhysicalPanelRaw(
            prevPnpId = prev.pnpId,
            prevProductId = prev.productId,
            candidatePnpId = productInfo?.manufacturerPnpId,
            candidateProductId = productInfo?.productId,
            solePresentationDisplay = solePresentationDisplay,
        )
    }

    fun matchesSamePhysicalPanel(
        prev: SelectedExternalDisplay,
        candidate: SelectedExternalDisplay,
        solePresentationDisplay: Boolean,
    ): Boolean = matchesSamePhysicalPanelRaw(
        prevPnpId = prev.pnpId,
        prevProductId = prev.productId,
        candidatePnpId = candidate.pnpId,
        candidateProductId = candidate.productId,
        solePresentationDisplay = solePresentationDisplay,
    )

    internal fun matchesSamePhysicalPanelRaw(
        prevPnpId: String?,
        prevProductId: String?,
        candidatePnpId: String?,
        candidateProductId: String?,
        solePresentationDisplay: Boolean,
    ): Boolean {
        val prevHasIdentity = !prevPnpId.isNullOrBlank() && !prevProductId.isNullOrBlank()
        val candidateHasIdentity = !candidatePnpId.isNullOrBlank() && !candidateProductId.isNullOrBlank()
        if (prevHasIdentity && candidateHasIdentity) {
            return prevPnpId.equals(candidatePnpId, ignoreCase = true) &&
                prevProductId.equals(candidateProductId, ignoreCase = true)
        }
        return solePresentationDisplay
    }

    /**
     * Resolves whether HDR→SDR tone-mapping should be requested for [profile] given [prefMode]
     * (`"auto"` | `"on"` | `"off"`).
     */
    fun shouldForceSdrToneMap(profile: SelectedExternalDisplay, prefMode: String): Boolean =
        when (prefMode.trim().lowercase()) {
            "on" -> true
            "off" -> false
            else -> profile.isKnownSdrPanel
        }
}
