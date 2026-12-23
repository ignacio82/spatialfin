package dev.jdtech.jellyfin.plugins.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.plugins.contract.AuthCaptureRequest
import dev.jdtech.jellyfin.plugins.contract.AuthHandoffQrData
import dev.jdtech.jellyfin.plugins.contract.AuthHandoffSpec
import dev.jdtech.jellyfin.plugins.contract.InteractionMode
import dev.jdtech.jellyfin.plugins.contract.PluginAuthHandoffClient
import dev.jdtech.jellyfin.plugins.contract.PluginAuthState
import dev.jdtech.jellyfin.plugins.contract.PluginConfig
import dev.jdtech.jellyfin.plugins.contract.PluginHomeRow
import dev.jdtech.jellyfin.plugins.contract.PluginInstallPreview
import dev.jdtech.jellyfin.plugins.contract.PluginInteractionBroker
import dev.jdtech.jellyfin.plugins.contract.PluginRepository
import dev.jdtech.jellyfin.plugins.contract.PluginSetting
import dev.jdtech.jellyfin.plugins.contract.PluginTrustRecord
import dev.jdtech.jellyfin.plugins.ui.handoff.PluginAuthHandoffConsentDialog
import dev.jdtech.jellyfin.plugins.ui.install.ParsedPluginUri
import dev.jdtech.jellyfin.plugins.ui.install.PluginInstallReviewDialog
import dev.jdtech.jellyfin.plugins.ui.install.PluginUriParser
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.HomeRowIds
import dev.jdtech.jellyfin.settings.domain.HomeRowPreferences
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber

data class PluginHomeRowUi(
    val pluginId: String,
    val row: PluginHomeRow,
    val enabled: Boolean,
    val canDelete: Boolean = false,
)

data class InstalledPluginEntryUi(
    val config: PluginConfig,
    val trust: PluginTrustRecord?,
    val authState: PluginAuthState,
    val settingsValues: Map<String, String>,
    val homeRows: List<PluginHomeRowUi>,
)

