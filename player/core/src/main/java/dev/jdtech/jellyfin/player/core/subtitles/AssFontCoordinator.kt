package dev.jdtech.jellyfin.player.core.subtitles

import dev.jdtech.jellyfin.models.SpatialFinMediaAttachment
import dev.jdtech.jellyfin.player.core.domain.models.PlayerContentSource
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * Source specification describing where an episode/movie's embedded ASS fonts live.
 */
sealed class AssFontSourceSpec {
    abstract val sourceKey: String

    /**
     * Unencrypted remote Jellyfin stream whose font attachments are fetched via
     * `repository.getMediaAttachment(itemId, mediaSourceId, index)` and cached in [AssFontDiskCache].
     */
    data class RemoteJellyfin(
        val serverId: String,
        val itemId: UUID,
        val mediaSourceId: String,
        val attachments: List<SpatialFinMediaAttachment>,
        val fetchAttachment: suspend (UUID, String, Int) -> ByteArray?,
    ) : AssFontSourceSpec() {
        override val sourceKey: String = "jf:$serverId:$itemId:$mediaSourceId"
    }

    /**
     * Local, downloaded (possibly encrypted), USB, or LAN/SMB Matroska container whose font
     * attachments are extracted in memory only (NEVER persisted to plaintext disk cache).
     */
    data class LocalMatroska(
        val uriString: String,
        val isEncryptedOrProtected: Boolean = false,
        val extractFonts: suspend (String) -> List<Pair<String, ByteArray>>,
    ) : AssFontSourceSpec() {
        override val sourceKey: String = "mkv:$uriString"
    }

    /** No embedded fonts available (e.g. third-party HTTP cast or MP4). */
    data object None : AssFontSourceSpec() {
        override val sourceKey: String = "none"
    }
}

/**
 * Zero-blocking per-episode ASS font coordinator shared across XR, Beam, TV, and both FCast hosts.
 *
 * Guarantees:
 * - Never blocks `ExoPlayer:Playback` — fonts stream asynchronously and apply via
 *   [LibassRenderer.replaceEpisodeFonts] with monotonic [fontEpoch] ordering so stale fetches
 *   cannot overwrite a newer episode.
 * - Deduplicates identical [AssFontSourceSpec.sourceKey] activations (e.g. track switches or
 *   recomposition within the same episode).
 * - Parallelizes remote Jellyfin font downloads (`Semaphore(4)`) with strict per-font (`6 s`,
 *   `16 MB`) and per-item (`64 MB`, `64` files) budgets.
 * - Supports silent prefetching for the upcoming episode (`uiState.nextEpisode`).
 * - Keeps encrypted/local/USB fonts strictly in RAM and zeroes/clears them on [clearSensitiveMemory].
 */
