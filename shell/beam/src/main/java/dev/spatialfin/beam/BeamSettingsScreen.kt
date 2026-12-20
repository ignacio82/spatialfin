package dev.spatialfin.beam

import android.graphics.Color as AndroidColor
import android.widget.Toast

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import android.content.SharedPreferences
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.EntryPointAccessors
import dev.jdtech.jellyfin.core.llm.AICoreStatus
import dev.jdtech.jellyfin.core.llm.LlmManagerEntryPoint
import dev.jdtech.jellyfin.core.llm.LlmModelManager
import dev.jdtech.jellyfin.presentation.ai.BeamAiCoreManagementCard
import dev.jdtech.jellyfin.presentation.ai.BeamGemmaManagementCard
import dev.jdtech.jellyfin.settings.domain.HomeRowIds
import dev.jdtech.jellyfin.settings.domain.HomeRowPreferences
import dev.jdtech.jellyfin.settings.domain.llm.DownloadState
import dev.jdtech.jellyfin.settings.domain.llm.LlmDownloadManager
import dev.jdtech.jellyfin.settings.domain.llm.ModelState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.fragment.app.FragmentActivity
import androidx.compose.ui.res.stringResource
import dev.jdtech.jellyfin.settings.R as SettingsR
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.models.Preference
import dev.jdtech.jellyfin.settings.language.LanguageCatalog
import dev.jdtech.jellyfin.settings.language.LanguageOption
import dev.jdtech.jellyfin.settings.presentation.enums.QualityOption
import dev.jdtech.jellyfin.settings.presentation.models.IntSelectOption
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceCategory
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceInfo
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceIntInput
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceIntSelect
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceLongInput
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceSelect
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceStringInput
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceSwitch
import dev.spatialfin.unified.applock.AppLockManager
import dev.spatialfin.unified.applock.AppLockMode
import dev.spatialfin.unified.applock.PinSetupScreen
import dev.spatialfin.unified.deviceCapabilities
import kotlinx.coroutines.launch

/**
 * Categories exposed as drill-down cards on the Beam (and TV) settings hubs.
 * `keywords` is a space-separated search corpus used by the top-of-screen
 * filter box so typing "bitrate" or "spoiler" reveals the right card.
 */
internal data class BeamSettingsCategoryDef(
    val key: String,
    val title: String,
    val subtitle: String,
    val keywords: String,
)

internal val BEAM_SETTINGS_CATEGORIES = listOf(
    BeamSettingsCategoryDef(
        "device_setup",
        "Device setup",
        "Jellyfin servers, Companion app, Quick Connect, account",
        "jellyfin server servers user users switch companion connect device pair quick connect approve sign out account",
    ),
    BeamSettingsCategoryDef(
        "language",
        "Language",
        "Audio & subtitle preferences",
        "audio subtitle language anime non-anime smart spoken",
    ),
    BeamSettingsCategoryDef(
        "interface",
        "Interface",
        "Home sections and display",
        "home suggestions continue watching next up up next latest ratings extra info",
    ),
    BeamSettingsCategoryDef(
        "playback",
        "Playback",
        "Quality, seek, chapters, skip behavior",
        "quality bitrate seek chapter trickplay skip segment libass rendering",
    ),
    BeamSettingsCategoryDef(
        "external_glasses",
        "External display & glasses",
        "DisplayPort glasses, virtual scale, lip-sync & XREAL controls",
        "glasses external displayport xreal air rokid viture scale portrait mirroring lip sync tint brightness 3dof",
    ),
    BeamSettingsCategoryDef(
        "subtitles",
        "Subtitles",
        "Size, color, and background",
        "subtitle size color background text",
    ),
    BeamSettingsCategoryDef(
        "downloads",
        "Downloads",
        "Mobile data and roaming",
        "download mobile data roaming network",
    ),
    BeamSettingsCategoryDef(
        "plugins",
        "Sources",
        "Universal source plugins and extensions",
        "plugin universal source script extension",
    ),
    BeamSettingsCategoryDef(
        "security",
        "Security",
        "App lock, encryption, USB-C vault",
        "security lock pin biometric encrypt password usb thumb drive quantum storage",
    ),
    BeamSettingsCategoryDef(
        "seerr",
        "Jellyseerr",
        "Request integration",
        "seerr jellyseerr request overseerr",
    ),
    BeamSettingsCategoryDef(
        "voice",
        "Voice assistant",
        "Speech commands and replies",
        "voice speech verbosity spoiler gemini ai reply picker tts",
    ),
    BeamSettingsCategoryDef(
        "network",
        "Network",
        "Metadata keys & timeouts",
        "network tmdb omdb api key timeout request connect socket",
    ),
    BeamSettingsCategoryDef(
        "cache",
        "Cache",
        "Image cache and size",
        "cache image disk storage size",
    ),
    BeamSettingsCategoryDef(
        "cast",
        "Cast & Remote",
        "Receiver name, remote control & notifications",
        "cast fcast receiver chromecast name display advertise remote control notification lock screen users",
    ),
    BeamSettingsCategoryDef(
        "diagnostics",
        "Diagnostics",
        "Logs and telemetry",
        "diagnostic log telemetry upload debug",
    ),
)

private fun matchesSearch(category: BeamSettingsCategoryDef, query: String): Boolean {
    if (query.isBlank()) return true
    val q = query.trim().lowercase()
    return category.title.lowercase().contains(q) ||
        category.subtitle.lowercase().contains(q) ||
        category.keywords.lowercase().contains(q)
}

private data class BeamPrefChanges(
    val revision: Int = 0,
    val changedKeys: Set<String> = emptySet(),
    val reloadAll: Boolean = false,
) {
    fun matches(pref: Preference<*>): Boolean = reloadAll || pref.backendName in changedKeys
}