@HiltViewModel
class PluginSettingsViewModel @Inject constructor(
    private val repository: PluginRepository,
    private val interactionBroker: PluginInteractionBroker,
    private val authHandoffClient: PluginAuthHandoffClient,
    private val appPreferences: AppPreferences,
    private val homeRowPreferences: HomeRowPreferences,
) : ViewModel() {
    private val _plugins = MutableStateFlow<List<InstalledPluginEntryUi>>(emptyList())
    val plugins = _plugins.asStateFlow()

    private val _installPreview = MutableStateFlow<PluginInstallPreview?>(null)
    val installPreview = _installPreview.asStateFlow()

    private val _pendingAuthHandoff = MutableStateFlow<Pair<AuthHandoffQrData, AuthHandoffSpec>?>(null)
    val pendingAuthHandoff = _pendingAuthHandoff.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy = _isBusy.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage = _statusMessage.asStateFlow()

    init {
        viewModelScope.launch { homeRowPreferences.layout.collect { refresh() } }
        viewModelScope.launch { repository.settingsChanges.collect { refresh() } }
        refresh()
    }

    fun refresh() {
        val installed = repository.getInstalledPlugins()
        _plugins.value = installed.mapNotNull { cfg ->
            val id = cfg.id ?: return@mapNotNull null
            val rows = repository.getPluginHomeRows(cfg).map { row ->
                PluginHomeRowUi(
                    pluginId = id,
                    row = row,
                    enabled = repository.isPluginHomeRowEnabled(id, row.id, row.defaultEnabled),
                    canDelete = repository.isCustomHomeRow(row.id),
                )
            }
            InstalledPluginEntryUi(
                config = cfg,
                trust = repository.getTrustRecord(id),
                authState = repository.getAuthState(id),
                settingsValues = repository.getPluginSettings(id),
                homeRows = rows,
            )
        }
    }

    fun clearStatus() {
        _statusMessage.value = null
    }

    fun dismissPreview() {
        _installPreview.value = null
    }

    fun dismissAuthHandoff() {
        _pendingAuthHandoff.value = null
    }

    fun previewInstallFromRawUri(rawInput: String) {
        when (val parsed = PluginUriParser.parse(rawInput)) {
            is ParsedPluginUri.ManifestInstall -> previewInstallUrl(parsed.manifestUrl)
            is ParsedPluginUri.AuthHandoff -> startAuthHandoff(parsed.data)
            is ParsedPluginUri.Invalid -> {
                _statusMessage.value = parsed.reason
            }
        }
    }

    fun startAuthHandoff(qrData: AuthHandoffQrData) {
        viewModelScope.launch {
            _isBusy.value = true
            _statusMessage.value = null
            authHandoffClient.fetchSpec(qrData)
                .onSuccess { spec ->
                    _pendingAuthHandoff.value = qrData to spec
                }
                .onFailure { err ->
                    Timber.w(err, "fetchSpec failed for TV/XR auth handoff")
                    _statusMessage.value = err.message ?: "Could not connect to TV/XR device for sign-in"
                }
            _isBusy.value = false
        }
    }

    fun confirmAuthHandoff() {
        val (qrData, spec) = _pendingAuthHandoff.value ?: return
        _pendingAuthHandoff.value = null
        viewModelScope.launch {
            _isBusy.value = true
            val req = AuthCaptureRequest(
                requestId = UUID.randomUUID().toString(),
                pluginId = spec.pluginId,
                pluginName = spec.pluginName,
                mode = spec.mode,
                url = spec.url,
                completionUrl = spec.completionUrl,
                userAgent = spec.userAgent,
                cookiesToFind = spec.cookiesToFind,
                headersToFind = spec.headersToFind,
                domainHeadersToFind = spec.domainHeadersToFind,
                cookiesExclHttpOnly = spec.cookiesExclHttpOnly,
                allowUrls = spec.allowUrls,
                allowLanAccess = false,
            )
            interactionBroker.requestAuthCapture(req)
                .onSuccess { bundle ->
                    authHandoffClient.submitBundle(qrData, bundle)
                        .onSuccess {
                            _statusMessage.value = "Sign-in sent to ${spec.deviceName}"
                        }
                        .onFailure { err ->
                            _statusMessage.value = err.message ?: "Failed to deliver sign-in to ${spec.deviceName}"
                        }
                }
                .onFailure { err ->
                    _statusMessage.value = err.message ?: "Sign-in cancelled"
                }
            _isBusy.value = false
        }
    }

    fun previewInstallUrl(manifestUrl: String) {
        viewModelScope.launch {
            _isBusy.value = true
            _statusMessage.value = null
            repository.fetchInstallPreview(manifestUrl, allowLanInstall = false)
                .onSuccess { preview ->
                    _installPreview.value = preview
                }
                .onFailure { err ->
                    Timber.w(err, "fetchInstallPreview failed")
                    _statusMessage.value = err.message ?: "Failed to load plugin manifest"
                }
            _isBusy.value = false
        }
    }

    fun confirmInstall(allowLanAccess: Boolean, consentUnsignedOrEval: Boolean) {
        val preview = _installPreview.value ?: return
        viewModelScope.launch {
            _isBusy.value = true
            repository.commitInstall(
                preview = preview,
                allowLanAccess = allowLanAccess,
                consentUnsignedOrEval = consentUnsignedOrEval,
            ).onSuccess { cfg ->
                _installPreview.value = null
                _statusMessage.value = "Installed ${cfg.name ?: cfg.id}"
                refresh()
            }.onFailure { err ->
                _statusMessage.value = err.message ?: "Installation failed"
            }
            _isBusy.value = false
        }
    }

    fun checkForUpdate(pluginId: String) {
        viewModelScope.launch {
            _isBusy.value = true
            repository.checkForUpdate(pluginId)
                .onSuccess { preview ->
                    if (preview != null) {
                        _installPreview.value = preview
                    } else {
                        _statusMessage.value = "Plugin is already up to date"
                    }
                }
                .onFailure { err ->
                    _statusMessage.value = err.message ?: "Update check failed"
                }
            _isBusy.value = false
        }
    }

    fun setAllowLanAccess(pluginId: String, allow: Boolean) {
        repository.setAllowLanAccess(pluginId, allow)
        refresh()
    }

    fun updateSetting(pluginId: String, key: String, value: String) {
        repository.updatePluginSetting(pluginId, key, value)
        refresh()
    }

    fun toggleHomeRow(pluginId: String, rowId: String, enabled: Boolean) {
        repository.updatePluginHomeRowEnabled(pluginId, rowId, enabled)
        homeRowPreferences.setVisible(HomeRowIds.plugin(pluginId, rowId), enabled)
        refresh()
    }

    fun deleteCustomHomeRow(pluginId: String, rowId: String) {
        repository.deleteCustomPluginHomeRow(pluginId, rowId)
        refresh()
    }

    fun uninstall(pluginId: String) {
        repository.uninstallPlugin(pluginId)
        _statusMessage.value = "Plugin removed"
        refresh()
    }

    fun startSignIn(entry: InstalledPluginEntryUi) {
        val cfg = entry.config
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
                allowLanAccess = entry.trust?.allowLanAccess == true,
            )
            interactionBroker.requestAuthCapture(req)
                .onSuccess { bundle ->
                    repository.saveAuthBundle(pluginId, bundle)
                    _statusMessage.value = "Signed in to ${cfg.name ?: pluginId}"
                    refresh()
                }
                .onFailure { err ->
                    _statusMessage.value = err.message ?: "Sign-in cancelled"
                }
        }
    }

    fun signOut(pluginId: String) {
        repository.clearPluginAuth(pluginId)
        _statusMessage.value = "Signed out"
        refresh()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PluginSettingsScreen(
    onPluginClick: (String) -> Unit,
    onJellyfinClick: () -> Unit = {},
    onMusicAssistantClick: () -> Unit = {},
    musicAssistantSubtitle: String = "",
    onLocalClick: () -> Unit = {},
    onNetworkClick: () -> Unit = {},
    onScanQrCode: (() -> Unit)? = null,
    onOpenUrlRouter: (() -> Unit)? = null,
    initialInstallUrl: String? = null,
    onConsumeInitialInstallUrl: () -> Unit = {},
    viewModel: PluginSettingsViewModel = hiltViewModel(),
) {
    val plugins by viewModel.plugins.collectAsState()
    val preview by viewModel.installPreview.collectAsState()
    val pendingAuthHandoff by viewModel.pendingAuthHandoff.collectAsState()
    val isBusy by viewModel.isBusy.collectAsState()
    val statusMessage by viewModel.statusMessage.collectAsState()

    var showInstallUrlDialog by remember { mutableStateOf(false) }
    var installUrlInput by remember { mutableStateOf("") }
    var editingPlugin by remember { mutableStateOf<InstalledPluginEntryUi?>(null) }

    LaunchedEffect(initialInstallUrl) {
        if (!initialInstallUrl.isNullOrBlank()) {
            viewModel.previewInstallFromRawUri(initialInstallUrl)
            onConsumeInitialInstallUrl()
        }
    }

    Scaffold { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    text = "Media Sources",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
            }

            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column {
                        SourceNavigationRow(
                            title = "Jellyfin",
                            subtitle = "Manage Jellyfin servers & accounts",
                            icon = Icons.Rounded.Dns,
                            onClick = onJellyfinClick,
                        )
                        HorizontalDivider()
                        SourceNavigationRow(
                            title = "Music Assistant",
                            subtitle = musicAssistantSubtitle.ifBlank { "Configure Music Assistant" },
                            icon = Icons.Rounded.MusicNote,
                            onClick = onMusicAssistantClick,
                        )
                        HorizontalDivider()
                        SourceNavigationRow(
                            title = "Local Media",
                            subtitle = "On-device & USB videos",
                            icon = Icons.Rounded.Folder,
                            onClick = onLocalClick,
                        )
                        HorizontalDivider()
                        SourceNavigationRow(
                            title = "Network Shares",
                            subtitle = "SMB / NFS shares",
                            icon = Icons.Rounded.Lan,
                            onClick = onNetworkClick,
                        )
                    }
                }
            }

            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Third-Party Plugins",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(onClick = { showInstallUrlDialog = true }) {
                            Icon(Icons.Rounded.Add, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Install URL")
                        }
                        if (onScanQrCode != null) {
                            OutlinedButton(onClick = onScanQrCode) {
                                Icon(Icons.Rounded.QrCodeScanner, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Scan QR")
                            }
                        }
                        if (onOpenUrlRouter != null) {
                            OutlinedButton(onClick = onOpenUrlRouter) {
                                Icon(Icons.Rounded.Link, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Open URL")
                            }
                        }
                    }
                }
            }

            if (!statusMessage.isNullOrBlank()) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = statusMessage.orEmpty(),
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            TextButton(onClick = { viewModel.clearStatus() }) {
                                Text("Dismiss")
                            }
                        }
                    }
                }
            }

            if (plugins.isEmpty()) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "No third-party plugins installed",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = "SpatialFin ships with zero built-in plugins. Paste a Grayjay-compatible manifest URL or scan a QR code to add one.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            } else {
                items(plugins, key = { it.config.id ?: it.config.name.orEmpty() }) { entry ->
                    val pluginId = entry.config.id ?: return@items
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onPluginClick(pluginId) }
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = entry.config.name ?: pluginId,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = buildString {
                                            append("v${entry.config.version}")
                                            entry.config.author?.takeIf { it.isNotBlank() }?.let { append(" • $it") }
                                            if (entry.authState.isLoggedIn) append(" • Signed in")
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Row {
                                    if (entry.config.authentication != null) {
                                        if (entry.authState.isLoggedIn) {
                                            IconButton(onClick = { viewModel.signOut(pluginId) }) {
                                                Icon(Icons.AutoMirrored.Rounded.Logout, contentDescription = "Sign out")
                                            }
                                        } else {
                                            IconButton(onClick = { viewModel.startSignIn(entry) }) {
                                                Icon(Icons.AutoMirrored.Rounded.Login, contentDescription = "Sign in")
                                            }
                                        }
                                    }
                                    IconButton(onClick = { viewModel.checkForUpdate(pluginId) }) {
                                        Icon(Icons.Rounded.Refresh, contentDescription = "Check for update")
                                    }
                                    IconButton(onClick = { editingPlugin = entry }) {
                                        Icon(Icons.Rounded.Settings, contentDescription = "Plugin settings")
                                    }
                                    IconButton(onClick = { viewModel.uninstall(pluginId) }) {
                                        Icon(Icons.Rounded.Delete, contentDescription = "Remove plugin")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showInstallUrlDialog) {
        PluginModalDialog(
            onDismissRequest = { showInstallUrlDialog = false },
            title = { Text("Install Plugin from URL") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Enter an https:// manifest JSON URL or grayjay://plugin/ link.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = installUrlInput,
                        onValueChange = { installUrlInput = it },
                        label = { Text("Plugin Manifest URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = installUrlInput.isNotBlank() && !isBusy,
                    onClick = {
                        val url = installUrlInput.trim()
                        showInstallUrlDialog = false
                        installUrlInput = ""
                        viewModel.previewInstallFromRawUri(url)
                    },
                ) {
                    Text("Review")
                }
            },
            dismissButton = {
                TextButton(onClick = { showInstallUrlDialog = false }) { Text("Cancel") }
            },
        )
    }

    preview?.let { activePreview ->
        PluginInstallReviewDialog(
            preview = activePreview,
            isCommitting = isBusy,
            onDismiss = { viewModel.dismissPreview() },
            onConfirm = { allowLan, consent ->
                viewModel.confirmInstall(allowLanAccess = allowLan, consentUnsignedOrEval = consent)
            },
        )
    }

    pendingAuthHandoff?.let { (qrData, spec) ->
        PluginAuthHandoffConsentDialog(
            qrData = qrData,
            spec = spec,
            onConfirm = { viewModel.confirmAuthHandoff() },
            onDismiss = { viewModel.dismissAuthHandoff() },
        )
    }

    editingPlugin?.let { entry ->
        val pluginId = entry.config.id ?: return@let
        PluginConfigEditorDialog(
            entry = entry,
            onDismiss = { editingPlugin = null },
            onToggleLan = { allow -> viewModel.setAllowLanAccess(pluginId, allow) },
            onUpdateSetting = { key, value -> viewModel.updateSetting(pluginId, key, value) },
            onToggleRow = { rowId, enabled -> viewModel.toggleHomeRow(pluginId, rowId, enabled) },
        )
    }
}

@Composable
private fun SourceNavigationRow(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(icon, contentDescription = null)
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PluginConfigEditorDialog(
    entry: InstalledPluginEntryUi,
    onDismiss: () -> Unit,
    onToggleLan: (Boolean) -> Unit,
    onUpdateSetting: (String, String) -> Unit,
    onToggleRow: (String, Boolean) -> Unit,
) {
    var allowLan by remember(entry) { mutableStateOf(entry.trust?.allowLanAccess == true) }
    PluginModalDialog(
        onDismissRequest = onDismiss,
        title = { Text("${entry.config.name ?: entry.config.id} Settings") },
        text = {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Allow LAN access", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Permit requests to private RFC1918/LAN addresses",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = allowLan,
                            onCheckedChange = {
                                allowLan = it
                                onToggleLan(it)
                            },
                        )
                    }
                }
                items(entry.config.settings) { setting ->
                    val variable = setting.variable.orEmpty()
                    PluginSettingRow(
                        setting = setting,
                        currentValue = entry.settingsValues[variable] ?: setting.default.orEmpty(),
                        onValueChange = { v -> if (variable.isNotBlank()) onUpdateSetting(variable, v) },
                    )
                }
                if (entry.homeRows.isNotEmpty()) {
                    item {
                        Spacer(Modifier.height(4.dp))
                        Text("Home Screen Rows", style = MaterialTheme.typography.labelLarge)
                    }
                    items(entry.homeRows) { rowUi ->
                        var checked by remember(rowUi) { mutableStateOf(rowUi.enabled) }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(rowUi.row.name, modifier = Modifier.weight(1f))
                            Switch(
                                checked = checked,
                                onCheckedChange = {
                                    checked = it
                                    onToggleRow(rowUi.row.id, it)
                                },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        },
    )
}

@Composable
private fun PluginSettingRow(
    setting: PluginSetting,
    currentValue: String,
    onValueChange: (String) -> Unit,
) {
    val label = setting.name ?: setting.variable ?: "Setting"
    when (setting.type?.lowercase()) {
        "header" -> {
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
        "warning" -> {
            Text(
                text = setting.description ?: label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        "boolean" -> {
            var checked by remember(currentValue) { mutableStateOf(currentValue.equals("true", ignoreCase = true)) }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(label, style = MaterialTheme.typography.bodyMedium)
                    setting.description?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Switch(
                    checked = checked,
                    onCheckedChange = {
                        checked = it
                        onValueChange(it.toString())
                    },
                )
            }
        }
        "dropdown" -> {
            val optionsList: List<String> = when (val opts = setting.options) {
                is JsonArray -> opts.mapNotNull { it.jsonPrimitive.contentOrNull }
                is JsonObject -> opts.keys.toList()
                else -> emptyList()
            }
            var expanded by remember { mutableStateOf(false) }
            var selected by remember(currentValue) { mutableStateOf(currentValue) }
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(label, style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { expanded = true }) {
                    Text(selected.ifBlank { optionsList.firstOrNull() ?: "Select" })
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    optionsList.forEach { opt ->
                        DropdownMenuItem(
                            text = { Text(opt) },
                            onClick = {
                                selected = opt
                                expanded = false
                                onValueChange(opt)
                            },
                        )
                    }
                }
            }
        }
        else -> {
            var text by remember(currentValue) { mutableStateOf(currentValue) }
            OutlinedTextField(
                value = text,
                onValueChange = {
                    text = it
                    onValueChange(it)
                },
                label = { Text(label) },
                supportingText = setting.description?.let { desc -> { Text(desc) } },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
