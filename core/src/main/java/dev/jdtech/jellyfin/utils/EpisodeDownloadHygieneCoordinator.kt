package dev.jdtech.jellyfin.utils

import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.models.BulkDownloadSettings
import dev.jdtech.jellyfin.models.DownloadMode
import dev.jdtech.jellyfin.models.DownloadTaskKind
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinSourceType
import dev.jdtech.jellyfin.models.isDownloaded
import dev.jdtech.jellyfin.models.toSpatialFinEpisode
import dev.jdtech.jellyfin.models.toSpatialFinSource
import dev.jdtech.jellyfin.player.core.downloads.EpisodePlaybackStopListener
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.session.SessionActivationCoordinator
import dev.jdtech.jellyfin.session.SessionMode
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.spatialfin.unified.applock.AppLockManager
import dev.spatialfin.unified.applock.AppLockObserver
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

class EpisodeDownloadHygieneCoordinator(
    private val database: ServerDatabaseDao,
    private val repository: JellyfinRepository,
    private val downloader: Downloader,
    private val appPreferences: AppPreferences,
    private val sessionActivationCoordinator: SessionActivationCoordinator? = null,
    private val appLockObserver: AppLockObserver = AppLockObserver.NoOp,
) : EpisodePlaybackStopListener {

    private fun isFenceValid(
        expectedServerId: String?,
        expectedUserId: UUID?,
        expectedSessionEpoch: Long,
    ): Boolean {
        if (appLockObserver.lockState.value == AppLockManager.LockState.LOCKED) return false
        val coordinator = sessionActivationCoordinator ?: return true
        if (coordinator.isActivating.get()) return false
        val state = coordinator.sessionState.value
        if (state.sessionMode != SessionMode.SERVER_AUTHENTICATED) return false
        if (expectedSessionEpoch > 0L && coordinator.sessionEpoch.get() != expectedSessionEpoch) return false
        if (expectedServerId != null && state.activeServerId != expectedServerId) return false
        if (expectedUserId != null && state.activeUserId != expectedUserId) return false
        return true
    }

    override suspend fun onEpisodePlaybackStopped(
        itemId: UUID,
        playedPercentage: Int,
        markedPlayed: Boolean,
        serverId: String?,
        userId: UUID?,
        sessionEpoch: Long,
    ) {
        val isWatched = playedPercentage >= 90 || markedPlayed
        if (!isWatched) return

        val autoDelete = appPreferences.getValue(appPreferences.autoDeleteWatchedDownloads)
        val nextCount = appPreferences.getValue(appPreferences.autoDownloadNextEpisodesCount).coerceIn(0, 2)
        if (!autoDelete && nextCount <= 0) return

        if (!isFenceValid(serverId, userId, sessionEpoch)) return

        withContext(Dispatchers.IO) {
            val effectiveEpoch =
                if (sessionEpoch > 0L) sessionEpoch else (sessionActivationCoordinator?.sessionEpoch?.get() ?: 0L)
            val effectiveServerId = serverId ?: sessionActivationCoordinator?.sessionState?.value?.activeServerId
            val effectiveUserId = userId
                ?: sessionActivationCoordinator?.sessionState?.value?.activeUserId
                ?: runCatching { repository.getUserId() }.getOrNull()

            if (!isFenceValid(effectiveServerId, effectiveUserId, effectiveEpoch)) return@withContext

            val localEpisodeDto = database.getEpisodeOrNull(itemId)
            val localSources = database.getSources(itemId).filter {
                it.type == SpatialFinSourceType.LOCAL || it.type == SpatialFinSourceType.USB
            }
            val localEpisode = if (localEpisodeDto != null && effectiveUserId != null) {
                runCatching { localEpisodeDto.toSpatialFinEpisode(database, effectiveUserId) }.getOrNull()
            } else {
                null
            }

            val hadLocalDownload = localSources.isNotEmpty() ||
                localEpisode?.sources?.any {
                    it.type == SpatialFinSourceType.LOCAL || it.type == SpatialFinSourceType.USB
                } == true
            if (!hadLocalDownload) return@withContext

            val primaryTask = database.getDownloadTasksByItemId(itemId)
                .firstOrNull { it.kind == DownloadTaskKind.PRIMARY }
            val wasTranscoded =
                primaryTask?.finalPath?.endsWith("_transcoded.mp4", ignoreCase = true) == true ||
                    primaryTask?.requestUrl?.contains("Static=false", ignoreCase = true) == true ||
                    localSources.any { it.path.endsWith("_transcoded.mp4", ignoreCase = true) }

            val episode = localEpisode ?: run {
                if (!isFenceValid(effectiveServerId, effectiveUserId, effectiveEpoch)) return@withContext
                runCatching { repository.getItem(itemId) as? SpatialFinEpisode }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
            }

            val existingOfflineSource =
                episode?.sources?.firstOrNull {
                    it.type == SpatialFinSourceType.LOCAL || it.type == SpatialFinSourceType.USB
                } ?: localSources.firstOrNull()?.toSpatialFinSource(database)
            val preservedVolumeId = existingOfflineSource?.storageVolumeId ?: primaryTask?.storageVolumeId

            if (autoDelete && episode != null && existingOfflineSource != null) {
                if (!isFenceValid(effectiveServerId, effectiveUserId, effectiveEpoch)) return@withContext
                runCatching {
                    Timber.i("EpisodeDownloadHygiene: auto-deleting watched episode %s (%s)", episode.name, itemId)
                    downloader.deleteItem(episode, existingOfflineSource)
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    Timber.w(e, "EpisodeDownloadHygiene: failed to auto-delete watched episode %s", itemId)
                }
            }

            if (nextCount > 0 && episode != null) {
                if (!isFenceValid(effectiveServerId, effectiveUserId, effectiveEpoch)) return@withContext
                runCatching {
                    val candidates = resolveNextUnwatchedEpisodes(
                        seriesId = episode.seriesId,
                        seasonId = episode.seasonId,
                        currentSeasonNumber = episode.parentIndexNumber,
                        currentEpisodeNumber = episode.indexNumber,
                        finishedItemId = itemId,
                        limit = nextCount,
                        expectedServerId = effectiveServerId,
                        expectedUserId = effectiveUserId,
                        expectedEpoch = effectiveEpoch,
                    )
                    if (candidates.isNotEmpty() && isFenceValid(effectiveServerId, effectiveUserId, effectiveEpoch)) {
                        Timber.i(
                            "EpisodeDownloadHygiene: auto-queuing %d next episode(s) for series=%s volumeId=%s",
                            candidates.size,
                            episode.seriesId,
                            preservedVolumeId,
                        )
                        downloader.downloadItems(
                            episodes = candidates,
                            settings = BulkDownloadSettings(
                                mode = if (wasTranscoded) DownloadMode.TRANSCODED else DownloadMode.ORIGINAL,
                                targetVolumeId = preservedVolumeId,
                            ),
                        )
                    }
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    Timber.w(e, "EpisodeDownloadHygiene: failed to queue next episodes after %s", itemId)
                }
            }
        }
    }

    private suspend fun resolveNextUnwatchedEpisodes(
        seriesId: UUID,
        seasonId: UUID,
        currentSeasonNumber: Int,
        currentEpisodeNumber: Int,
        finishedItemId: UUID,
        limit: Int,
        expectedServerId: String?,
        expectedUserId: UUID?,
        expectedEpoch: Long,
    ): List<SpatialFinEpisode> {
        val collected = mutableListOf<SpatialFinEpisode>()
        val activeTaskItemIds = database.getAllDownloadTasks()
            .map { it.itemId }
            .toSet()

        if (!isFenceValid(expectedServerId, expectedUserId, expectedEpoch)) return emptyList()
        val currentSeasonEpisodes = runCatching {
            repository.getEpisodes(
                seriesId = seriesId,
                seasonId = seasonId,
                offline = false,
            )
        }.onFailure { if (it is CancellationException) throw it }
            .getOrDefault(emptyList())

        currentSeasonEpisodes
            .sortedBy { it.indexNumber }
            .filter { ep ->
                ep.id != finishedItemId &&
                    ep.indexNumber > currentEpisodeNumber &&
                    !ep.played &&
                    !ep.isDownloaded() &&
                    ep.id !in activeTaskItemIds
            }
            .forEach { ep ->
                if (collected.size < limit) {
                    collected.add(ep)
                }
            }

        if (collected.size >= limit) return collected
        if (!isFenceValid(expectedServerId, expectedUserId, expectedEpoch)) return emptyList()

        val seasons = runCatching {
            repository.getSeasons(seriesId = seriesId, offline = false)
        }.onFailure { if (it is CancellationException) throw it }
            .getOrDefault(emptyList())
            .filter { it.indexNumber > currentSeasonNumber && it.indexNumber > 0 }
            .sortedBy { it.indexNumber }

        for (nextSeason in seasons) {
            if (collected.size >= limit) break
            if (!isFenceValid(expectedServerId, expectedUserId, expectedEpoch)) return emptyList()
            val seasonEpisodes = runCatching {
                repository.getEpisodes(
                    seriesId = seriesId,
                    seasonId = nextSeason.id,
                    offline = false,
                )
            }.onFailure { if (it is CancellationException) throw it }
                .getOrDefault(emptyList())

            seasonEpisodes
                .sortedBy { it.indexNumber }
                .filter { ep ->
                    ep.id != finishedItemId &&
                        !ep.played &&
                        !ep.isDownloaded() &&
                        ep.id !in activeTaskItemIds
                }
                .forEach { ep ->
                    if (collected.size < limit) {
                        collected.add(ep)
                    }
                }
        }

        return collected
    }
}
