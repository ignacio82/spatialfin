package dev.spatialfin.tv

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.models.HomeItem
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.plugins.contract.AuthCaptureRequest
import dev.jdtech.jellyfin.plugins.contract.AuthHandoffSessionInfo
import dev.jdtech.jellyfin.plugins.contract.InteractionMode
import dev.jdtech.jellyfin.plugins.contract.LanPluginHandoffHandler
import dev.jdtech.jellyfin.plugins.contract.PluginAuthHandoffServer
import dev.jdtech.jellyfin.plugins.contract.PluginAuthState
import dev.jdtech.jellyfin.plugins.contract.PluginConfig
import dev.jdtech.jellyfin.plugins.contract.PluginContentRepository
import dev.jdtech.jellyfin.plugins.contract.PluginInstallPreview
import dev.jdtech.jellyfin.plugins.contract.PluginRepository
import dev.jdtech.jellyfin.plugins.contract.PluginTrustRecord
import dev.jdtech.jellyfin.plugins.contract.UniversalMediaItem
import dev.jdtech.jellyfin.plugins.contract.UniversalSpatialFinItem
import dev.jdtech.jellyfin.plugins.contract.toSpatialFinItem
import dev.jdtech.jellyfin.setup.lan.LanSetupController
import dev.jdtech.jellyfin.setup.lan.LanSetupMode
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Pure D-pad Android TV plugin screens depending ONLY on `:plugins:contract` and `:setup`.
 * Zero `:plugins:ui`, zero CameraX, zero WebView imports.
 */
data class TvPluginRowItem(
    val config: PluginConfig,
    val trust: PluginTrustRecord?,
    val auth: PluginAuthState,
)

