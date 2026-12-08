package dev.jdtech.jellyfin.remote

import dev.jdtech.jellyfin.models.normalizeJellyfinId
import java.util.UUID
import org.jellyfin.sdk.model.api.SessionInfoDto

data class RemoteSessionDropCounts(
    val blankId: Int = 0,
    val unsupportedRemote: Int = 0,
    val noNowPlaying: Int = 0,
    val nonSpatialFinOrWatch: Int = 0,
    val ownDeviceOrMissingDeviceId: Int = 0,
    val missingUserId: Int = 0,
    val otherUserFiltered: Int = 0,
)

data class RemoteSessionFilterResult(
    val sessions: List<SessionInfoDto>,
    val dropCounts: RemoteSessionDropCounts,
)

object RemoteSessionFilterPolicy {

    private val EMPTY_UUID = UUID(0L, 0L)

    fun isOwnUserSession(session: SessionInfoDto, activeUserId: UUID?): Boolean {
        val sessionUserId = session.userId?.takeIf { it != EMPTY_UUID } ?: return false
        val currentUserId = activeUserId?.takeIf { it != EMPTY_UUID } ?: return false
        return normalizeJellyfinId(sessionUserId.toString()) ==
            normalizeJellyfinId(currentUserId.toString())
    }

    fun filterAndSort(
        sessions: List<SessionInfoDto>,
        activeUserId: UUID?,
        ownDeviceId: String?,
        allowOtherUsers: Boolean,
        serverPolicyAllowsOtherUsers: Boolean,
    ): RemoteSessionFilterResult {
        if (activeUserId == null) {
            return RemoteSessionFilterResult(
                sessions = emptyList(),
                dropCounts = RemoteSessionDropCounts(missingUserId = sessions.size),
            )
        }
        val normalizedOwnDeviceId = ownDeviceId?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedOwnDeviceId == null) {
            return RemoteSessionFilterResult(
                sessions = emptyList(),
                dropCounts = RemoteSessionDropCounts(ownDeviceOrMissingDeviceId = sessions.size),
            )
        }

        val allowCrossUser = allowOtherUsers && serverPolicyAllowsOtherUsers
        var blankId = 0
        var unsupportedRemote = 0
        var noNowPlaying = 0
        var nonSpatialFinOrWatch = 0
        var ownDevice = 0
        var missingUserId = 0
        var otherUserFiltered = 0

        val eligible = ArrayList<SessionInfoDto>(sessions.size)
        for (session in sessions) {
            if (session.id.isNullOrBlank()) {
                blankId++
                continue
            }
            if (!session.supportsRemoteControl) {
                unsupportedRemote++
                continue
            }
            if (session.nowPlayingItem == null) {
                noNowPlaying++
                continue
            }
            val client = session.client.orEmpty()
            val isSpatialFin = client.contains("SpatialFin", ignoreCase = true)
            val isWatch = client.contains("Watch", ignoreCase = true)
            if (!isSpatialFin || isWatch) {
                nonSpatialFinOrWatch++
                continue
            }
            val sessionDeviceId = session.deviceId?.trim()
            if (sessionDeviceId.isNullOrEmpty() || sessionDeviceId == normalizedOwnDeviceId) {
                ownDevice++
                continue
            }
            if (session.userId == null || session.userId == EMPTY_UUID) {
                missingUserId++
                continue
            }
            if (!isOwnUserSession(session, activeUserId) && !allowCrossUser) {
                otherUserFiltered++
                continue
            }
            eligible.add(session)
        }

        eligible.sortWith(
            compareByDescending<SessionInfoDto> { isOwnUserSession(it, activeUserId) }
                .thenByDescending { it.playState?.isPaused != true }
                .thenBy { it.deviceName.orEmpty().lowercase() }
                .thenBy { it.nowPlayingItem?.name.orEmpty().lowercase() },
        )

        return RemoteSessionFilterResult(
            sessions = eligible,
            dropCounts = RemoteSessionDropCounts(
                blankId = blankId,
                unsupportedRemote = unsupportedRemote,
                noNowPlaying = noNowPlaying,
                nonSpatialFinOrWatch = nonSpatialFinOrWatch,
                ownDeviceOrMissingDeviceId = ownDevice,
                missingUserId = missingUserId,
                otherUserFiltered = otherUserFiltered,
            ),
        )
    }

    /**
     * Retains [previouslySelectedId] while present in [filtered]. Otherwise auto-selects only the
     * highest-priority own-user session and never auto-selects another user's session.
     */
    fun resolveSelectedSession(
        filtered: List<SessionInfoDto>,
        previouslySelectedId: String?,
        activeUserId: UUID?,
    ): SessionInfoDto? {
        if (filtered.isEmpty()) return null
        if (!previouslySelectedId.isNullOrBlank()) {
            filtered.firstOrNull { it.id == previouslySelectedId }?.let { return it }
        }
        return filtered.firstOrNull { isOwnUserSession(it, activeUserId) }
    }

    /**
     * Advances to the next session in [sessions] after [currentSessionId], wrapping around.
     */
    fun cycleNextSession(
        sessions: List<SessionInfoDto>,
        currentSessionId: String?,
    ): SessionInfoDto? {
        if (sessions.isEmpty()) return null
        if (sessions.size == 1) return sessions.first()
        val currentIndex = sessions.indexOfFirst { it.id == currentSessionId }
        val nextIndex = if (currentIndex < 0) 0 else (currentIndex + 1) % sessions.size
        return sessions[nextIndex]
    }
}
