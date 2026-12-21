package dev.spatialfin.localsync.service

import java.util.UUID

/**
 * Lightweight video candidate displayed inside the shell "Watch Together" hub so a user can pick
 * a downloaded, local, or continue-watching video and launch straight into hosting a Watch Party.
 */
data class WatchTogetherVideoOption(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val badge: String,
    val isOfflineReady: Boolean,
    val jellyfinItemId: UUID? = null,
    val jellyfinItemKind: String? = null,
    val localMediaStoreId: Long? = null,
)

/**
 * Explicit user choice when launching a Watch Party from the hub, or [AUTO] when launched without
 * pre-selecting a mode (e.g. from a detail screen).
 */
enum class WatchTogetherPreferredMode(val wireValue: String) {
    AUTO("auto"),
    HOST_DEVICE("local"),
    JELLYFIN_SYNCPLAY("syncplay"),
    ;

    companion object {
        fun fromWire(value: String?): WatchTogetherPreferredMode =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: AUTO
    }
}

/**
 * Concrete Watch Together engine selected for hosting.
 */
enum class WatchTogetherHostEngine {
    /** Local Watch Together over the current Wi-Fi / Ethernet LAN (QR + NSD auto-discovery). */
    LOCAL_LAN,

    /** Local Watch Together over an offline `LocalOnlyHotspot` (QR auto-connect). */
    LOCAL_HOTSPOT,

    /** Jellyfin server-backed SyncPlay for streaming from the Jellyfin server. */
    JELLYFIN_SYNCPLAY,
}

sealed interface WatchTogetherHostPlan {
    data class Start(val engine: WatchTogetherHostEngine) : WatchTogetherHostPlan
    data class Unavailable(val reason: String) : WatchTogetherHostPlan
}

/**
 * Both explicit hosting options presented to the user when starting a Watch Party:
 * - [hostDevicePlan]: watch content streamed directly from this hosting device (no server needed)
 * - [jellyfinSyncPlayPlan]: watch content streamed from the Jellyfin server (SyncPlay)
 */
data class WatchTogetherHostOptions(
    val hostDevicePlan: WatchTogetherHostPlan,
    val jellyfinSyncPlayPlan: WatchTogetherHostPlan,
) {
    val canHostFromDevice: Boolean get() = hostDevicePlan is WatchTogetherHostPlan.Start
    val canUseJellyfinSyncPlay: Boolean get() = jellyfinSyncPlayPlan is WatchTogetherHostPlan.Start
    val hasBothOptions: Boolean get() = canHostFromDevice && canUseJellyfinSyncPlay
}

object WatchTogetherRoutingPolicy {

    const val EXTRA_WATCH_TOGETHER_MODE = "dev.spatialfin.extra.WATCH_TOGETHER_MODE"

    /**
     * Returns true if [mediaUriString] resolves to local / downloaded / SAF / USB media that can
     * be hosted directly from this device without a Jellyfin server.
     */
    fun isLocallyHostableUri(mediaUriString: String?): Boolean {
        val normalized = mediaUriString?.trim().orEmpty()
        if (normalized.isEmpty()) return false
        return normalized.startsWith("file://", ignoreCase = true) ||
            normalized.startsWith("/") ||
            normalized.startsWith("content://", ignoreCase = true) ||
            normalized.startsWith("spatialfin-usb://", ignoreCase = true)
    }

    /**
     * Evaluates both hosting options independently so the UI can clearly offer:
     * 1. **Host from This Device** (streams local/downloaded media from this device, no server needed)
     * 2. **Jellyfin SyncPlay** (everyone streams from the Jellyfin server in sync)
     */
    fun evaluateHostOptions(
        mediaUriString: String?,
        isJellyfinItem: Boolean,
        isServerOnline: Boolean,
        hasLanIpv4: Boolean,
        supportsHotspot: Boolean,
    ): WatchTogetherHostOptions {
        val hostDevicePlan = if (isLocallyHostableUri(mediaUriString)) {
            when {
                hasLanIpv4 -> WatchTogetherHostPlan.Start(WatchTogetherHostEngine.LOCAL_LAN)
                supportsHotspot -> WatchTogetherHostPlan.Start(WatchTogetherHostEngine.LOCAL_HOTSPOT)
                else -> WatchTogetherHostPlan.Unavailable(
                    "Connect to Wi-Fi to host from this device.",
                )
            }
        } else {
            WatchTogetherHostPlan.Unavailable(
                "Download this video to watch directly from this device without a server.",
            )
        }

        val jellyfinPlan = when {
            isJellyfinItem && isServerOnline ->
                WatchTogetherHostPlan.Start(WatchTogetherHostEngine.JELLYFIN_SYNCPLAY)
            !isJellyfinItem ->
                WatchTogetherHostPlan.Unavailable(
                    "Only available for videos in your Jellyfin library.",
                )
            else ->
                WatchTogetherHostPlan.Unavailable(
                    "Connect to your Jellyfin server to use SyncPlay.",
                )
        }

        return WatchTogetherHostOptions(
            hostDevicePlan = hostDevicePlan,
            jellyfinSyncPlayPlan = jellyfinPlan,
        )
    }