@HiltViewModel
class TvPluginManagementViewModel @Inject constructor(
    private val pluginRepository: PluginRepository,
    private val lanSetupController: LanSetupController,
    private val lanPluginHandoffHandler: LanPluginHandoffHandler,
    private val authHandoffServer: PluginAuthHandoffServer,
) : ViewModel() {

    private val _plugins = MutableStateFlow<List<TvPluginRowItem>>(emptyList())
    val plugins = _plugins.asStateFlow()

    private val _installPreview = MutableStateFlow<PluginInstallPreview?>(null)
    val installPreview = _installPreview.asStateFlow()

    private val _authHandoffInfo = MutableStateFlow<AuthHandoffSessionInfo?>(null)
    val authHandoffInfo = _authHandoffInfo.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage = _statusMessage.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy = _isBusy.asStateFlow()

    val lanUiState = lanSetupController.uiState

    init {
        viewModelScope.launch { pluginRepository.settingsChanges.collect { refresh() } }
        viewModelScope.launch {
            lanPluginHandoffHandler.incomingManifestUrls.collect { manifestUrl ->
                previewInstallUrl(manifestUrl)
            }
        }
        refresh()
    }

    fun refresh() {
        _plugins.value = pluginRepository.getInstalledPlugins().mapNotNull { cfg ->
            val id = cfg.id ?: return@mapNotNull null
            TvPluginRowItem(
                config = cfg,
                trust = pluginRepository.getTrustRecord(id),
                auth = pluginRepository.getAuthState(id),
            )
        }
    }

    fun acquireLanPluginInstallLease() = lanSetupController.acquire(LanSetupMode.PLUGIN_URL_INSTALL)

    fun releaseLanLease(lease: dev.jdtech.jellyfin.setup.lan.LeaseHandle) {
        lanSetupController.release(lease, graceMs = 0L)
    }

    fun previewInstallUrl(url: String) {
        viewModelScope.launch {
            _isBusy.value = true
            lanPluginHandoffHandler.setReviewInProgress(true)
            pluginRepository.fetchInstallPreview(url, allowLanInstall = false)
                .onSuccess { preview -> _installPreview.value = preview }
                .onFailure { err ->
                    lanPluginHandoffHandler.setReviewInProgress(false)
                    _statusMessage.value = err.message ?: "Failed to fetch plugin manifest"
                }
            _isBusy.value = false
        }
    }

    fun dismissPreview() {
        _installPreview.value = null
        lanPluginHandoffHandler.setReviewInProgress(false)
    }

    fun confirmInstall(allowLanAccess: Boolean, consentUnsignedOrEval: Boolean) {
        val preview = _installPreview.value ?: return
        viewModelScope.launch {
            _isBusy.value = true
            pluginRepository.commitInstall(preview, allowLanAccess, consentUnsignedOrEval)
                .onSuccess { cfg ->
                    _installPreview.value = null
                    lanPluginHandoffHandler.setReviewInProgress(false)
                    _statusMessage.value = "Installed ${cfg.name ?: cfg.id}"
                    refresh()
                }
                .onFailure { err ->
                    _statusMessage.value = err.message ?: "Install failed"
                }
            _isBusy.value = false
        }
    }

    fun checkForUpdate(pluginId: String) {
        viewModelScope.launch {
            _isBusy.value = true
            pluginRepository.checkForUpdate(pluginId)
                .onSuccess { preview ->
                    if (preview != null) {
                        lanPluginHandoffHandler.setReviewInProgress(true)
                        _installPreview.value = preview
                    } else {
                        _statusMessage.value = "Already up to date"
                    }
                }
                .onFailure { err -> _statusMessage.value = err.message ?: "Update check failed" }
            _isBusy.value = false
        }
    }

    fun uninstall(pluginId: String) {
        pluginRepository.uninstallPlugin(pluginId)
        _statusMessage.value = "Plugin removed"
        refresh()
    }

    fun startPhoneAuthHandoff(item: TvPluginRowItem) {
        val cfg = item.config
        val pluginId = cfg.id ?: return
        val auth = cfg.authentication ?: return
        viewModelScope.launch {
            val req = AuthCaptureRequest(
                requestId = UUID.randomUUID().toString(),
                pluginId = pluginId,
                pluginName = cfg.name ?: pluginId,
                mode = InteractionMode.LOGIN,
                url = auth.loginUrl,
                completionUrl = auth.completionUrl,
                userAgent = auth.userAgent,
                cookiesToFind = auth.cookiesToFind,
                headersToFind = auth.headersToFind,
                domainHeadersToFind = auth.domainHeadersToFind,
                cookiesExclHttpOnly = auth.cookiesExclHttpOnly,
                allowUrls = cfg.allowUrls,
                allowLanAccess = item.trust?.allowLanAccess == true,
            )
            authHandoffServer.startSession(req, Build.MODEL ?: "SpatialFin TV")
                .onSuccess { (info, awaiter) ->
                    _authHandoffInfo.value = info
                    val result = awaiter()
                    _authHandoffInfo.value = null
                    result.onSuccess { bundle ->
                        pluginRepository.saveAuthBundle(pluginId, bundle)
                        _statusMessage.value = "Signed in to ${cfg.name ?: pluginId}"
                        refresh()
                    }.onFailure { err ->
                        _statusMessage.value = err.message ?: "Sign-in handoff cancelled"
                    }
                }
                .onFailure { err ->
                    _statusMessage.value = err.message ?: "Unable to start phone sign-in handoff"
                }
        }
    }

    fun cancelAuthHandoff() {
        authHandoffServer.cancelActiveSession()
        _authHandoffInfo.value = null
    }

    fun signOut(pluginId: String) {
        pluginRepository.clearPluginAuth(pluginId)
        _statusMessage.value = "Signed out"
        refresh()
    }
}

