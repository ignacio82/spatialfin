package dev.jdtech.jellyfin.player.core.domain.models

enum class PlayerContentSource {
    JELLYFIN,
    LOCAL,
    NETWORK,
    UNIVERSAL,
    LOCAL_SYNC_GUEST;

    /** True when playback progress and played-on-outro writes are permitted. */
    val persistsWatchProgress: Boolean
        get() = this != LOCAL_SYNC_GUEST

    /** True when reaching EOF on the last item exits the player via NavigateBack. */
    val exitsOnMediaEnd: Boolean
        get() = this != LOCAL_SYNC_GUEST

    /** True when inbound Jellyfin WebSocket Playstate/GeneralCommand messages may control playback. */
    val allowsJellyfinRemoteControl: Boolean
        get() = this != LOCAL_SYNC_GUEST

    /** True when track selections should persist SeriesLanguageOverride into AppPreferences. */
    val persistsLanguageOverrides: Boolean
        get() = this != LOCAL_SYNC_GUEST
}
