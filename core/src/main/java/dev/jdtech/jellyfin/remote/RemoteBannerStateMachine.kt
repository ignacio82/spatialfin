package dev.jdtech.jellyfin.remote

enum class RemoteBannerMode {
    HIDDEN,
    BANNER_OPEN,
    COLLAPSED_PILL,
    SHEET_OPEN,
}

data class RemoteBannerState(
    val isBannerCollapsed: Boolean = false,
    val isSheetOpen: Boolean = false,
) {
    fun resolveMode(
        isAuthenticated: Boolean,
        availableSessionCount: Int,
        hasBoundSession: Boolean,
    ): RemoteBannerMode {
        if (!isAuthenticated || availableSessionCount <= 0) return RemoteBannerMode.HIDDEN
        if (isSheetOpen) return RemoteBannerMode.SHEET_OPEN
        if (isBannerCollapsed || !hasBoundSession) return RemoteBannerMode.COLLAPSED_PILL
        return RemoteBannerMode.BANNER_OPEN
    }

    fun collapse(): RemoteBannerState = copy(isBannerCollapsed = true, isSheetOpen = false)

    fun expandBanner(): RemoteBannerState = copy(isBannerCollapsed = false)

    fun activateCollapsedPill(hasBoundSession: Boolean): RemoteBannerState =
        if (hasBoundSession) {
            copy(isBannerCollapsed = false, isSheetOpen = false)
        } else {
            copy(isSheetOpen = true)
        }

    fun openSheet(): RemoteBannerState = copy(isSheetOpen = true)

    fun closeSheet(): RemoteBannerState = copy(isSheetOpen = false)

    companion object {
        fun resetForUserChange(): RemoteBannerState = RemoteBannerState()
    }
}