@HiltViewModel
class TvPluginBrowseViewModel @Inject constructor(
    private val contentRepository: PluginContentRepository,
    private val pluginRepository: PluginRepository,
) : ViewModel() {
    data class UiState(
        val title: String = "",
        val items: List<UniversalSpatialFinItem> = emptyList(),
        val isLoading: Boolean = false,
        val hasMore: Boolean = false,
        val pagerId: String? = null,
        val runtimeEpoch: Long = 0L,
        val error: String? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state = _state.asStateFlow()

    fun load(pluginId: String, rowId: String?) {
        val plugin = pluginRepository.getInstalledPlugins().find { it.id == pluginId }
        val row = rowId?.let { id ->
            plugin?.let { pluginRepository.getPluginHomeRows(it).find { r -> r.id == id } }
        }
        _state.update {
            it.copy(title = row?.name ?: plugin?.name ?: pluginId, isLoading = true, error = null)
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
                        )
                    }
                }
                .onFailure { err ->
                    _state.update { it.copy(isLoading = false, error = err.message ?: "Failed to load feed") }
                }
        }
    }

    fun loadMore(pluginId: String) {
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

@Composable
internal fun TvPluginManagementScreen(
    sections: List<HomeItem.Section>,
    onBackToHome: () -> Unit,
    onOpenItem: (SpatialFinItem) -> Unit,
    onOpenPluginBrowse: (String, String?) -> Unit,
    onPluginModalStateChanged: (hasModal: Boolean, dismissAction: () -> Unit) -> Unit = { _, _ -> },
    viewModel: TvPluginManagementViewModel = hiltViewModel(),
) {
    val plugins by viewModel.plugins.collectAsState()
    val installPreview by viewModel.installPreview.collectAsState()
    val authHandoffInfo by viewModel.authHandoffInfo.collectAsState()
    val lanState by viewModel.lanUiState.collectAsState()
    val statusMessage by viewModel.statusMessage.collectAsState()
    val isBusy by viewModel.isBusy.collectAsState()
    var showLanInstallDialog by remember { mutableStateOf(false) }

    LaunchedEffect(showLanInstallDialog, installPreview, authHandoffInfo) {
        val hasModal = showLanInstallDialog || installPreview != null || authHandoffInfo != null
        onPluginModalStateChanged(hasModal) {
            when {
                installPreview != null -> viewModel.dismissPreview()
                authHandoffInfo != null -> viewModel.cancelAuthHandoff()
                showLanInstallDialog -> showLanInstallDialog = false
            }
        }
    }

    DisposableEffect(showLanInstallDialog) {
        val lease = if (showLanInstallDialog) viewModel.acquireLanPluginInstallLease() else null
        onDispose {
            if (lease != null) viewModel.releaseLanLease(lease)
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { clip = false },
        verticalArrangement = Arrangement.spacedBy(20.dp),
        contentPadding = PaddingValues(top = 24.dp, bottom = 48.dp),
    ) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvHeroButton("Back home", Icons.Rounded.Home, false, onClick = onBackToHome)
                TvHeroButton(
                    label = "Install Plugin from Phone",
                    icon = Icons.Rounded.Add,
                    primary = true,
                    onClick = { showLanInstallDialog = true },
                )
            }
        }
        item {
            TvPageHeaderCard(
                title = "Sources & Third-Party Plugins",
                body = "Install Grayjay-compatible plugins from your phone over LAN, browse feeds, and complete sign-ins via encrypted phone handoff.",
            )
        }
        if (!statusMessage.isNullOrBlank()) {
            item {
                Text(
                    text = statusMessage.orEmpty(),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        if (plugins.isNotEmpty()) {
            item {
                Text(
                    text = "Installed Plugins",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            items(plugins, key = { it.config.id ?: it.config.name.orEmpty() }) { entry ->
                val pluginId = entry.config.id ?: return@items
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer { clip = false },
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TvHeroButton(
                        label = "${entry.config.name ?: pluginId} (v${entry.config.version})",
                        icon = Icons.Rounded.QrCode2,
                        primary = false,
                        onClick = { onOpenPluginBrowse(pluginId, null) },
                    )
                    if (entry.config.authentication != null) {
                        if (entry.auth.isLoggedIn) {
                            TvHeroButton(
                                label = "Sign Out",
                                icon = Icons.AutoMirrored.Rounded.Logout,
                                primary = false,
                                onClick = { viewModel.signOut(pluginId) },
                            )
                        } else {
                            TvHeroButton(
                                label = "Sign In (Phone)",
                                icon = Icons.AutoMirrored.Rounded.Login,
                                primary = false,
                                onClick = { viewModel.startPhoneAuthHandoff(entry) },
                            )
                        }
                    }
                    TvHeroButton(
                        label = "Update",
                        icon = Icons.Rounded.Refresh,
                        primary = false,
                        onClick = { viewModel.checkForUpdate(pluginId) },
                    )
                    TvHeroButton(
                        label = "Remove",
                        icon = Icons.Rounded.Delete,
                        primary = false,
                        onClick = { viewModel.uninstall(pluginId) },
                    )
                }
            }
        }
        if (sections.isEmpty() && plugins.isEmpty()) {
            item {
                TvPlaceholderScreen(
                    "No third-party plugins installed",
                    "Select \"Install Plugin from Phone\" to send a manifest URL from your phone or computer.",
                )
            }
        } else {
            items(sections, key = { it.id }) { section ->
                val firstItem = section.homeSection.items.firstOrNull() as? UniversalSpatialFinItem
                val pluginId = firstItem?.universalMediaItem?.pluginId
                val rowId = firstItem?.universalMediaItem?.homeRowId
                TvContentShelf(
                    title = section.homeSection.name.asString(),
                    items = section.homeSection.items,
                    onOpenItem = onOpenItem,
                    actionLabel = if (pluginId != null) "See all" else null,
                    onAction = if (pluginId != null) {
                        { onOpenPluginBrowse(pluginId, rowId) }
                    } else {
                        null
                    },
                )
            }
        }
    }

    if (showLanInstallDialog) {
        AlertDialog(
            onDismissRequest = { showLanInstallDialog = false },
            title = { Text("Install Plugin from Phone or Browser") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Open this address on a phone or computer on the same Wi-Fi network and enter the code:")
                    Text(
                        text = lanState.setupUrl ?: "Starting local setup listener…",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    lanState.formattedManualCode?.let { code ->
                        Text(
                            text = "Code: $code",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showLanInstallDialog = false }) { Text("Close") }
            },
        )
    }

    authHandoffInfo?.let { info ->
        AlertDialog(
            onDismissRequest = { viewModel.cancelAuthHandoff() },
            title = { Text("Sign In with SpatialFin Phone") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Scan this encrypted handoff code in SpatialFin on your phone to complete sign-in:")
                    Text(
                        text = "LAN Endpoint: ${info.lanIp}:${info.port}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = info.qrPayload,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.cancelAuthHandoff() }) { Text("Cancel") }
            },
        )
    }

    installPreview?.let { preview ->
        var allowLan by remember(preview.manifestUrl) { mutableStateOf(preview.existingTrust?.allowLanAccess ?: false) }
        var consented by remember(preview.manifestUrl) { mutableStateOf(false) }
        val needsConsent = !preview.signatureVerified ||
            preview.requiresSecurityDiffReconsent ||
            preview.isWildcardAllowUrls ||
            preview.config.allowEval

        AlertDialog(
            onDismissRequest = { if (!isBusy) viewModel.dismissPreview() },
            title = { Text(if (preview.isUpdate) "Review Plugin Update" else "Review Plugin Install") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "${preview.config.name ?: preview.config.id} v${preview.config.version}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text("Origin: ${preview.canonicalManifestOrigin}")
                    Text(
                        text = if (preview.signatureVerified) "Signature verified & pinned" else "Unsigned third-party plugin",
                        color = if (preview.signatureVerified) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    )
                    if (preview.config.allowUrls.isNotEmpty()) {
                        Text("Domains: ${preview.config.allowUrls.take(6).joinToString(", ")}")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = allowLan, onCheckedChange = { allowLan = it })
                        Text("Allow LAN access", modifier = Modifier.padding(start = 8.dp))
                    }
                    if (needsConsent) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = consented, onCheckedChange = { consented = it })
                            Text("I trust this plugin and accept its permissions", modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !isBusy && (!needsConsent || consented),
                    onClick = { viewModel.confirmInstall(allowLan, consented) },
                ) {
                    Text(if (isBusy) "Installing…" else "Install")
                }
            },
            dismissButton = {
                OutlinedButton(enabled = !isBusy, onClick = { viewModel.dismissPreview() }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
internal fun TvPluginBrowseScreen(
    pluginId: String,
    rowId: String?,
    onBack: () -> Unit,
    onOpenItem: (SpatialFinItem) -> Unit,
    viewModel: TvPluginBrowseViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()

    DisposableEffect(pluginId) {
        val unpin = viewModel.pinRuntime(pluginId)
        onDispose { unpin() }
    }

    LaunchedEffect(pluginId, rowId) {
        viewModel.load(pluginId, rowId)
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { clip = false },
        verticalArrangement = Arrangement.spacedBy(20.dp),
        contentPadding = PaddingValues(top = 24.dp, bottom = 48.dp),
    ) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvHeroButton("Back", Icons.AutoMirrored.Rounded.ArrowBack, false, onClick = onBack)
            }
        }
        item {
            TvPageHeaderCard(
                title = state.title.ifBlank { pluginId },
                body = "Browse items from this third-party plugin.",
            )
        }
        when {
            state.isLoading && state.items.isEmpty() -> {
                item {
                    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
            }
            state.error != null && state.items.isEmpty() -> {
                item {
                    TvPlaceholderScreen("Unable to load plugin feed", state.error.orEmpty())
                }
            }
            else -> {
                item {
                    TvContentShelf(
                        title = state.title.ifBlank { pluginId },
                        items = state.items,
                        onOpenItem = onOpenItem,
                    )
                }
                if (state.hasMore) {
                    item {
                        TvHeroButton(
                            label = "Load more",
                            icon = Icons.Rounded.Refresh,
                            primary = false,
                            onClick = { viewModel.loadMore(pluginId) },
                        )
                    }
                }
            }
        }
    }
}