    /**
     * Resolves an auto-start plan when the player opens with `openSyncPlayDialogOnStart = true`.
     *
     * - If [preferredMode] is [WatchTogetherPreferredMode.HOST_DEVICE], auto-starts hosting from
     *   this device if possible.
     * - If [preferredMode] is [WatchTogetherPreferredMode.JELLYFIN_SYNCPLAY], auto-starts Jellyfin
     *   SyncPlay if possible.
     * - If [preferredMode] is [WatchTogetherPreferredMode.AUTO], returns an automatic plan only
     *   when unambiguously one option is available; returns `null` when both are available so the
     *   user can pick between **Host from This Device** and **Jellyfin SyncPlay**.
     */
    fun resolveAutoStartEngine(
        options: WatchTogetherHostOptions,
        preferredMode: WatchTogetherPreferredMode,
    ): WatchTogetherHostEngine? =
        when (preferredMode) {
            WatchTogetherPreferredMode.HOST_DEVICE ->
                (options.hostDevicePlan as? WatchTogetherHostPlan.Start)?.engine
            WatchTogetherPreferredMode.JELLYFIN_SYNCPLAY ->
                (options.jellyfinSyncPlayPlan as? WatchTogetherHostPlan.Start)?.engine
            WatchTogetherPreferredMode.AUTO -> when {
                options.hasBothOptions -> null
                options.canHostFromDevice ->
                    (options.hostDevicePlan as WatchTogetherHostPlan.Start).engine
                options.canUseJellyfinSyncPlay ->
                    (options.jellyfinSyncPlayPlan as WatchTogetherHostPlan.Start).engine
                else -> null
            }
        }

    /** Backwards-compatible single-plan helper choosing the best available engine. */
    fun decideHostPlan(
        mediaUriString: String?,
        isJellyfinItem: Boolean,
        isServerOnline: Boolean,
        hasLanIpv4: Boolean,
        supportsHotspot: Boolean,
    ): WatchTogetherHostPlan {
        val options = evaluateHostOptions(
            mediaUriString = mediaUriString,
            isJellyfinItem = isJellyfinItem,
            isServerOnline = isServerOnline,
            hasLanIpv4 = hasLanIpv4,
            supportsHotspot = supportsHotspot,
        )
        if (options.hostDevicePlan is WatchTogetherHostPlan.Start) return options.hostDevicePlan
        if (options.jellyfinSyncPlayPlan is WatchTogetherHostPlan.Start) return options.jellyfinSyncPlayPlan
        if (!isServerOnline) {
            return WatchTogetherHostPlan.Unavailable(
                "This video isn't downloaded. Download it first or reconnect to your Jellyfin server to host.",
            )
        }
        return WatchTogetherHostPlan.Unavailable(
            "Watch Together hosting works with downloaded, local, USB, or Jellyfin videos.",
        )
    }

    fun describeHostDeviceOption(plan: WatchTogetherHostPlan): String =
        when (plan) {
            is WatchTogetherHostPlan.Start -> when (plan.engine) {
                WatchTogetherHostEngine.LOCAL_LAN ->
                    "Watch content directly from this device over Wi-Fi (no server needed)."
                WatchTogetherHostEngine.LOCAL_HOTSPOT ->
                    "Watch content directly from this device offline via QR code (no Wi-Fi or server needed)."
                WatchTogetherHostEngine.JELLYFIN_SYNCPLAY ->
                    "Watch content directly from this device."
            }
            is WatchTogetherHostPlan.Unavailable -> plan.reason
        }

    fun describeJellyfinSyncPlayOption(plan: WatchTogetherHostPlan): String =
        when (plan) {
            is WatchTogetherHostPlan.Start ->
                "Everyone streams this video from your Jellyfin server in sync."
            is WatchTogetherHostPlan.Unavailable -> plan.reason
        }
}