@Composable
fun BeamSettingsScreen(
    contentPadding: PaddingValues,
    appPreferences: AppPreferences,
    homeRowPreferences: HomeRowPreferences,
    isServerAuthenticated: Boolean,
    canRemoteControlOtherUsers: Boolean? = null,
    hasServers: Boolean = false,
    onOpenCompanion: () -> Unit,
    onConnectToServer: () -> Unit,
    onOpenUsers: () -> Unit = {},
    onLogout: () -> Unit,
    onOpenPlugins: () -> Unit,
) {
    var preferredAudioLanguage by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.preferredAudioLanguage).orEmpty())
    }
    var preferredSubtitleLanguage by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.preferredSubtitleLanguage).orEmpty())
    }
    var animeAudioLanguage by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.animeAudioLanguage).orEmpty())
    }
    var animeSubtitleLanguage by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.animeSubtitleLanguage).orEmpty())
    }
    var nonAnimeAudioLanguage by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.nonAnimeAudioLanguage).orEmpty())
    }
    var nonAnimeSubtitleDisabled by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.nonAnimeSubtitleDisabled))
    }
    var nonAnimeSubtitleLanguage by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.nonAnimeSubtitleLanguage).orEmpty())
    }
    var smartPreferOriginalAudio by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.smartPreferOriginalAudio))
    }
    var smartSpokenLanguages by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.smartSpokenLanguages).orEmpty())
    }
    var playerSeekBackInc by rememberSaveable {
        mutableLongStateOf(appPreferences.getValue(appPreferences.playerSeekBackInc) / 1000L)
    }
    var playerSeekForwardInc by rememberSaveable {
        mutableLongStateOf(appPreferences.getValue(appPreferences.playerSeekForwardInc) / 1000L)
    }
    var chapterMarkers by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.playerChapterMarkers))
    }
    var trickplay by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.playerTrickplay))
    }
    var playerMaxBitrate by rememberSaveable {
        mutableLongStateOf(appPreferences.getValue(appPreferences.playerMaxBitrate))
    }
    var skipButton by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButton))
    }
    var autoSkip by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkip))
    }
    var nextEpisodeThreshold by rememberSaveable {
        mutableLongStateOf(appPreferences.getValue(appPreferences.playerMediaSegmentsNextEpisodeThreshold) / 1000L)
    }
    var downloadOverMobileData by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.downloadOverMobileData))
    }
    var downloadWhenRoaming by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.downloadWhenRoaming))
    }
    var seerrEnabled by rememberSaveable { mutableStateOf(appPreferences.getValue(appPreferences.seerrEnabled)) }
    var seerrUrl by rememberSaveable { mutableStateOf(appPreferences.getValue(appPreferences.seerrUrl).orEmpty()) }
    var seerrApiKey by rememberSaveable { mutableStateOf(appPreferences.getValue(appPreferences.seerrApiKey).orEmpty()) }
    var libassUsage by rememberSaveable { mutableStateOf(appPreferences.getValue(appPreferences.libassSubtitleUsage)) }
    var subtitleSize by rememberSaveable {
        mutableLongStateOf(appPreferences.getValue(appPreferences.xrSubtitleSize).toLong())
    }
    var subtitleTextColor by rememberSaveable {
        mutableLongStateOf(appPreferences.getValue(appPreferences.subtitleTextColor).toLong())
    }
    var subtitleBackgroundColor by rememberSaveable {
        mutableLongStateOf(appPreferences.getValue(appPreferences.subtitleBackgroundColor).toLong())
    }
    var voiceEnabled by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.voiceControlEnabled))
    }
    var voiceVerbosity by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.voiceAssistantVerbosity))
    }
    var voiceSpoilerPolicy by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.voiceAssistantSpoilerPolicy))
    }
    var spokenRepliesEnabled by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.voiceAssistantSpokenReplies))
    }
    var voiceCloudApiKey by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.voiceAssistantCloudApiKey).orEmpty())
    }
    // Holds the TTS voice name that's currently stored. Shown in the summary
    // row; updated both when the user opens the picker and when they save it.
    var assistantVoice by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.voiceAssistantVoice).orEmpty())
    }
    var voicePickerVisible by rememberSaveable { mutableStateOf(false) }
    var loggingEnabled by rememberSaveable { mutableStateOf(appPreferences.getValue(appPreferences.loggingEnabled)) }
    val context = LocalContext.current
    val beamLlmEntryPoint = remember(context) {
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            LlmManagerEntryPoint::class.java,
        )
    }
    val llmDownloadManager = remember(beamLlmEntryPoint) { beamLlmEntryPoint.llmDownloadManager() }
    val llmModelManager = remember(beamLlmEntryPoint) { beamLlmEntryPoint.llmModelManager() }
    val llmDownloadScope = rememberCoroutineScope()
    val llmDownloadState by llmDownloadManager.downloadState.collectAsStateWithLifecycle()
    val llmModelState by llmDownloadManager.modelState.collectAsStateWithLifecycle()
    val aiCoreStatus by llmModelManager.aiCoreStatus.collectAsStateWithLifecycle()
    val appLockManager = remember(context) { AppLockManager.from(context) }
    var prefsRevision by remember { mutableIntStateOf(0) }
    val pendingChangedKeys = remember { LinkedHashSet<String>() }
    var pendingReloadAll by remember { mutableStateOf(false) }
    var prefChanges by remember { mutableStateOf(BeamPrefChanges()) }
    var appLockMode by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.appLockMode))
    }
    var contentEncryption by rememberSaveable {
        mutableStateOf(appPreferences.getValue(appPreferences.contentEncryptionEnabled))
    }
    var pinSetupVisible by rememberSaveable { mutableStateOf(false) }
    var approveQuickConnectVisible by rememberSaveable { mutableStateOf(false) }

    DisposableEffect(appPreferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            synchronized(pendingChangedKeys) {
                if (key == null) {
                    pendingReloadAll = true
                } else {
                    pendingChangedKeys.add(key)
                }
            }
            prefsRevision++
        }
        appPreferences.sharedPreferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose {
            appPreferences.sharedPreferences.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    LaunchedEffect(prefsRevision) {
        if (prefsRevision == 0) return@LaunchedEffect
        val (snapshotKeys, fullReload) = synchronized(pendingChangedKeys) {
            val keysCopy = pendingChangedKeys.toSet()
            pendingChangedKeys.clear()
            val all = pendingReloadAll
            pendingReloadAll = false
            keysCopy to all
        }
        val changes = BeamPrefChanges(revision = prefsRevision, changedKeys = snapshotKeys, reloadAll = fullReload)
        prefChanges = changes
        if (changes.matches(appPreferences.preferredAudioLanguage)) {
            val stored = appPreferences.getValue(appPreferences.preferredAudioLanguage).orEmpty()
            if (stored != preferredAudioLanguage.trim()) preferredAudioLanguage = stored
        }
        if (changes.matches(appPreferences.preferredSubtitleLanguage)) {
            val stored = appPreferences.getValue(appPreferences.preferredSubtitleLanguage).orEmpty()
            if (stored != preferredSubtitleLanguage.trim()) preferredSubtitleLanguage = stored
        }
        if (changes.matches(appPreferences.animeAudioLanguage)) {
            val stored = appPreferences.getValue(appPreferences.animeAudioLanguage).orEmpty()
            if (stored != animeAudioLanguage.trim()) animeAudioLanguage = stored
        }
        if (changes.matches(appPreferences.animeSubtitleLanguage)) {
            val stored = appPreferences.getValue(appPreferences.animeSubtitleLanguage).orEmpty()
            if (stored != animeSubtitleLanguage.trim()) animeSubtitleLanguage = stored
        }
        if (changes.matches(appPreferences.nonAnimeAudioLanguage)) {
            val stored = appPreferences.getValue(appPreferences.nonAnimeAudioLanguage).orEmpty()
            if (stored != nonAnimeAudioLanguage.trim()) nonAnimeAudioLanguage = stored
        }
        if (changes.matches(appPreferences.nonAnimeSubtitleDisabled)) {
            nonAnimeSubtitleDisabled = appPreferences.getValue(appPreferences.nonAnimeSubtitleDisabled)
        }
        if (changes.matches(appPreferences.nonAnimeSubtitleLanguage)) {
            val stored = appPreferences.getValue(appPreferences.nonAnimeSubtitleLanguage).orEmpty()
            if (stored != nonAnimeSubtitleLanguage.trim()) nonAnimeSubtitleLanguage = stored
        }
        if (changes.matches(appPreferences.smartPreferOriginalAudio)) {
            smartPreferOriginalAudio = appPreferences.getValue(appPreferences.smartPreferOriginalAudio)
        }
        if (changes.matches(appPreferences.smartSpokenLanguages)) {
            smartSpokenLanguages = appPreferences.getValue(appPreferences.smartSpokenLanguages).orEmpty()
        }
        if (changes.matches(appPreferences.playerSeekBackInc)) {
            playerSeekBackInc = appPreferences.getValue(appPreferences.playerSeekBackInc) / 1000L
        }
        if (changes.matches(appPreferences.playerSeekForwardInc)) {
            playerSeekForwardInc = appPreferences.getValue(appPreferences.playerSeekForwardInc) / 1000L
        }
        if (changes.matches(appPreferences.playerChapterMarkers)) {
            chapterMarkers = appPreferences.getValue(appPreferences.playerChapterMarkers)
        }
        if (changes.matches(appPreferences.playerTrickplay)) {
            trickplay = appPreferences.getValue(appPreferences.playerTrickplay)
        }
        if (changes.matches(appPreferences.playerMaxBitrate)) {
            playerMaxBitrate = appPreferences.getValue(appPreferences.playerMaxBitrate)
        }
        if (changes.matches(appPreferences.playerMediaSegmentsSkipButton)) {
            skipButton = appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButton)
        }
        if (changes.matches(appPreferences.playerMediaSegmentsAutoSkip)) {
            autoSkip = appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkip)
        }
        if (changes.matches(appPreferences.playerMediaSegmentsNextEpisodeThreshold)) {
            nextEpisodeThreshold = appPreferences.getValue(appPreferences.playerMediaSegmentsNextEpisodeThreshold) / 1000L
        }
        if (changes.matches(appPreferences.downloadOverMobileData)) {
            downloadOverMobileData = appPreferences.getValue(appPreferences.downloadOverMobileData)
        }
        if (changes.matches(appPreferences.downloadWhenRoaming)) {
            downloadWhenRoaming = appPreferences.getValue(appPreferences.downloadWhenRoaming)
        }
        if (changes.matches(appPreferences.seerrEnabled)) {
            seerrEnabled = appPreferences.getValue(appPreferences.seerrEnabled)
        }
        if (changes.matches(appPreferences.seerrUrl)) {
            val stored = appPreferences.getValue(appPreferences.seerrUrl).orEmpty()
            if (stored != seerrUrl.trim()) seerrUrl = stored
        }
        if (changes.matches(appPreferences.seerrApiKey)) {
            val stored = appPreferences.getValue(appPreferences.seerrApiKey).orEmpty()
            if (stored != seerrApiKey.trim()) seerrApiKey = stored
        }
        if (changes.matches(appPreferences.libassSubtitleUsage)) {
            libassUsage = appPreferences.getValue(appPreferences.libassSubtitleUsage)
        }
        if (changes.matches(appPreferences.xrSubtitleSize)) {
            subtitleSize = appPreferences.getValue(appPreferences.xrSubtitleSize).toLong()
        }
        if (changes.matches(appPreferences.subtitleTextColor)) {
            subtitleTextColor = appPreferences.getValue(appPreferences.subtitleTextColor).toLong()
        }
        if (changes.matches(appPreferences.subtitleBackgroundColor)) {
            subtitleBackgroundColor = appPreferences.getValue(appPreferences.subtitleBackgroundColor).toLong()
        }
        if (changes.matches(appPreferences.voiceControlEnabled)) {
            voiceEnabled = appPreferences.getValue(appPreferences.voiceControlEnabled)
        }
        if (changes.matches(appPreferences.voiceAssistantVerbosity)) {
            voiceVerbosity = appPreferences.getValue(appPreferences.voiceAssistantVerbosity)
        }
        if (changes.matches(appPreferences.voiceAssistantSpoilerPolicy)) {
            voiceSpoilerPolicy = appPreferences.getValue(appPreferences.voiceAssistantSpoilerPolicy)
        }
        if (changes.matches(appPreferences.voiceAssistantSpokenReplies)) {
            spokenRepliesEnabled = appPreferences.getValue(appPreferences.voiceAssistantSpokenReplies)
        }
        if (changes.matches(appPreferences.voiceAssistantCloudApiKey)) {
            val stored = appPreferences.getValue(appPreferences.voiceAssistantCloudApiKey).orEmpty()
            if (stored != voiceCloudApiKey.trim()) voiceCloudApiKey = stored
        }
        if (changes.matches(appPreferences.voiceAssistantVoice)) {
            assistantVoice = appPreferences.getValue(appPreferences.voiceAssistantVoice).orEmpty()
        }
        if (changes.matches(appPreferences.loggingEnabled)) {
            loggingEnabled = appPreferences.getValue(appPreferences.loggingEnabled)
        }
        if (changes.matches(appPreferences.appLockMode) || changes.matches(appPreferences.appLockEnabled)) {
            appLockMode = appLockManager.mode().backendKey
        }
        if (changes.matches(appPreferences.contentEncryptionEnabled)) {
            contentEncryption = appPreferences.getValue(appPreferences.contentEncryptionEnabled)
        }
    }

    val companionConnected =
        remember(prefsRevision, appPreferences) {
            appPreferences.getValue(appPreferences.companionUrl).isNotBlank() &&
                appPreferences.getValue(appPreferences.companionToken).isNotBlank()
        }

    var selectedCategory by rememberSaveable { mutableStateOf<String?>(null) }
    var searchQuery by rememberSaveable { mutableStateOf("") }

    // A category renders if (a) it's the selected drill-down, or (b) search is
    // active and the query hits this category's title/subtitle/keywords. The
    // hub (no selection, no search) shows the grid of cards instead.
    val isNativeGlassesDevice = remember(context) { context.deviceCapabilities().isNativeGlassesDevice }
    val visibleCategories = remember(isNativeGlassesDevice) {
        if (isNativeGlassesDevice) {
            BEAM_SETTINGS_CATEGORIES.filterNot { it.key == "external_glasses" }
        } else {
            BEAM_SETTINGS_CATEGORIES
        }
    }
    val showHubGrid = selectedCategory == null && searchQuery.isBlank()
    val matchingCategories = if (searchQuery.isBlank()) emptyList() else visibleCategories.filter { matchesSearch(it, searchQuery) }
    fun shouldShow(key: String): Boolean {
        if (key == "external_glasses" && isNativeGlassesDevice) return false
        if (searchQuery.isNotBlank()) return matchingCategories.any { it.key == key }
        return selectedCategory == key
    }

    BeamScaffoldBody(contentPadding = contentPadding) {
        item {
            BeamScreenHeader(
                title = "Settings",
                body = "Playback, subtitles, downloads, and more.",
            )
        }
        item {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = {
                    searchQuery = it
                    selectedCategory = null
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Search settings") },
                singleLine = true,
                placeholder = { Text("Try \"bitrate\" or \"subtitle\"") },
            )
        }
        if (selectedCategory != null) {
            item {
                TextButton(onClick = { selectedCategory = null }) {
                    Text("← Back to Settings")
                }
            }
        }
        if (showHubGrid) {
            items(visibleCategories.size) { index ->
                val cat = visibleCategories[index]
                BeamSettingsCategoryCard(
                    title = cat.title,
                    subtitle = cat.subtitle,
                    onClick = {
                        if (cat.key == "plugins") {
                            onOpenPlugins()
                        } else {
                            selectedCategory = cat.key
                        }
                    },
                )
            }
        } else if (searchQuery.isNotBlank() && matchingCategories.isEmpty()) {
            item {
                Text(
                    "No settings match \"$searchQuery\".",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (shouldShow("external_glasses")) {
            item {
                BeamExternalGlassesSettingsSection(
                    appPreferences = appPreferences,
                    prefsRevision = prefsRevision,
                )
            }
        }

        if (shouldShow("language")) {
            item {
                BeamSettingsSection(title = "Language") {
                    BeamPreferenceRow(
                        preference = PreferenceSelect(
                            nameStringResource = SettingsR.string.settings_preferred_audio_language,
                            backendPreference = appPreferences.preferredAudioLanguage,
                            options = SettingsR.array.languages,
                            optionValues = SettingsR.array.languages_values,
                            optionsIncludeNull = true,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSelect(
                            nameStringResource = SettingsR.string.settings_preferred_subtitle_language,
                            backendPreference = appPreferences.preferredSubtitleLanguage,
                            options = SettingsR.array.languages,
                            optionValues = SettingsR.array.languages_values,
                            optionsIncludeNull = true,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSelect(
                            nameStringResource = SettingsR.string.settings_anime_audio_language,
                            descriptionStringRes = SettingsR.string.settings_anime_audio_language_summary,
                            backendPreference = appPreferences.animeAudioLanguage,
                            options = SettingsR.array.languages,
                            optionValues = SettingsR.array.languages_values,
                            optionsIncludeNull = true,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSelect(
                            nameStringResource = SettingsR.string.settings_anime_subtitle_language,
                            descriptionStringRes = SettingsR.string.settings_anime_subtitle_language_summary,
                            backendPreference = appPreferences.animeSubtitleLanguage,
                            options = SettingsR.array.languages,
                            optionValues = SettingsR.array.languages_values,
                            optionsIncludeNull = true,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSelect(
                            nameStringResource = SettingsR.string.settings_non_anime_audio_language,
                            descriptionStringRes = SettingsR.string.settings_non_anime_audio_language_summary,
                            backendPreference = appPreferences.nonAnimeAudioLanguage,
                            options = SettingsR.array.languages,
                            optionValues = SettingsR.array.languages_values,
                            optionsIncludeNull = true,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.settings_non_anime_subtitle_disabled,
                            descriptionStringRes = SettingsR.string.settings_non_anime_subtitle_disabled_summary,
                            backendPreference = appPreferences.nonAnimeSubtitleDisabled,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSelect(
                            nameStringResource = SettingsR.string.settings_non_anime_subtitle_language,
                            descriptionStringRes = SettingsR.string.settings_non_anime_subtitle_language_summary,
                            backendPreference = appPreferences.nonAnimeSubtitleLanguage,
                            options = SettingsR.array.languages,
                            optionValues = SettingsR.array.languages_values,
                            optionsIncludeNull = true,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.smart_prefer_original_audio,
                            descriptionStringRes = SettingsR.string.smart_prefer_original_audio_summary,
                            backendPreference = appPreferences.smartPreferOriginalAudio,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamSmartSpokenLanguagesRow(appPreferences = appPreferences, prefChanges = prefChanges)
                }
            }
        }
        if (shouldShow("interface")) {
            item {
                val homeRowLayout by homeRowPreferences.layout.collectAsStateWithLifecycle()
                BeamSettingsSection(title = "Interface") {
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.home_suggestions,
                            backendPreference = appPreferences.homeSuggestions,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamSettingSwitchRow(
                        title = androidx.compose.ui.res.stringResource(SettingsR.string.home_up_next),
                        checked = homeRowLayout.isVisible(HomeRowIds.UP_NEXT),
                        onCheckedChange = { enabled ->
                            homeRowPreferences.setVisible(HomeRowIds.UP_NEXT, enabled)
                        },
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.home_latest,
                            backendPreference = appPreferences.homeLatest,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.extra_info,
                            descriptionStringRes = SettingsR.string.extra_info_summary,
                            backendPreference = appPreferences.displayExtraInfo,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.display_ratings,
                            descriptionStringRes = SettingsR.string.display_ratings_summary,
                            backendPreference = appPreferences.displayRatings,
                        ),
                        appPreferences = appPreferences,
                    )
                }
            }
        }
        if (shouldShow("playback")) {
            item {
                BeamSettingsSection(title = "Playback") {
                    BeamPreferenceRow(
                        preference = PreferenceSelect(
                            nameStringResource = SettingsR.string.libass_subtitle_usage,
                            descriptionStringRes = SettingsR.string.libass_subtitle_usage_summary,
                            backendPreference = appPreferences.libassSubtitleUsage,
                            options = SettingsR.array.libass_subtitle_usage_options,
                            optionValues = SettingsR.array.libass_subtitle_usage_values,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.pref_player_chapter_markers,
                            descriptionStringRes = SettingsR.string.pref_player_chapter_markers_summary,
                            backendPreference = appPreferences.playerChapterMarkers,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.pref_player_trickplay,
                            descriptionStringRes = SettingsR.string.pref_player_trickplay_summary,
                            backendPreference = appPreferences.playerTrickplay,
                        ),
                        appPreferences = appPreferences,
                    )
                    // Store milliseconds, show seconds — displayDivisor = 1000.
                    BeamPreferenceRow(
                        preference = PreferenceLongInput(
                            nameStringResource = SettingsR.string.seek_back_increment,
                            backendPreference = appPreferences.playerSeekBackInc,
                            displayDivisor = 1000L,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceLongInput(
                            nameStringResource = SettingsR.string.seek_forward_increment,
                            backendPreference = appPreferences.playerSeekForwardInc,
                            displayDivisor = 1000L,
                        ),
                        appPreferences = appPreferences,
                    )
                    // Declarative playback quality: full option labels for XR /
                    // main Settings dialogs, shortOptionsRes supplies Beam's
                    // compact button labels ("4K", "1080p") so the Row doesn't
                    // overflow. Backend is the same Long-backed pref the rest
                    // of the app reads from.
                    @Suppress("UNCHECKED_CAST")
                    BeamPreferenceRow(
                        preference = PreferenceSelect(
                            nameStringResource = SettingsR.string.player_max_bitrate,
                            descriptionStringRes = SettingsR.string.player_max_bitrate_summary,
                            backendPreference = appPreferences.playerMaxBitrate
                                as dev.jdtech.jellyfin.settings.domain.models.Preference<String?>,
                            options = SettingsR.array.player_max_bitrate_options,
                            optionValues = SettingsR.array.player_max_bitrate_values,
                            shortOptionsRes = SettingsR.array.player_max_bitrate_short_options,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.pref_player_media_segments_skip_button,
                            descriptionStringRes = SettingsR.string.pref_player_media_segments_skip_button_summary,
                            backendPreference = appPreferences.playerMediaSegmentsSkipButton,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.pref_player_media_segments_auto_skip,
                            descriptionStringRes = SettingsR.string.pref_player_media_segments_auto_skip_summary,
                            backendPreference = appPreferences.playerMediaSegmentsAutoSkip,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceLongInput(
                            nameStringResource = SettingsR.string.pref_player_media_segments_next_episode_threshold,
                            backendPreference = appPreferences.playerMediaSegmentsNextEpisodeThreshold,
                            displayDivisor = 1000L,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.pref_player_chapter_intro_detection,
                            descriptionStringRes = SettingsR.string.pref_player_chapter_intro_detection_summary,
                            backendPreference = appPreferences.playerChapterIntroDetection,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.pref_player_aniskip_enabled,
                            descriptionStringRes = SettingsR.string.pref_player_aniskip_enabled_summary,
                            backendPreference = appPreferences.playerAniSkipEnabled,
                        ),
                        appPreferences = appPreferences,
                    )
                }
            }
        }
        if (shouldShow("subtitles")) {
            item {
                dev.jdtech.jellyfin.presentation.settings.LocalSubtitlePreviewCard.current
                    ?.invoke(Modifier.fillMaxWidth())
            }
            item {
                BeamSettingsSection(title = "Subtitles") {
                    BeamPreferenceRow(
                        preference = PreferenceIntInput(
                            nameStringResource = SettingsR.string.xr_subtitle_size,
                            descriptionStringRes = SettingsR.string.xr_subtitle_size_summary,
                            backendPreference = appPreferences.xrSubtitleSize,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceIntSelect(
                            nameStringResource = SettingsR.string.subtitle_text_color,
                            backendPreference = appPreferences.subtitleTextColor,
                            options = listOf(
                                IntSelectOption(SettingsR.string.subtitle_color_white, AndroidColor.WHITE),
                                IntSelectOption(SettingsR.string.subtitle_color_yellow, AndroidColor.YELLOW),
                                IntSelectOption(SettingsR.string.subtitle_color_cyan, AndroidColor.CYAN),
                            ),
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceIntSelect(
                            nameStringResource = SettingsR.string.subtitle_background,
                            backendPreference = appPreferences.subtitleBackgroundColor,
                            options = listOf(
                                IntSelectOption(SettingsR.string.subtitle_bg_transparent, AndroidColor.TRANSPARENT),
                                IntSelectOption(SettingsR.string.subtitle_bg_black, AndroidColor.BLACK),
                                IntSelectOption(SettingsR.string.subtitle_bg_dim, 0x99000000.toInt()),
                            ),
                        ),
                        appPreferences = appPreferences,
                    )
                }
            }
        }
        if (shouldShow("downloads")) {
            item {
                BeamSettingsSection(title = "Downloads") {
                    // Phase B.2: declarative Preference objects rendered through
                    // BeamPreferenceRow. Backend values are shared with the main
                    // Settings tree — editing here flips the same SharedPreferences
                    // entry that XR Settings does.
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.download_mobile_data,
                            backendPreference = appPreferences.downloadOverMobileData,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.download_roaming,
                            backendPreference = appPreferences.downloadWhenRoaming,
                        ),
                        appPreferences = appPreferences,
                    )
                }
            }
        }
        if (shouldShow("security")) {
            item {
                BeamSettingsSection(title = "Security") {
                    Text(
                        "Lock the app behind biometrics or a PIN, and optionally encrypt downloaded media on disk.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // App lock mode uses the declarative select with autoPersist=false —
                    // biometric enrollment / PIN setup may be cancelled or fail, so
                    // onUpdate owns both the persistence and the rollback. Passing
                    // `value = appLockMode` keeps the renderer in sync with the
                    // authoritative state after async results settle.
                    BeamPreferenceRow(
                        preference = PreferenceSelect(
                            nameStringResource = SettingsR.string.settings_app_lock_mode_title,
                            descriptionStringRes = SettingsR.string.settings_app_lock_mode_summary,
                            backendPreference = appPreferences.appLockMode,
                            options = SettingsR.array.app_lock_mode,
                            optionValues = SettingsR.array.app_lock_mode_values,
                            autoPersist = false,
                            value = appLockMode,
                            onUpdate = { choice ->
                                when (AppLockMode.fromKey(choice)) {
                                    AppLockMode.Off -> {
                                        appLockManager.enrollmentScope.launch(kotlinx.coroutines.Dispatchers.Main) {
                                            appLockManager.disable()
                                            val actual = appLockManager.mode()
                                            appLockMode = actual.backendKey
                                            if (actual != AppLockMode.Off) {
                                                Toast.makeText(context, "Could not disable App Lock.", Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    }
                                    AppLockMode.Biometric -> {
                                        val activity = context as? FragmentActivity
                                        if (activity == null) {
                                            Toast.makeText(context, "Biometric not available on this screen.", Toast.LENGTH_SHORT).show()
                                            appLockMode = appLockManager.mode().backendKey
                                        } else {
                                            appLockManager.enrollmentScope.launch(kotlinx.coroutines.Dispatchers.Main) {
                                                val result = appLockManager.enroll(activity)
                                                appLockMode = appLockManager.mode().backendKey
                                                when (result) {
                                                    is AppLockManager.EnrollResult.Success -> Unit
                                                    is AppLockManager.EnrollResult.DeviceNotSecure -> {
                                                        Toast.makeText(context, "Set a device screen lock first.", Toast.LENGTH_LONG).show()
                                                    }
                                                    is AppLockManager.EnrollResult.Cancelled -> Unit
                                                    is AppLockManager.EnrollResult.Failed -> {
                                                        Toast.makeText(context, "Biometric setup failed: ${result.message}", Toast.LENGTH_LONG).show()
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    AppLockMode.Pin -> {
                                        if (appLockManager.mode() != AppLockMode.Pin || !appLockManager.isConfigured()) {
                                            pinSetupVisible = true
                                        } else {
                                            appLockMode = AppLockMode.Pin.backendKey
                                        }
                                    }
                                }
                            },
                        ),
                        appPreferences = appPreferences,
                    )
                    if (AppLockMode.fromKey(appLockMode) == AppLockMode.Pin && appLockManager.isConfigured()) {
                        BeamPreferenceRow(
                            preference = PreferenceCategory(
                                nameStringResource = SettingsR.string.settings_app_lock_pin_change_title,
                                descriptionStringRes = SettingsR.string.settings_app_lock_pin_change_summary,
                                onClick = { pinSetupVisible = true },
                            ),
                            appPreferences = appPreferences,
                        )
                    }
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.settings_content_encryption_title,
                            descriptionStringRes = SettingsR.string.settings_content_encryption_summary,
                            backendPreference = appPreferences.contentEncryptionEnabled,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.settings_usb_encrypted_storage_title,
                            descriptionStringRes = SettingsR.string.settings_usb_encrypted_storage_summary,
                            backendPreference = appPreferences.usbEncryptedStorageEnabled,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.settings_usb_auto_open_downloads_title,
                            descriptionStringRes = SettingsR.string.settings_usb_auto_open_downloads_summary,
                            backendPreference = appPreferences.usbAutoOpenDownloadsOnAttach,
                        ),
                        appPreferences = appPreferences,
                    )
                    dev.jdtech.jellyfin.presentation.settings.components.UsbEncryptedStorageSettingsCard()
                }
            }
        }
        if (shouldShow("seerr")) {
            item {
                BeamSettingsSection(title = "Jellyseerr") {
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.settings_seerr_enabled,
                            descriptionStringRes = SettingsR.string.settings_seerr_enabled_summary,
                            backendPreference = appPreferences.seerrEnabled,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceStringInput(
                            nameStringResource = SettingsR.string.settings_seerr_url,
                            descriptionStringRes = SettingsR.string.settings_seerr_url_summary,
                            placeholderRes = SettingsR.string.seerr_url_placeholder,
                            backendPreference = appPreferences.seerrUrl,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceStringInput(
                            nameStringResource = SettingsR.string.settings_seerr_api_key,
                            descriptionStringRes = SettingsR.string.settings_seerr_api_key_summary,
                            placeholderRes = SettingsR.string.seerr_api_key_placeholder,
                            secret = true,
                            backendPreference = appPreferences.seerrApiKey,
                        ),
                        appPreferences = appPreferences,
                    )
                }
            }
        }
        if (shouldShow("network")) {
            item {
                BeamSettingsSection(title = "Network") {
                    // TMDB/OMDB keys and HTTP timeouts were previously only
                    // exposed in the XR tree. Power users who pair a phone
                    // as the primary device also need to configure metadata
                    // sources, so surfacing them here keeps the two surfaces
                    // in parity.
                    BeamPreferenceRow(
                        preference = PreferenceStringInput(
                            nameStringResource = SettingsR.string.settings_tmdb_api_key,
                            descriptionStringRes = SettingsR.string.settings_tmdb_api_key_summary,
                            secret = true,
                            backendPreference = appPreferences.tmdbApiKey,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceStringInput(
                            nameStringResource = SettingsR.string.settings_omdb_api_key,
                            descriptionStringRes = SettingsR.string.settings_omdb_api_key_summary,
                            secret = true,
                            backendPreference = appPreferences.omdbApiKey,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.settings_tmdb_auto_match,
                            descriptionStringRes = SettingsR.string.settings_tmdb_auto_match_summary,
                            backendPreference = appPreferences.tmdbAutoMatch,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceLongInput(
                            nameStringResource = SettingsR.string.settings_request_timeout,
                            backendPreference = appPreferences.requestTimeout,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceLongInput(
                            nameStringResource = SettingsR.string.settings_connect_timeout,
                            backendPreference = appPreferences.connectTimeout,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceLongInput(
                            nameStringResource = SettingsR.string.settings_socket_timeout,
                            backendPreference = appPreferences.socketTimeout,
                        ),
                        appPreferences = appPreferences,
                    )
                }
            }
        }
        if (shouldShow("cache")) {
            item {
                BeamSettingsSection(title = "Cache") {
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.settings_use_cache_title,
                            descriptionStringRes = SettingsR.string.settings_use_cache_summary,
                            backendPreference = appPreferences.imageCache,
                        ),
                        appPreferences = appPreferences,
                    )
                    val defaultCacheMb =
                        remember(context) { context.deviceCapabilities().defaultImageCacheSizeMb }
                    BeamPreferenceRow(
                        preference = PreferenceIntInput(
                            nameStringResource = SettingsR.string.settings_cache_size,
                            descriptionStringRes = SettingsR.string.settings_cache_size_message,
                            dependencies = listOf(appPreferences.imageCache),
                            backendPreference = appPreferences.imageCacheSize,
                            value = appPreferences.effectiveImageCacheSizeMb(defaultCacheMb),
                        ),
                        appPreferences = appPreferences,
                    )
                }
            }
        }
        if (shouldShow("voice")) {
            item {
                BeamSettingsSection(title = "Voice Assistant") {
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.voice_control_enabled_short,
                            descriptionStringRes = SettingsR.string.voice_control_enabled_short_summary,
                            backendPreference = appPreferences.voiceControlEnabled,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.voice_assistant_spoken_replies,
                            descriptionStringRes = SettingsR.string.voice_assistant_spoken_replies_summary,
                            backendPreference = appPreferences.voiceAssistantSpokenReplies,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamVoicePickerRow(
                        currentVoice = assistantVoice,
                        onClick = { voicePickerVisible = true },
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSelect(
                            nameStringResource = SettingsR.string.voice_assistant_verbosity,
                            descriptionStringRes = SettingsR.string.voice_assistant_verbosity_summary,
                            backendPreference = appPreferences.voiceAssistantVerbosity,
                            options = SettingsR.array.voice_assistant_verbosity_options,
                            optionValues = SettingsR.array.voice_assistant_verbosity_values,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceSelect(
                            nameStringResource = SettingsR.string.voice_assistant_spoiler_policy,
                            descriptionStringRes = SettingsR.string.voice_assistant_spoiler_policy_summary,
                            backendPreference = appPreferences.voiceAssistantSpoilerPolicy,
                            options = SettingsR.array.voice_assistant_spoiler_policy_options,
                            optionValues = SettingsR.array.voice_assistant_spoiler_policy_values,
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceStringInput(
                            nameStringResource = SettingsR.string.voice_assistant_cloud_api_key,
                            descriptionStringRes = SettingsR.string.voice_assistant_cloud_api_key_summary,
                            placeholderRes = SettingsR.string.voice_assistant_cloud_api_key_placeholder,
                            secret = true,
                            backendPreference = appPreferences.voiceAssistantCloudApiKey,
                        ),
                        appPreferences = appPreferences,
                    )
                    // On-device AI. Two backends are supported:
                    //  - AICore (Google's system Gemini Nano) — fast path on
                    //    Pixel 10 Pro and other devices with AICore.
                    //  - LiteRT-LM (our bundled Gemma 4 E2B .litertlm) — the
                    //    universal fallback; NPU attempt is skipped because
                    //    the litert-community Gemma 4 archive ships only
                    //    GPU/CPU subgraphs, so we go straight to GPU.
                    // AICore shows only on supported hardware so older devices
                    // aren't presented with a disabled row.
                    BeamAiCoreManagementCard(
                        status = aiCoreStatus,
                        onDownload = { llmModelManager.downloadAiCoreFeature() },
                        onReprobe = { llmDownloadScope.launch { llmModelManager.reprobeAiCore() } },
                    )
                    BeamGemmaManagementCard(
                        downloadManager = llmDownloadManager,
                        downloadScope = llmDownloadScope,
                        downloadState = llmDownloadState,
                        modelState = llmModelState,
                        appPreferences = appPreferences,
                    )
                }
            }
        }
        if (shouldShow("device_setup")) {
            item {
                BeamSettingsSection(title = stringResource(SettingsR.string.settings_device_setup_title)) {
                    BeamPreferenceRow(
                        preference = PreferenceCategory(
                            nameStringResource = if (hasServers) {
                                SettingsR.string.settings_category_servers
                            } else {
                                SettingsR.string.settings_connect_to_jellyfin_server
                            },
                            onClick = { onConnectToServer() },
                        ),
                        appPreferences = appPreferences,
                    )
                    if (isServerAuthenticated) {
                        BeamPreferenceRow(
                            preference = PreferenceCategory(
                                nameStringResource = SettingsR.string.users,
                                onClick = { onOpenUsers() },
                            ),
                            appPreferences = appPreferences,
                        )
                    }
                    BeamPreferenceRow(
                        preference = PreferenceCategory(
                            nameStringResource = SettingsR.string.welcome_companion_title,
                            descriptionStringRes = if (companionConnected) SettingsR.string.companion_connection_saved
                                else SettingsR.string.companion_not_paired,
                            onClick = { onOpenCompanion() },
                        ),
                        appPreferences = appPreferences,
                    )
                    BeamPreferenceRow(
                        preference = PreferenceCategory(
                            nameStringResource = SettingsR.string.settings_approve_qc_title,
                            descriptionStringRes = if (!isServerAuthenticated) {
                                SettingsR.string.settings_approve_qc_disabled_hint
                            } else {
                                null
                            },
                            enabled = isServerAuthenticated,
                            onClick = {
                                if (isServerAuthenticated) {
                                    approveQuickConnectVisible = true
                                }
                            },
                        ),
                        appPreferences = appPreferences,
                    )
                    if (isServerAuthenticated) {
                        BeamPreferenceRow(
                            preference = PreferenceCategory(
                                nameStringResource = SettingsR.string.settings_sign_out,
                                onClick = { onLogout() },
                            ),
                            appPreferences = appPreferences,
                        )
                    }
                }
            }
        }
        if (shouldShow("cast")) {
            item {
                BeamCastSettingsSection(
                    appPreferences = appPreferences,
                    prefChanges = prefChanges,
                    isServerAuthenticated = isServerAuthenticated,
                    canRemoteControlOtherUsers = canRemoteControlOtherUsers,
                )
            }
        }
        if (shouldShow("diagnostics")) {
            item {
                BeamSettingsSection(title = "Diagnostics") {
                    BeamPreferenceRow(
                        preference = PreferenceSwitch(
                            nameStringResource = SettingsR.string.logging_enabled,
                            descriptionStringRes = SettingsR.string.logging_enabled_summary,
                            backendPreference = appPreferences.loggingEnabled,
                        ),
                        appPreferences = appPreferences,
                    )
                    // Dynamic `enabled` is recomputed on each recomposition —
                    // the PreferenceCategory object is rebuilt cheaply and
                    // BeamRenderCategoryAction gates on `preference.enabled`.
                    BeamPreferenceRow(
                        preference = PreferenceCategory(
                            nameStringResource = SettingsR.string.diagnostics_upload_logs_now,
                            descriptionStringRes = SettingsR.string.diagnostics_upload_logs_now_summary,
                            enabled = loggingEnabled && companionConnected,
                            onClick = { dev.jdtech.jellyfin.core.util.CompanionLogUploader.flushAsync() },
                        ),
                        appPreferences = appPreferences,
                    )
                }
            }
        }
    }

    if (voicePickerVisible) {
        // Reuses the XR VoicePickerDialog — it wraps BaseDialog (a plain
        // Surface) so it's safe to host in a regular phone Dialog here. We
        // stretch to ~95% width because the dialog's internal min-width
        // (520dp) is larger than many phone widths otherwise.
        Dialog(
            onDismissRequest = { voicePickerVisible = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(0.95f),
                color = MaterialTheme.colorScheme.surface,
            ) {
                dev.jdtech.jellyfin.presentation.settings.LocalVoicePickerDialog.current?.invoke(
                    assistantVoice.ifBlank { null },
                    { selected ->
                        val normalized = selected?.trim()?.takeIf { it.isNotEmpty() }
                        appPreferences.setValue(
                            appPreferences.voiceAssistantVoice,
                            normalized,
                        )
                        assistantVoice = normalized.orEmpty()
                        voicePickerVisible = false
                    },
                    { voicePickerVisible = false },
                )
            }
        }
    }

    if (pinSetupVisible) {
        val cancelPinSetup: () -> Unit = {
            pinSetupVisible = false
            appLockManager.enrollmentScope.launch(kotlinx.coroutines.Dispatchers.Main) {
                if (appLockManager.mode() == AppLockMode.Pin && !appLockManager.isConfigured()) {
                    appLockManager.disable()
                }
                appLockMode = appLockManager.mode().backendKey
            }
        }
        Dialog(
            onDismissRequest = cancelPinSetup,
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(0.95f),
                color = MaterialTheme.colorScheme.surface,
            ) {
                PinSetupScreen(
                    onConfirmed = { newPin ->
                        appLockManager.enrollmentScope.launch(kotlinx.coroutines.Dispatchers.Main) {
                            val ok = appLockManager.setPin(newPin)
                            pinSetupVisible = false
                            appLockMode = appLockManager.mode().backendKey
                            if (ok) {
                                Toast.makeText(context, "PIN saved.", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, "Couldn't save PIN.", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onCancel = cancelPinSetup,
                )
            }
        }
    }

    if (approveQuickConnectVisible) {
        BeamApproveQuickConnectSheet(
            isServerAuthenticated = isServerAuthenticated,
            onDismiss = { approveQuickConnectVisible = false },
        )
    }
}

/**
 * Voice picker row for Beam — shows the currently chosen TTS voice (or
 * "System default" when unset) and opens the full [VoicePickerDialog] on
 * click. Kept separate from the declarative [BeamPreferenceRow] pipeline
 * because the dialog needs to be hosted by the caller (state must outlive
 * the click to drive a `Dialog`), so this row owns only the summary.
 */
@Composable
private fun BeamVoicePickerRow(
    currentVoice: String,
    onClick: () -> Unit,
) {
    val summary = if (currentVoice.isBlank() || currentVoice in legacyVoiceValues) {
        stringResource(SettingsR.string.voice_assistant_voice_system_default)
    } else {
        currentVoice
    }
    Column(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            stringResource(SettingsR.string.voice_assistant_voice),
            style = MaterialTheme.typography.bodyLarge,
        )
        Text(
            summary,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// Legacy values from an earlier voice-selection model ("male" / "female" /
// "system") — no longer real TTS voice names, so we fall back to "System
// default" if the stored value is one of these.
private val legacyVoiceValues = setOf("male", "female", "system")

@Composable
private fun BeamCastSettingsSection(
    appPreferences: AppPreferences,
    prefChanges: BeamPrefChanges,
    isServerAuthenticated: Boolean,
    canRemoteControlOtherUsers: Boolean?,
) {
    val context = LocalContext.current
    val fcastController = dev.jdtech.jellyfin.presentation.shell.LocalFCastReceiverController.current
    val remoteOtherUsersEnabled by appPreferences
        .observe(appPreferences.remoteControlOtherUsers)
        .collectAsStateWithLifecycle(initialValue = appPreferences.getValue(appPreferences.remoteControlOtherUsers))
    val remoteNotificationEnabled by appPreferences
        .observe(appPreferences.remoteControlNotificationEnabled)
        .collectAsStateWithLifecycle(initialValue = appPreferences.getValue(appPreferences.remoteControlNotificationEnabled))
    var enabled by rememberSaveable {
        mutableStateOf(fcastController?.isReceiverEnabled(appPreferences) ?: true)
    }
    // Initialise from the resolved name (which falls back to Build.MODEL when the pref is
    // unset) so the field is never blank — first-edit overwrites the default cleanly.
    var name by rememberSaveable {
        mutableStateOf(fcastController?.resolveDisplayName(appPreferences).orEmpty())
    }
    var dirty by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(prefChanges.revision) {
        if (prefChanges.revision == 0) return@LaunchedEffect
        if (prefChanges.matches(appPreferences.fcastReceiverEnabled)) {
            enabled = fcastController?.isReceiverEnabled(appPreferences) ?: true
        }
        if (prefChanges.matches(appPreferences.fcastReceiverDisplayName)) {
            val stored = fcastController?.resolveDisplayName(appPreferences).orEmpty()
            if (stored != name.trim()) name = stored
        }
    }

    BeamSettingsSection(title = "Cast") {
        Row(
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "Receive casts on this device",
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    "When on, this device shows up in other SpatialFin senders' cast pickers.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            androidx.compose.material3.Switch(
                checked = enabled,
                onCheckedChange = {
                    enabled = it
                    appPreferences.setValue(appPreferences.fcastReceiverEnabled, it)
                    dirty = true
                },
            )
        }

        OutlinedTextField(
            value = name,
            onValueChange = {
                name = it
                appPreferences.setValue(appPreferences.fcastReceiverDisplayName, it)
                dirty = true
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Receiver name") },
            placeholder = { Text("e.g. Living Room TV") },
            supportingText = { Text("This is what other devices see when they scan.") },
        )

        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            Button(
                onClick = {
                    fcastController?.applyReceiverConfig(context, appPreferences)
                    dirty = false
                },
                enabled = dirty,
            ) { Text("Apply") }
            if (dirty) {
                Text(
                    "Press Apply to re-advertise.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        androidx.compose.material3.HorizontalDivider(
            modifier = Modifier.padding(vertical = 8.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        )
        Text(
            text = androidx.compose.ui.res.stringResource(
                dev.jdtech.jellyfin.settings.R.string.settings_remote_control_title,
            ),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
        )
        val otherUsersTogglePermitted = isServerAuthenticated && canRemoteControlOtherUsers == true
        val otherUsersSummaryRes = when {
            !isServerAuthenticated || canRemoteControlOtherUsers == null ->
                dev.jdtech.jellyfin.settings.R.string.settings_remote_control_other_users_offline
            canRemoteControlOtherUsers ->
                dev.jdtech.jellyfin.settings.R.string.settings_remote_control_other_users_summary
            else ->
                dev.jdtech.jellyfin.settings.R.string.settings_remote_control_other_users_denied
        }
        Row(
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = androidx.compose.ui.res.stringResource(
                        dev.jdtech.jellyfin.settings.R.string.settings_remote_control_other_users_title,
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    text = androidx.compose.ui.res.stringResource(otherUsersSummaryRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            androidx.compose.material3.Switch(
                checked = remoteOtherUsersEnabled && otherUsersTogglePermitted,
                enabled = otherUsersTogglePermitted,
                onCheckedChange = {
                    appPreferences.setValue(appPreferences.remoteControlOtherUsers, it)
                },
            )
        }
        Row(
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = androidx.compose.ui.res.stringResource(
                        dev.jdtech.jellyfin.settings.R.string.settings_remote_control_notification_title,
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    text = androidx.compose.ui.res.stringResource(
                        dev.jdtech.jellyfin.settings.R.string.settings_remote_control_notification_summary,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            androidx.compose.material3.Switch(
                checked = remoteNotificationEnabled,
                onCheckedChange = {
                    appPreferences.setValue(appPreferences.remoteControlNotificationEnabled, it)
                },
            )
        }
    }
}

@Composable
private fun BeamSettingsCategoryCard(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BeamSmartSpokenLanguagesRow(
    appPreferences: AppPreferences,
    prefChanges: BeamPrefChanges,
) {
    val context = LocalContext.current
    val allLanguages = remember { LanguageCatalog.all(context) }
    var showDialog by rememberSaveable { mutableStateOf(false) }
    var selectedCodes by rememberSaveable {
        mutableStateOf(
            (appPreferences.getValue(appPreferences.smartSpokenLanguages) ?: "")
                .split(",")
                .mapNotNull { it.trim().takeIf(String::isNotEmpty) }
        )
    }
    LaunchedEffect(prefChanges.revision) {
        if (prefChanges.revision != 0 && prefChanges.matches(appPreferences.smartSpokenLanguages)) {
            selectedCodes =
                (appPreferences.getValue(appPreferences.smartSpokenLanguages) ?: "")
                    .split(",")
                    .mapNotNull { it.trim().takeIf(String::isNotEmpty) }
        }
    }
    val displayNames = selectedCodes.mapNotNull { code ->
        allLanguages.firstOrNull { it.code.equals(code, ignoreCase = true) }?.displayName
    }
    val label = if (displayNames.isEmpty()) "(none)" else displayNames.joinToString(", ")

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "${stringResource(SettingsR.string.smart_spoken_languages)} · $label",
            style = MaterialTheme.typography.bodyLarge,
        )
        Text(
            stringResource(SettingsR.string.smart_spoken_languages_summary),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = { showDialog = true }) { Text("Edit") }
    }

    if (showDialog) {
        BeamSmartSpokenLanguagesDialog(
            allLanguages = allLanguages,
            initialSelection = selectedCodes,
            onDismiss = { showDialog = false },
            onSave = { newCodes ->
                selectedCodes = newCodes
                appPreferences.setValue(
                    appPreferences.smartSpokenLanguages,
                    newCodes.joinToString(",").ifBlank { null },
                )
                showDialog = false
            },
        )
    }
}

@Composable
private fun BeamSmartSpokenLanguagesDialog(
    allLanguages: List<LanguageOption>,
    initialSelection: List<String>,
    onDismiss: () -> Unit,
    onSave: (List<String>) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var selection by rememberSaveable { mutableStateOf(initialSelection) }
    val filtered = remember(query, allLanguages) {
        if (query.isBlank()) {
            allLanguages
        } else {
            val needle = query.trim().lowercase()
            allLanguages.filter { lang ->
                lang.displayName.lowercase().contains(needle) ||
                    lang.code.lowercase().contains(needle) ||
                    lang.aliases.any { it.lowercase().contains(needle) }
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(SettingsR.string.smart_spoken_languages)) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search…") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                LazyColumn(modifier = Modifier.heightIn(max = 400.dp)) {
                    items(filtered, key = { it.code }) { lang ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selection = if (lang.code in selection) {
                                        selection - lang.code
                                    } else {
                                        selection + lang.code
                                    }
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = lang.code in selection,
                                onCheckedChange = { checked ->
                                    selection = if (checked) {
                                        selection + lang.code
                                    } else {
                                        selection - lang.code
                                    }
                                },
                            )
                            Text(lang.displayName)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(selection) }) { Text("OK") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
internal fun BeamSettingsSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
private fun BeamSettingSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BeamSettingChoiceRow(
    title: String,
    value: String,
    actions: List<String>,
    onAction: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("$title · $value", style = MaterialTheme.typography.bodyLarge)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            actions.forEach { action ->
                val selected = action.equals(value, ignoreCase = true)
                FilterChip(
                    selected = selected,
                    onClick = { onAction(action) },
                    label = {
                        Text(
                            text = action,
                            maxLines = 1,
                            softWrap = false,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = if (selected) {
                        {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                modifier = Modifier.size(FilterChipDefaults.IconSize),
                            )
                        }
                    } else {
                        null
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
                )
            }
        }
    }
}

@Composable
private fun BeamSettingTextField(
    title: String,
    value: String,
    label: String,
    secret: Boolean = false,
    onValueChange: (String) -> Unit,
) {
    var revealed by rememberSaveable(title) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        if (secret) {
            val secretState = rememberTextFieldState(initialText = value)
            LaunchedEffect(value) {
                if (secretState.text.toString() != value) {
                    secretState.setTextAndPlaceCursorAtEnd(value)
                }
            }
            LaunchedEffect(secretState) {
                snapshotFlow { secretState.text.toString() }.collect { current ->
                    if (current != value) onValueChange(current)
                }
            }
            OutlinedSecureTextField(
                state = secretState,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(label) },
                textObfuscationMode = if (revealed) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
                trailingIcon = {
                    TextButton(onClick = { revealed = !revealed }) {
                        Text(if (revealed) "Hide" else "Show")
                    }
                },
            )
        } else {
            OutlinedTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(label) },
                singleLine = true,
            )
        }
    }
}

@Composable
private fun BeamSettingNumberRow(
    title: String,
    value: Long,
    onValueChange: (Long) -> Unit,
) {
    BeamSettingTextField(
        title = title,
        value = value.toString(),
        label = "Numeric value",
        onValueChange = { raw -> onValueChange(raw.toLongOrNull() ?: 0L) },
    )
}

private fun beamColorName(color: Int): String =
    when (color) {
        AndroidColor.YELLOW -> "Yellow"
        AndroidColor.CYAN -> "Cyan"
        else -> "White"
    }

private fun beamColorFromName(name: String): Int =
    when (name) {
        "Yellow" -> AndroidColor.YELLOW
        "Cyan" -> AndroidColor.CYAN
        else -> AndroidColor.WHITE
    }

private fun beamBackgroundName(color: Int): String =
    when (color) {
        AndroidColor.BLACK -> "Black"
        0x99000000.toInt() -> "Dim"
        else -> "Transparent"
    }

private fun beamBackgroundFromName(name: String): Int =
    when (name) {
        "Black" -> AndroidColor.BLACK
        "Dim" -> 0x99000000.toInt()
        else -> AndroidColor.TRANSPARENT
    }
