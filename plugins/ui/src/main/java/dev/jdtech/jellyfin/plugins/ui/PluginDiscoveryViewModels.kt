package dev.jdtech.jellyfin.plugins.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.plugins.contract.PluginChannel
import dev.jdtech.jellyfin.plugins.contract.PluginContentRepository
import dev.jdtech.jellyfin.plugins.contract.PluginPlaylist
import dev.jdtech.jellyfin.plugins.contract.PluginRepository
import dev.jdtech.jellyfin.plugins.contract.PluginSearchCapabilities
import dev.jdtech.jellyfin.plugins.contract.PluginUrlMatch
import dev.jdtech.jellyfin.plugins.contract.UniversalMediaItem
import dev.jdtech.jellyfin.plugins.contract.UniversalSpatialFinItem
import dev.jdtech.jellyfin.plugins.contract.toSpatialFinItem
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PluginBrowseUiState(
    val pluginId: String = "",
    val pluginName: String = "",
    val rowId: String? = null,
    val presentation: String? = null,
    val items: List<UniversalSpatialFinItem> = emptyList(),
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val hasMore: Boolean = false,
    val pagerId: String? = null,
    val runtimeEpoch: Long = 0L,
    val searchQuery: String = "",
    val searchCapabilities: PluginSearchCapabilities = PluginSearchCapabilities(),
    val selectedType: String? = null,
    val selectedSort: String? = null,
    val error: String? = null,
)

@HiltViewModel
class PluginBrowseViewModel @Inject constructor(
    private val contentRepository: PluginContentRepository,
    private val pluginRepository: PluginRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(PluginBrowseUiState())
    val state = _state.asStateFlow()

    fun load(pluginId: String, rowId: String? = null) {
        val plugin = pluginRepository.getInstalledPlugins().find { it.id == pluginId }
        val row = rowId?.let { id ->
            plugin?.let { pluginRepository.getPluginHomeRows(it).find { r -> r.id == id } }
        }
        _state.update {
            it.copy(
                pluginId = pluginId,
                rowId = rowId,
                pluginName = row?.name ?: plugin?.name ?: pluginId,
                presentation = row?.presentation ?: plugin?.presentation,
                isLoading = true,
                error = null,
            )
        }
        viewModelScope.launch {
            contentRepository.getSearchCapabilities(pluginId).onSuccess { caps ->
                _state.update { it.copy(searchCapabilities = caps) }
            }
        }
        viewModelScope.launch {
            contentRepository.getHome(pluginId, row)
                .onSuccess { page ->
                    _state.update {
                        it.copy(
                            items = page.items.map(UniversalMediaItem::toSpatialFinItem),
                            hasMore = page.hasMore,
                            pagerId = page.pagerId,
                            runtimeEpoch = page.runtimeEpoch,
                            isLoading = false,
                            error = null,
                        )
                    }
                }
                .onFailure { err ->
                    _state.update {
                        it.copy(isLoading = false, error = err.message ?: "Failed to load plugin feed")
                    }
                }
        }
    }

    fun search(
        query: String,
        type: String? = _state.value.selectedType,
        sort: String? = _state.value.selectedSort,
    ) {
        val pluginId = _state.value.pluginId
        if (pluginId.isBlank()) return
        _state.update {
            it.copy(searchQuery = query, selectedType = type, selectedSort = sort, isLoading = true, error = null)
        }
        viewModelScope.launch {
            if (query.isBlank()) {
                load(pluginId, _state.value.rowId)
                return@launch
            }
            contentRepository.search(pluginId, query, type = type, sort = sort)
                .onSuccess { page ->
                    _state.update {
                        it.copy(
                            items = page.items.map(UniversalMediaItem::toSpatialFinItem),
                            hasMore = page.hasMore,
                            pagerId = page.pagerId,
                            runtimeEpoch = page.runtimeEpoch,
                            isLoading = false,
                        )
                    }
                }
                .onFailure { err ->
                    _state.update {
                        it.copy(isLoading = false, error = err.message ?: "Search failed")
                    }
                }
        }
    }

    fun loadNextPage() {
        val s = _state.value
        val pagerId = s.pagerId ?: return
        if (!s.hasMore || s.isLoadingMore) return
        _state.update { it.copy(isLoadingMore = true) }
        viewModelScope.launch {
            contentRepository.nextPage(s.pluginId, pagerId, s.runtimeEpoch)
                .onSuccess { page ->
                    _state.update {
                        it.copy(
                            items = it.items + page.items.map(UniversalMediaItem::toSpatialFinItem),
                            hasMore = page.hasMore,
                            pagerId = page.pagerId,
                            runtimeEpoch = page.runtimeEpoch,
                            isLoadingMore = false,
                        )
                    }
                }
                .onFailure { err ->
                    _state.update { it.copy(isLoadingMore = false, error = err.message) }
                }
        }
    }

    fun pinRuntime(pluginId: String): () -> Unit = contentRepository.pinScreenRuntime(pluginId)
}

