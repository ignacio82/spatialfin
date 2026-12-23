package dev.jdtech.jellyfin.plugins.runtime.handoff

import dev.jdtech.jellyfin.plugins.contract.LanPluginHandoffHandler
import dev.jdtech.jellyfin.plugins.contract.PluginUrlHandoffResult
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Receives plugin manifest URLs submitted over `:41230` (`POST /api/v1/plugin-install`)
 * and forwards them to the active TV/XR plugin management screen for explicit review & consent.
 */
@Singleton
class LanPluginHandoffHandlerImpl @Inject constructor() : LanPluginHandoffHandler {

    private val _incomingManifestUrls = MutableSharedFlow<String>(extraBufferCapacity = 4)
    override val incomingManifestUrls: SharedFlow<String> = _incomingManifestUrls.asSharedFlow()

    private val reviewInProgress = AtomicBoolean(false)
    private val rateLock = Any()
    private val recentSubmitTimestamps = ArrayDeque<Long>()

    override fun setReviewInProgress(active: Boolean) {
        reviewInProgress.set(active)
    }

    override suspend fun submitManifestUrl(rawUrl: String): PluginUrlHandoffResult {
        val now = System.currentTimeMillis()
        val rateLimited = synchronized(rateLock) {
            while (recentSubmitTimestamps.isNotEmpty() && now - recentSubmitTimestamps.first() > RATE_WINDOW_MS) {
                recentSubmitTimestamps.removeFirst()
            }
            if (recentSubmitTimestamps.size >= MAX_SUBMITS_PER_WINDOW) {
                true
            } else {
                recentSubmitTimestamps.addLast(now)
                false
            }
        }
        if (rateLimited) return PluginUrlHandoffResult.RateLimited
        if (reviewInProgress.get()) return PluginUrlHandoffResult.ReviewInProgress

        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return PluginUrlHandoffResult.InvalidUrl("Manifest URL cannot be empty")
        val normalized = if (trimmed.startsWith("grayjay://plugin/", ignoreCase = true)) {
            trimmed.substring("grayjay://plugin/".length).trim()
        } else {
            trimmed
        }
        val uri = runCatching { URI(normalized) }.getOrNull()
            ?: return PluginUrlHandoffResult.InvalidUrl("Malformed URL")
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "https") {
            return PluginUrlHandoffResult.UnsupportedScheme(scheme.ifBlank { "none" })
        }
        if (uri.host.isNullOrBlank()) {
            return PluginUrlHandoffResult.InvalidUrl("Missing host")
        }
        _incomingManifestUrls.tryEmit(normalized)
        return PluginUrlHandoffResult.Accepted(normalized)
    }

    companion object {
        private const val RATE_WINDOW_MS = 60_000L
        private const val MAX_SUBMITS_PER_WINDOW = 10
    }
}