class AssFontCoordinator(
    private val scope: CoroutineScope,
    private val libassRenderer: LibassRenderer?,
    private val diskCache: AssFontDiskCache?,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val perFontTimeoutMs: Long = DEFAULT_PER_FONT_TIMEOUT_MS,
) {
    private val epochCounter = AtomicLong(0L)
    private val stateLock = Any()
    private var activeSourceKey: String? = null
    private var activeJob: Job? = null
    private var prefetchJob: Job? = null
    private var prefetchedKey: String? = null
    private var prefetchedFonts: List<Pair<String, ByteArray>>? = null
    private var prefetchedOrigin: String = "none"

    /**
     * Activates font loading for [spec]. Returns immediately without blocking the caller.
     */
    fun activate(spec: AssFontSourceSpec) {
        val renderer = libassRenderer ?: return
        val epoch: Long
        val cachedPrefetch: Pair<List<Pair<String, ByteArray>>, String>?
        synchronized(stateLock) {
            if (activeSourceKey == spec.sourceKey) {
                return
            }
            activeSourceKey = spec.sourceKey
            activeJob?.cancel()
            epoch = epochCounter.incrementAndGet()
            cachedPrefetch = if (prefetchedKey == spec.sourceKey && prefetchedFonts != null) {
                val fonts = prefetchedFonts!!
                val origin = prefetchedOrigin
                prefetchedKey = null
                prefetchedFonts = null
                prefetchedOrigin = "none"
                fonts to origin
            } else {
                null
            }
        }

        if (spec is AssFontSourceSpec.None) {
            renderer.replaceEpisodeFonts(fontEpoch = epoch, fonts = emptyList(), origin = "none")
            return
        }

        if (cachedPrefetch != null) {
            val (fonts, origin) = cachedPrefetch
            renderer.replaceEpisodeFonts(fontEpoch = epoch, fonts = fonts, origin = origin)
            return
        }

        val job = scope.launch(ioDispatcher) {
            try {
                val (fonts, origin) = loadFontsForSpec(spec)
                if (epochCounter.get() == epoch) {
                    renderer.replaceEpisodeFonts(fontEpoch = epoch, fonts = fonts, origin = origin)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.w(t, "subtitle: AssFontCoordinator activate failed for key=%s", spec.sourceKey)
                if (epochCounter.get() == epoch) {
                    renderer.replaceEpisodeFonts(fontEpoch = epoch, fonts = emptyList(), origin = "none")
                }
            }
        }
        synchronized(stateLock) {
            if (epochCounter.get() == epoch) {
                activeJob = job
            } else {
                job.cancel()
            }
        }
    }

    /**
     * Warms fonts for the upcoming episode (`nextEpisode`) in the background without disturbing
     * the currently playing episode's native libass font table.
     */
    fun prefetch(spec: AssFontSourceSpec) {
        if (libassRenderer == null || spec is AssFontSourceSpec.None) return
        synchronized(stateLock) {
            if (activeSourceKey == spec.sourceKey || prefetchedKey == spec.sourceKey) return
            prefetchJob?.cancel()
        }
        val job = scope.launch(ioDispatcher) {
            try {
                val (fonts, origin) = loadFontsForSpec(spec)
                synchronized(stateLock) {
                    if (activeSourceKey != spec.sourceKey) {
                        prefetchedKey = spec.sourceKey
                        prefetchedFonts = fonts
                        prefetchedOrigin = origin
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.d(t, "subtitle: AssFontCoordinator prefetch skipped for key=%s", spec.sourceKey)
            }
        }
        synchronized(stateLock) {
            prefetchJob = job
        }
    }

    /** Forwards active subtitle track locale/family updates to libass for AFontMatcher fallback. */
    fun setActiveTrackLocale(defaultFamily: String, languageTag: String) {
        libassRenderer?.reloadFonts(defaultFamily = defaultFamily, languageTag = languageTag)
    }

    /**
     * Cancels in-flight jobs and drops all in-memory font byte arrays (e.g. on App Lock,
     * `onStop`, or `onDestroy`).
     */
    fun clearSensitiveMemory() {
        synchronized(stateLock) {
            activeJob?.cancel()
            activeJob = null
            prefetchJob?.cancel()
            prefetchJob = null
            activeSourceKey = null
            prefetchedKey = null
            prefetchedFonts = null
            prefetchedOrigin = "none"
        }
    }

    private suspend fun loadFontsForSpec(
        spec: AssFontSourceSpec,
    ): Pair<List<Pair<String, ByteArray>>, String> = when (spec) {
        is AssFontSourceSpec.None -> emptyList<Pair<String, ByteArray>>() to "none"
        is AssFontSourceSpec.RemoteJellyfin -> loadRemoteJellyfinFonts(spec)
        is AssFontSourceSpec.LocalMatroska -> loadLocalMatroskaFonts(spec)
    }

    private suspend fun loadRemoteJellyfinFonts(
        spec: AssFontSourceSpec.RemoteJellyfin,
    ): Pair<List<Pair<String, ByteArray>>, String> {
        val candidates = spec.attachments
            .filter { AssFontFilter.isFontAttachment(it.fileName, it.mimeType, it.codec) }
            .take(MAX_FONTS_PER_ITEM)

        if (candidates.isEmpty()) {
            return emptyList<Pair<String, ByteArray>>() to "none"
        }

        val limiter = Semaphore(MAX_CONCURRENT_FETCHES)
        data class LoadedFont(val name: String, val bytes: ByteArray, val fromCache: Boolean)

        val fetched = coroutineScope {
            candidates.map { attachment ->
                async(ioDispatcher) {
                    val fileName = attachment.fileName.ifBlank {
                        "attachment-${spec.mediaSourceId}-${attachment.index}.ttf"
                    }
                    val cacheKey = diskCache?.cacheKey(spec.serverId, spec.mediaSourceId, attachment.index)
                    val cached = cacheKey?.let { diskCache.get(it) }
                    if (cached != null && cached.size <= MAX_BYTES_PER_FONT) {
                        return@async LoadedFont(fileName, cached, fromCache = true)
                    }
                    val downloaded = limiter.withPermit {
                        withTimeoutOrNull(perFontTimeoutMs) {
                            runCatching {
                                spec.fetchAttachment(spec.itemId, spec.mediaSourceId, attachment.index)
                            }.getOrNull()
                        }
                    } ?: return@async null
                    if (downloaded.isEmpty() || downloaded.size > MAX_BYTES_PER_FONT) {
                        Timber.w(
                            "subtitle: dropping oversized/empty font attachment idx=%d size=%d",
                            attachment.index,
                            downloaded.size,
                        )
                        return@async null
                    }
                    if (!AssFontFilter.isValidFontMagic(downloaded)) {
                        Timber.w("subtitle: dropping invalid font magic idx=%d", attachment.index)
                        return@async null
                    }
                    if (cacheKey != null) {
                        diskCache.put(cacheKey, downloaded)
                    }
                    LoadedFont(fileName, downloaded, fromCache = false)
                }
            }.awaitAll().filterNotNull()
        }

        var totalBytes = 0L
        var cacheHits = 0
        var networkHits = 0
        val accepted = mutableListOf<Pair<String, ByteArray>>()
        for (font in fetched) {
            if (totalBytes + font.bytes.size > MAX_TOTAL_BYTES_PER_ITEM) break
            totalBytes += font.bytes.size
            accepted.add(font.name to font.bytes)
            if (font.fromCache) cacheHits++ else networkHits++
        }

        val origin = when {
            accepted.isEmpty() -> "none"
            cacheHits > 0 && networkHits == 0 -> "disk-cache"
            networkHits > 0 && cacheHits == 0 -> "jellyfin"
            else -> "mixed"
        }
        Timber.i(
            "subtitle: resolved %d/%d remote ASS fonts (%d KB, origin=%s)",
            accepted.size,
            candidates.size,
            totalBytes / 1024L,
            origin,
        )
        return accepted to origin
    }

    private suspend fun loadLocalMatroskaFonts(
        spec: AssFontSourceSpec.LocalMatroska,
    ): Pair<List<Pair<String, ByteArray>>, String> {
        val rawFonts = runCatching { spec.extractFonts(spec.uriString) }
            .onFailure { Timber.w(it, "subtitle: local MKV font extraction failed") }
            .getOrDefault(emptyList())
        if (rawFonts.isEmpty()) return emptyList<Pair<String, ByteArray>>() to "none"

        var totalBytes = 0L
        val accepted = mutableListOf<Pair<String, ByteArray>>()
        for ((name, bytes) in rawFonts) {
            if (accepted.size >= MAX_FONTS_PER_ITEM) break
            if (bytes.isEmpty() || bytes.size > MAX_BYTES_PER_FONT) continue
            if (!AssFontFilter.isValidFontMagic(bytes)) continue
            if (totalBytes + bytes.size > MAX_TOTAL_BYTES_PER_ITEM) break
            totalBytes += bytes.size
            accepted.add(name to bytes)
        }
        val origin = if (accepted.isEmpty()) "none" else "local-mkv"
        Timber.i(
            "subtitle: extracted %d local MKV ASS fonts (%d KB, memoryOnly=%b)",
            accepted.size,
            totalBytes / 1024L,
            spec.isEncryptedOrProtected,
        )
        return accepted to origin
    }

    companion object {
        const val MAX_CONCURRENT_FETCHES = 4
        const val DEFAULT_PER_FONT_TIMEOUT_MS = 6_000L
        const val MAX_BYTES_PER_FONT = 16 * 1024 * 1024          // 16 MB
        const val MAX_TOTAL_BYTES_PER_ITEM = 64 * 1024 * 1024    // 64 MB
        const val MAX_FONTS_PER_ITEM = 64

        /**
         * Resolves the appropriate [AssFontSourceSpec] for a [PlayerItem].
         *
         * - Remote unencrypted Jellyfin HTTP(S) items with `mediaAttachments` -> [AssFontSourceSpec.RemoteJellyfin]
         * - Local, offline-downloaded, USB, or LAN/SMB Matroska sources (when [localExtractor] is
         *   provided) -> [AssFontSourceSpec.LocalMatroska] (memory-only; never written to disk cache)
         * - Anything else -> [AssFontSourceSpec.None]
         */
        fun specForPlayerItem(
            item: PlayerItem?,
            serverId: String?,
            fetchAttachment: suspend (UUID, String, Int) -> ByteArray?,
            localExtractor: (suspend (String) -> List<Pair<String, ByteArray>>)? = null,
            localSyncFontBundleFetcher: (suspend (String) -> List<Pair<String, ByteArray>>)? = null,
        ): AssFontSourceSpec {
            if (item == null) return AssFontSourceSpec.None
            if (item.contentSource == PlayerContentSource.LOCAL_SYNC_GUEST) {
                val bundleUrl = item.localSyncFontBundleUrl
                if (localSyncFontBundleFetcher != null && !bundleUrl.isNullOrBlank()) {
                    return AssFontSourceSpec.LocalMatroska(
                        uriString = bundleUrl,
                        isEncryptedOrProtected = true,
                        extractFonts = localSyncFontBundleFetcher,
                    )
                }
                return AssFontSourceSpec.None
            }
            val uri = item.mediaSourceUri
            val isRemoteHttp = uri.startsWith("http://", ignoreCase = true) ||
                uri.startsWith("https://", ignoreCase = true)
            if (item.contentSource == PlayerContentSource.JELLYFIN && isRemoteHttp) {
                if (item.mediaAttachments.isEmpty() || serverId.isNullOrBlank()) {
                    return AssFontSourceSpec.None
                }
                return AssFontSourceSpec.RemoteJellyfin(
                    serverId = serverId,
                    itemId = item.itemId,
                    mediaSourceId = item.mediaSourceId,
                    attachments = item.mediaAttachments,
                    fetchAttachment = fetchAttachment,
                )
            }
            if (localExtractor != null && uri.isNotBlank() && isMatroskaCandidate(uri, item.mimeType)) {
                return AssFontSourceSpec.LocalMatroska(
                    uriString = uri,
                    isEncryptedOrProtected = true,
                    extractFonts = localExtractor,
                )
            }
            return AssFontSourceSpec.None
        }

        fun isMatroskaCandidate(uri: String, mimeType: String? = null): Boolean {
            val mime = mimeType?.lowercase().orEmpty()
            if (mime.contains("matroska") || mime.contains("x-mkv") || mime.contains("webm")) {
                return true
            }
            val path = uri.substringBefore('?').substringBefore('#').lowercase()
            return path.endsWith(".mkv") ||
                path.endsWith(".mks") ||
                path.endsWith(".mka") ||
                path.endsWith(".webm") ||
                path.endsWith(".mkv.enc") ||
                path.startsWith("content://")
        }
    }
}