data class PluginChannelUiState(
    val channel: PluginChannel? = null,
    val items: List<UniversalSpatialFinItem> = emptyList(),
    val playlists: List<PluginPlaylist> = emptyList(),
    val isLoading: Boolean = false,
    val hasMore: Boolean = false,
    val pagerId: String? = null,
    val runtimeEpoch: Long = 0L,
    val error: String? = null,
)

@HiltViewModel
class PluginChannelViewModel @Inject constructor(
    private val contentRepository: PluginContentRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(PluginChannelUiState())
    val state = _state.asStateFlow()

    fun load(pluginId: String, channelUrl: String) {
        _state.update { it.copy(isLoading = true, error = null) }
        viewModelScope.launch {
            val ch = contentRepository.getChannel(pluginId, channelUrl).getOrNull()
            val contents = contentRepository.getChannelContents(pluginId, channelUrl).getOrNull()
            val pls = contentRepository.getChannelPlaylists(pluginId, channelUrl).getOrDefault(emptyList())
            _state.update {
                it.copy(
                    channel = ch,
                    items = contents?.items?.map(UniversalMediaItem::toSpatialFinItem).orEmpty(),
                    playlists = pls,
                    hasMore = contents?.hasMore == true,
                    pagerId = contents?.pagerId,
                    runtimeEpoch = contents?.runtimeEpoch ?: 0L,
                    isLoading = false,
                    error = if (ch == null && contents == null) "Unable to load channel" else null,
                )
            }
        }
    }

    fun loadNextPage(pluginId: String) {
        val s = _state.value
        val pid = s.pagerId ?: return
        if (!s.hasMore) return
        viewModelScope.launch {
            contentRepository.nextPage(pluginId, pid, s.runtimeEpoch).onSuccess { page ->
                _state.update {
                    it.copy(
                        items = it.items + page.items.map(UniversalMediaItem::toSpatialFinItem),
                        hasMore = page.hasMore,
                        pagerId = page.pagerId,
                        runtimeEpoch = page.runtimeEpoch,
                    )
                }
            }
        }
    }

    fun pinRuntime(pluginId: String): () -> Unit = contentRepository.pinScreenRuntime(pluginId)
}

data class PluginPlaylistUiState(
    val playlist: PluginPlaylist? = null,
    val items: List<UniversalSpatialFinItem> = emptyList(),
    val isLoading: Boolean = false,
    val error: String? = null,
)

@HiltViewModel
class PluginPlaylistViewModel @Inject constructor(
    private val contentRepository: PluginContentRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(PluginPlaylistUiState())
    val state = _state.asStateFlow()

    fun load(pluginId: String, playlistUrl: String) {
        _state.update { it.copy(isLoading = true, error = null) }
        viewModelScope.launch {
            contentRepository.getPlaylist(pluginId, playlistUrl)
                .onSuccess { pl ->
                    _state.update {
                        it.copy(
                            playlist = pl,
                            items = pl.items.map(UniversalMediaItem::toSpatialFinItem),
                            isLoading = false,
                        )
                    }
                }
                .onFailure { err ->
                    _state.update { it.copy(isLoading = false, error = err.message ?: "Unable to load playlist") }
                }
        }
    }

    fun pinRuntime(pluginId: String): () -> Unit = contentRepository.pinScreenRuntime(pluginId)
}

@HiltViewModel
class PluginUrlRouterViewModel @Inject constructor(
    private val contentRepository: PluginContentRepository,
) : ViewModel() {
    private val _matches = MutableStateFlow<List<PluginUrlMatch>>(emptyList())
    val matches = _matches.asStateFlow()

    private val _isMatching = MutableStateFlow(false)
    val isMatching = _isMatching.asStateFlow()

    fun matchUrl(url: String) {
        viewModelScope.launch {
            _isMatching.value = true
            _matches.value = contentRepository.matchUrl(url.trim())
            _isMatching.value = false
        }
    }
}
