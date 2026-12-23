package dev.jdtech.jellyfin.settings.presentation.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.jdtech.jellyfin.settings.R
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.HomeRowIds
import dev.jdtech.jellyfin.settings.domain.HomeRowPreferences
import dev.jdtech.jellyfin.settings.domain.llm.DownloadState
import dev.jdtech.jellyfin.settings.domain.llm.ModelState
import dev.jdtech.jellyfin.settings.domain.llm.LlmDownloadManager
import dev.jdtech.jellyfin.settings.domain.models.Preference
import dev.jdtech.jellyfin.settings.presentation.enums.DeviceType
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceAppLanguage
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceCategory
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceFloatInput
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceGroup
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceInfo
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceIntInput
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceLongInput
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceMultiSelect
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceSelect
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceSmartLanguage
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceSwitch
import dev.jdtech.jellyfin.settings.presentation.models.PreferenceVoicePicker
import dev.jdtech.jellyfin.settings.voice.VoiceTelemetryStore
import dev.jdtech.jellyfin.settings.language.LanguageCatalog
import dev.jdtech.jellyfin.settings.language.SmartLanguageSettings
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val appPreferences: AppPreferences,
    private val homeRowPreferences: HomeRowPreferences,
    @ApplicationContext private val context: Context,
    private val voiceTelemetryStore: VoiceTelemetryStore,
    private val downloadManager: LlmDownloadManager,
) :
    ViewModel() {
    private val _state = MutableStateFlow(SettingsState())
    val state = _state.asStateFlow()
    private var currentIndexes: IntArray = intArrayOf()
    private var currentDeviceType: DeviceType = DeviceType.XR
    private var lastIsServerAuthenticated: Boolean = false
    private var lastCanRemoteControlOtherUsers: Boolean? = null

    private val preferenceChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            refreshLoadedPreferences()
        }

    private val eventsChannel = Channel<SettingsEvent>(Channel.BUFFERED)
    val events = eventsChannel.receiveAsFlow()

    // Flat, category-per-card structure (one group per top-level entry,
    // with a single drill-in that shows that category's prefs as one section).
    // Mirrors Beam's hub layout so users hopping between form factors see
    // the same taxonomy. XR-only entries (XR Space, Device setup) are gated by
    // supportedDeviceTypes; voice/subtitles/interface are shared.
    private fun buildTopLevelPreferences(
        isServerAuthenticated: Boolean,
        canRemoteControlOtherUsers: Boolean?,
    ): List<PreferenceGroup> =
        listOfNotNull(
            PreferenceGroup(
                preferences =
                    listOf(
                        PreferenceCategory(
                            nameStringResource = R.string.settings_category_language,
                            iconDrawableId = R.drawable.ic_languages,
                            onClick = {
                                viewModelScope.launch {
                                    eventsChannel.send(
                                        SettingsEvent.NavigateToSettings(
                                            intArrayOf(it.nameStringResource)
                                        )
                                    )
                                }
                            },
                            nestedPreferenceGroups =
                                listOf(
                                    PreferenceGroup(
                                        preferences =
                                            listOf(
                                                PreferenceAppLanguage(
                                                    nameStringResource = R.string.app_language,
                                                    iconDrawableId = R.drawable.ic_languages,
                                                    enabled =
                                                        Build.VERSION.SDK_INT >=
                                                            Build.VERSION_CODES.TIRAMISU,
                                                ),
                                                PreferenceSmartLanguage(
                                                    nameStringResource =
                                                        R.string.settings_smart_audio_subtitles,
                                                    descriptionStringRes =
                                                        R.string.settings_smart_audio_subtitles_summary,
                                                    iconDrawableId = R.drawable.ic_languages,
                                                    summary = smartLanguageSummary(),
                                                    onClick = { showSmartLanguageDialog() },
                                                ),
                                            )
                                    ),
                                ),
                        )
                    )
            ),
            PreferenceGroup(
                preferences =
                    listOf(
                        PreferenceCategory(
                            nameStringResource = R.string.settings_category_interface,
                            iconDrawableId = R.drawable.ic_layout_dashboard,
                            onClick = {
                                viewModelScope.launch {
                                    eventsChannel.send(
                                        SettingsEvent.NavigateToSettings(
                                            intArrayOf(it.nameStringResource)
                                        )
                                    )
                                }
                            },
                            nestedPreferenceGroups =
                                listOf(
                                    PreferenceGroup(
                                        preferences =
                                            listOf(
                                                PreferenceSelect(
                                                    nameStringResource = R.string.theme,
                                                    supportedDeviceTypes = listOf(DeviceType.XR),
                                                    backendPreference = appPreferences.theme,
                                                    onUpdate = { value ->
                                                        viewModelScope.launch {
                                                            eventsChannel.send(
                                                                SettingsEvent.UpdateTheme(
                                                                    value ?: "system"
                                                                )
                                                            )
                                                        }
                                                    },
                                                    options = R.array.theme,
                                                    optionValues = R.array.theme_values,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.dynamic_colors,
                                                    descriptionStringRes =
                                                        R.string.dynamic_colors_summary,
                                                    enabled =
                                                        Build.VERSION.SDK_INT >=
                                                            Build.VERSION_CODES.S,
                                                    backendPreference = appPreferences.dynamicColors,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.home_suggestions,
                                                    backendPreference =
                                                        appPreferences.homeSuggestions,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.home_up_next,
                                                    backendPreference =
                                                        appPreferences.homeContinueWatching,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.home_latest,
                                                    backendPreference = appPreferences.homeLatest,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.extra_info,
                                                    descriptionStringRes =
                                                        R.string.extra_info_summary,
                                                    backendPreference =
                                                        appPreferences.displayExtraInfo,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.display_ratings,
                                                    descriptionStringRes =
                                                        R.string.display_ratings_summary,
                                                    backendPreference =
                                                        appPreferences.displayRatings,
                                                ),
                                            ),
                                    ),
                                ),
                        )
                    )
            ),
            // Playback is a single flat section — all playback prefs in one
            // scroll, no "Seeking" / "Media Segments" / "Trickplay" sub-headers.
            // Beam and TV already render this way; mirroring it here means a
            // user hitting Settings on any device sees the same taxonomy.
            PreferenceGroup(
                preferences =
                    listOf(
                        PreferenceCategory(
                            nameStringResource = R.string.settings_category_player,
                            iconDrawableId = R.drawable.ic_play,
                            onClick = {
                                viewModelScope.launch {
                                    eventsChannel.send(
                                        SettingsEvent.NavigateToSettings(
                                            intArrayOf(it.nameStringResource)
                                        )
                                    )
                                }
                            },
                            nestedPreferenceGroups =
                                listOf(
                                    PreferenceGroup(
                                        preferences =
                                            listOf(
                                                @Suppress("UNCHECKED_CAST")
                                                PreferenceSelect(
                                                    nameStringResource = R.string.player_max_bitrate,
                                                    descriptionStringRes = R.string.player_max_bitrate_summary,
                                                    backendPreference = appPreferences.playerMaxBitrate as Preference<String?>,
                                                    options = R.array.player_max_bitrate_options,
                                                    optionValues = R.array.player_max_bitrate_values,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.player_force_direct_play,
                                                    descriptionStringRes = R.string.player_force_direct_play_summary,
                                                    backendPreference = appPreferences.playerForceDirectPlay,
                                                ),
                                                PreferenceSelect(
                                                    nameStringResource = R.string.player_audio_passthrough,
                                                    descriptionStringRes = R.string.player_audio_passthrough_summary,
                                                    backendPreference = appPreferences.playerAudioPassthrough,
                                                    options = R.array.player_audio_passthrough_options,
                                                    optionValues = R.array.player_audio_passthrough_values,
                                                ),
                                                PreferenceLongInput(
                                                    nameStringResource =
                                                        R.string.seek_back_increment,
                                                    backendPreference =
                                                        appPreferences.playerSeekBackInc,
                                                    suffixRes = R.string.ms,
                                                ),
                                                PreferenceLongInput(
                                                    nameStringResource =
                                                        R.string.seek_forward_increment,
                                                    backendPreference =
                                                        appPreferences.playerSeekForwardInc,
                                                    suffixRes = R.string.ms,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource =
                                                        R.string.pref_player_chapter_markers,
                                                    descriptionStringRes =
                                                        R.string
                                                            .pref_player_chapter_markers_summary,
                                                    backendPreference =
                                                        appPreferences.playerChapterMarkers,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource =
                                                        R.string.pref_player_trickplay,
                                                    descriptionStringRes =
                                                        R.string.pref_player_trickplay_summary,
                                                    backendPreference =
                                                        appPreferences.playerTrickplay,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource =
                                                        R.string
                                                            .pref_player_media_segments_skip_button,
                                                    descriptionStringRes =
                                                        R.string
                                                            .pref_player_media_segments_skip_button_summary,
                                                    backendPreference =
                                                        appPreferences.playerMediaSegmentsSkipButton,
                                                ),
                                                PreferenceMultiSelect(
                                                    nameStringResource =
                                                        R.string
                                                            .pref_player_media_segments_skip_button_type,
                                                    dependencies =
                                                        listOf(
                                                            appPreferences
                                                                .playerMediaSegmentsSkipButton
                                                        ),
                                                    backendPreference =
                                                        appPreferences
                                                            .playerMediaSegmentsSkipButtonType,
                                                    options = R.array.media_segments_type,
                                                    optionValues =
                                                        R.array.media_segments_type_values,
                                                ),
                                                PreferenceLongInput(
                                                    nameStringResource =
                                                        R.string
                                                            .pref_player_media_segments_skip_button_duration,
                                                    dependencies =
                                                        listOf(
                                                            appPreferences
                                                                .playerMediaSegmentsSkipButton
                                                        ),
                                                    backendPreference =
                                                        appPreferences
                                                            .playerMediaSegmentsSkipButtonDuration,
                                                    suffixRes = R.string.seconds,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource =
                                                        R.string
                                                            .pref_player_media_segments_auto_skip,
                                                    descriptionStringRes =
                                                        R.string
                                                            .pref_player_media_segments_auto_skip_summary,
                                                    backendPreference =
                                                        appPreferences.playerMediaSegmentsAutoSkip,
                                                ),
                                                PreferenceSelect(
                                                    nameStringResource =
                                                        R.string
                                                            .pref_player_media_segments_auto_skip_mode,
                                                    dependencies =
                                                        listOf(
                                                            appPreferences
                                                                .playerMediaSegmentsAutoSkip
                                                        ),
                                                    backendPreference =
                                                        appPreferences
                                                            .playerMediaSegmentsAutoSkipMode,
                                                    options = R.array.media_segments_auto_skip,
                                                    optionValues =
                                                        R.array.media_segments_auto_skip_values,
                                                ),
                                                PreferenceMultiSelect(
                                                    nameStringResource =
                                                        R.string
                                                            .pref_player_media_segments_auto_skip_type,
                                                    dependencies =
                                                        listOf(
                                                            appPreferences
                                                                .playerMediaSegmentsAutoSkip
                                                        ),
                                                    backendPreference =
                                                        appPreferences
                                                            .playerMediaSegmentsAutoSkipType,
                                                    options = R.array.media_segments_type,
                                                    optionValues =
                                                        R.array.media_segments_type_values,
                                                ),
                                                PreferenceLongInput(
                                                    nameStringResource =
                                                        R.string
                                                            .pref_player_media_segments_next_episode_threshold,
                                                    backendPreference =
                                                        appPreferences
                                                            .playerMediaSegmentsNextEpisodeThreshold,
                                                    suffixRes = R.string.ms,
                                                ),
                                            ),
                                    ),
                                    PreferenceGroup(
                                        nameStringResource = R.string.settings_remote_control_title,
                                        preferences =
                                            listOf(
                                                PreferenceSwitch(
                                                    nameStringResource =
                                                        R.string.settings_remote_control_other_users_title,
                                                    descriptionStringRes =
                                                        when {
                                                            !isServerAuthenticated || canRemoteControlOtherUsers == null ->
                                                                R.string.settings_remote_control_other_users_offline
                                                            canRemoteControlOtherUsers ->
                                                                R.string.settings_remote_control_other_users_summary
                                                            else ->
                                                                R.string.settings_remote_control_other_users_denied
                                                        },
                                                    enabled = isServerAuthenticated && canRemoteControlOtherUsers == true,
                                                    backendPreference = appPreferences.remoteControlOtherUsers,
                                                ),
                                            ),
                                    ),
                                ),
                        )
                    )
            ),
            // Subtitles: promoted from nested-under-Player to top-level.
            // Previously the "Subtitles" row under Player sent users to
            // Android's system captioning screen — bewildering when the
            // in-app subtitle prefs were a screen deeper. Now this drill-in
            // shows the in-app prefs directly, with a system-captioning
            // shortcut at the bottom for users who want the OS-level knobs.
            PreferenceGroup(
                preferences =
                    listOf(
                        PreferenceCategory(
                            nameStringResource = R.string.subtitles,
                            descriptionStringRes = R.string.subtitles_summary,
                            iconDrawableId = R.drawable.ic_closed_caption,
                            onClick = {
                                viewModelScope.launch {
                                    eventsChannel.send(
                                        SettingsEvent.NavigateToSettings(
                                            intArrayOf(it.nameStringResource)
                                        )
                                    )
                                }
                            },
                            nestedPreferenceGroups =
                                listOf(
                                    PreferenceGroup(
                                        preferences =
                                            listOf(
                                                PreferenceIntInput(
                                                    nameStringResource = R.string.xr_subtitle_size,
                                                    descriptionStringRes = R.string.xr_subtitle_size_summary,
                                                    backendPreference = appPreferences.xrSubtitleSize,
                                                ),
                                                PreferenceSelect(
                                                    nameStringResource = R.string.libass_subtitle_usage,
                                                    descriptionStringRes = R.string.libass_subtitle_usage_summary,
                                                    backendPreference = appPreferences.libassSubtitleUsage,
                                                    options = R.array.libass_subtitle_usage_options,
                                                    optionValues = R.array.libass_subtitle_usage_values,
                                                ),
                                                // Cast → subtitle handling (PR 2 Half B). Grouped with the
                                                // local-playback subtitle prefs because users think of
                                                // subtitles as one knob; "casting" is a sub-context, not a
                                                // separate destination they'd hunt for in a different screen.
                                                PreferenceSelect(
                                                    nameStringResource = R.string.cast_subtitle_handling,
                                                    descriptionStringRes = R.string.cast_subtitle_handling_summary,
                                                    backendPreference = appPreferences.castSubtitleHandling,
                                                    options = R.array.cast_subtitle_handling_options,
                                                    optionValues = R.array.cast_subtitle_handling_values,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.cast_show_transcoding_indicator,
                                                    descriptionStringRes = R.string.cast_show_transcoding_indicator_summary,
                                                    backendPreference = appPreferences.castShowTranscodingIndicator,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.cast_show_subtitle_fidelity_warning,
                                                    descriptionStringRes = R.string.cast_show_subtitle_fidelity_warning_summary,
                                                    backendPreference = appPreferences.castShowSubtitleFidelityWarning,
                                                ),
                                                // Per-protocol visibility toggles (PR 6). Sit
                                                // below the subtitle group because that's the
                                                // adjacent topic — they all live under "Cast"
                                                // conceptually but we don't have a dedicated
                                                // Cast settings page yet.
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.cast_show_fcast,
                                                    descriptionStringRes = R.string.cast_show_fcast_summary,
                                                    backendPreference = appPreferences.castShowFCast,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.cast_show_googlecast,
                                                    descriptionStringRes = R.string.cast_show_googlecast_summary,
                                                    backendPreference = appPreferences.castShowGoogleCast,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.cast_show_airplay,
                                                    descriptionStringRes = R.string.cast_show_airplay_summary,
                                                    backendPreference = appPreferences.castShowAirPlay,
                                                ),
                                                PreferenceSelect(
                                                    nameStringResource = R.string.cast_audio_fallback,
                                                    descriptionStringRes = R.string.cast_audio_fallback_summary,
                                                    backendPreference = appPreferences.castAudioFallback,
                                                    options = R.array.cast_audio_fallback_options,
                                                    optionValues = R.array.cast_audio_fallback_values,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.cast_incoming_full_space,
                                                    descriptionStringRes = R.string.cast_incoming_full_space_summary,
                                                    backendPreference = appPreferences.fcastReceiverAutopromote,
                                                ),
                                                PreferenceCategory(
                                                    nameStringResource = R.string.settings_subtitles_system_captioning,
                                                    descriptionStringRes = R.string.settings_subtitles_system_captioning_summary,
                                                    iconDrawableId = R.drawable.ic_closed_caption,
                                                    supportedDeviceTypes = listOf(DeviceType.PHONE, DeviceType.TV),
                                                    onClick = {
                                                        viewModelScope.launch {
                                                            eventsChannel.send(
                                                                SettingsEvent.LaunchIntent(
                                                                    Intent(
                                                                        Settings
                                                                            .ACTION_CAPTIONING_SETTINGS
                                                                    )
                                                                )
                                                            )
                                                        }
                                                    },
                                                ),
                                            )
                                    ),
                                ),
                        )
                    )
            ),
            // Voice Assistant: promoted to top-level. Was buried under
            // Player → Voice Controls; users expected parity with Beam /
            // TV where "Voice assistant" is its own card. The category's
            // nestedPreferenceGroups are empty because voicePreferenceGroups()
            // is returned directly in computePreferences() when
            // R.string.voice_controls is on the index path.
            PreferenceGroup(
                preferences =
                    listOf(
                        PreferenceCategory(
                            nameStringResource = R.string.voice_controls,
                            descriptionStringRes = R.string.voice_controls_summary,
                            iconDrawableId = R.drawable.ic_microphone,
                            onClick = {
                                viewModelScope.launch {
                                    eventsChannel.send(
                                        SettingsEvent.NavigateToSettings(
                                            intArrayOf(it.nameStringResource)
                                        )
                                    )
                                }
                            },
                            nestedPreferenceGroups = emptyList(),
                        )
                    )
            ),
            PreferenceGroup(
                preferences =
                    listOf(
                        PreferenceCategory(
                            nameStringResource = R.string.settings_category_xr_space,
                            descriptionStringRes = R.string.settings_category_xr_space_summary,
                            iconDrawableId = R.drawable.ic_layout_dashboard,
                            supportedDeviceTypes = listOf(DeviceType.XR),
                            onClick = {
                                viewModelScope.launch {
                                    eventsChannel.send(
                                        SettingsEvent.NavigateToSettings(
                                            intArrayOf(it.nameStringResource)
                                        )
                                    )
                                }
                            },
                            nestedPreferenceGroups =
                                listOf(
                                    PreferenceGroup(
                                        preferences =
                                            listOf(
                                                PreferenceSelect(
                                                    nameStringResource = R.string.xr_launch_mode,
                                                    descriptionStringRes = R.string.xr_launch_mode_summary,
                                                    supportedDeviceTypes = listOf(DeviceType.XR),
                                                    backendPreference = appPreferences.xrLaunchMode,
                                                    options = R.array.xr_launch_mode_options,
                                                    optionValues = R.array.xr_launch_mode_values,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.xr_auto_enter_full_space_on_playback,
                                                    descriptionStringRes = R.string.xr_auto_enter_full_space_on_playback_summary,
                                                    supportedDeviceTypes = listOf(DeviceType.XR),
                                                    backendPreference = appPreferences.xrAutoEnterFullSpaceOnPlayback,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.xr_return_home_space_after_playback,
                                                    descriptionStringRes = R.string.xr_return_home_space_after_playback_summary,
                                                    supportedDeviceTypes = listOf(DeviceType.XR),
                                                    backendPreference = appPreferences.xrReturnHomeSpaceAfterPlayback,
                                                ),
                                            )
                                    )
                                ),
                        )
                    )
            ),
            if (isServerAuthenticated) {
                PreferenceGroup(
                    preferences =
                        listOf(
                            PreferenceCategory(
                                nameStringResource = R.string.users,
                                iconDrawableId = R.drawable.ic_user,
                                onClick = {
                                    viewModelScope.launch {
                                        eventsChannel.send(SettingsEvent.NavigateToUsers)
                                    }
                                },
                            )
                        )
                )
            } else {
                null
            },
            PreferenceGroup(
                preferences =
                    listOf(
                        PreferenceCategory(
                            nameStringResource = R.string.settings_category_servers,
                            iconDrawableId = R.drawable.ic_server,
                            onClick = {
                                viewModelScope.launch {
                                    eventsChannel.send(SettingsEvent.NavigateToServers)
                                }
                            },
                        )
                    )
            ),
            PreferenceGroup(
                preferences =
                    listOf(
                        PreferenceCategory(
                            nameStringResource = R.string.title_download,
                            iconDrawableId = R.drawable.ic_download,
                            supportedDeviceTypes = listOf(DeviceType.PHONE),
                            onClick = {
                                viewModelScope.launch {
                                    eventsChannel.send(
                                        SettingsEvent.NavigateToSettings(
                                            intArrayOf(it.nameStringResource)
                                        )
                                    )
                                }
                            },
                            nestedPreferenceGroups =
                                listOf(
                                    PreferenceGroup(
                                        preferences =
                                            listOf(
                                                PreferenceSwitch(
                                                    nameStringResource =
                                                        R.string.download_mobile_data,
                                                    supportedDeviceTypes = listOf(DeviceType.PHONE),
                                                    backendPreference =
                                                        appPreferences.downloadOverMobileData,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.download_roaming,
                                                    dependencies =
                                                        listOf(
                                                            appPreferences.downloadOverMobileData
                                                        ),
                                                    supportedDeviceTypes = listOf(DeviceType.PHONE),
                                                    backendPreference =
                                                        appPreferences.downloadWhenRoaming,
                                                ),
                                            )
                                    )
                                ),
                        )
                    )
            ),
            PreferenceGroup(
                preferences =
                    listOf(
                        PreferenceCategory(
                            nameStringResource = R.string.settings_category_seerr,
                            iconDrawableId = R.drawable.ic_server,
                            onClick = {
                                viewModelScope.launch {
                                    eventsChannel.send(
                                        SettingsEvent.NavigateToSettings(
                                            intArrayOf(it.nameStringResource)
                                        )
                                    )
                                }
                            },
                            nestedPreferenceGroups =
                                listOf(
                                    PreferenceGroup(
                                        preferences =
                                            listOf(
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.settings_seerr_enabled,
                                                    descriptionStringRes = R.string.settings_seerr_enabled_summary,
                                                    backendPreference = appPreferences.seerrEnabled,
                                                ),
                                                PreferenceCategory(
                                                    nameStringResource = R.string.settings_seerr_url,
                                                    descriptionStringRes = R.string.settings_seerr_url_summary,
                                                    iconDrawableId = R.drawable.ic_network,
                                                    dependencies = listOf(appPreferences.seerrEnabled),
                                                    onClick = { showSeerrUrlDialog() },
                                                ),
                                                PreferenceCategory(
                                                    nameStringResource = R.string.settings_seerr_api_key,
                                                    descriptionStringRes = R.string.settings_seerr_api_key_summary,
                                                    iconDrawableId = R.drawable.ic_info,
                                                    dependencies = listOf(appPreferences.seerrEnabled),
                                                    onClick = { showSeerrApiKeyDialog() },
                                                ),
                                            )
                                    )
                                ),
                        )
                    )
            ),
            PreferenceGroup(
                preferences =
                    listOf(
                        PreferenceCategory(
                            nameStringResource = R.string.settings_category_network,
                            iconDrawableId = R.drawable.ic_network,
                            onClick = {
                                viewModelScope.launch {
                                    eventsChannel.send(
                                        SettingsEvent.NavigateToSettings(
                                            intArrayOf(it.nameStringResource)
                                        )
                                    )
                                }
                            },
                            nestedPreferenceGroups =
                                listOf(
                                    PreferenceGroup(
                                        preferences =
                                            listOf(
                                                PreferenceCategory(
                                                    nameStringResource = R.string.settings_tmdb_api_key,
                                                    descriptionStringRes = R.string.settings_tmdb_api_key_summary,
                                                    iconDrawableId = R.drawable.ic_info,
                                                    onClick = { showTmdbApiKeyDialog() },
                                                ),
                                                PreferenceCategory(
                                                    nameStringResource = R.string.settings_omdb_api_key,
                                                    descriptionStringRes = R.string.settings_omdb_api_key_summary,
                                                    iconDrawableId = R.drawable.ic_info,
                                                    onClick = { showOmdbApiKeyDialog() },
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.settings_tmdb_auto_match,
                                                    descriptionStringRes = R.string.settings_tmdb_auto_match_summary,
                                                    backendPreference = appPreferences.tmdbAutoMatch,
                                                ),
                                                PreferenceLongInput(
                                                    nameStringResource =
                                                        R.string.settings_request_timeout,
                                                    backendPreference =
                                                        appPreferences.requestTimeout,
                                                    suffixRes = R.string.ms,
                                                ),
                                                PreferenceLongInput(
                                                    nameStringResource =
                                                        R.string.settings_connect_timeout,
                                                    backendPreference =
                                                        appPreferences.connectTimeout,
                                                    suffixRes = R.string.ms,
                                                ),
                                                PreferenceLongInput(
                                                    nameStringResource =
                                                        R.string.settings_socket_timeout,
                                                    backendPreference =
                                                        appPreferences.socketTimeout,
                                                    suffixRes = R.string.ms,
                                                ),
                                            )
                                    )
                                ),
                        )
                    )
            ),
            PreferenceGroup(
                preferences =
                    listOf(
                        PreferenceCategory(
                            nameStringResource = R.string.settings_category_cache,
                            iconDrawableId = R.drawable.ic_hard_drive,
                            onClick = {
                                viewModelScope.launch {
                                    eventsChannel.send(
                                        SettingsEvent.NavigateToSettings(
                                            intArrayOf(it.nameStringResource)
                                        )
                                    )
                                }
                            },
                            nestedPreferenceGroups =
                                listOf(
                                    PreferenceGroup(
                                        preferences =
                                            listOf(
                                                PreferenceSwitch(
                                                    nameStringResource =
                                                        R.string.settings_use_cache_title,
                                                    descriptionStringRes =
                                                        R.string.settings_use_cache_summary,
                                                    backendPreference = appPreferences.imageCache,
                                                ),
                                                PreferenceIntInput(
                                                    nameStringResource =
                                                        R.string.settings_cache_size,
                                                    descriptionStringRes =
                                                        R.string.settings_cache_size_message,
                                                    dependencies =
                                                        listOf(appPreferences.imageCache),
                                                    backendPreference =
                                                        appPreferences.imageCacheSize,
                                                    suffixRes = R.string.mb,
                                                ),
                                            )
                                    )
                                ),
                        )
                    )
            ),
            PreferenceGroup(
                preferences =
                    listOf(
                        PreferenceCategory(
                            nameStringResource = R.string.settings_category_security,
                            descriptionStringRes = R.string.settings_category_security_summary,
                            iconDrawableId = R.drawable.ic_lock,
                            onClick = {
                                viewModelScope.launch {
                                    eventsChannel.send(
                                        SettingsEvent.NavigateToSettings(
                                            intArrayOf(it.nameStringResource)
                                        )
                                    )
                                }
                            },
                            nestedPreferenceGroups =
                                listOf(
                                    PreferenceGroup(
                                        preferences =
                                            listOf(
                                                PreferenceSelect(
                                                    nameStringResource =
                                                        R.string.settings_app_lock_mode_title,
                                                    descriptionStringRes =
                                                        R.string.settings_app_lock_mode_summary,
                                                    iconDrawableId = R.drawable.ic_lock,
                                                    backendPreference =
                                                        appPreferences.appLockMode,
                                                    options = R.array.app_lock_mode,
                                                    optionValues = R.array.app_lock_mode_values,
                                                ),
                                                PreferenceCategory(
                                                    nameStringResource =
                                                        R.string.settings_app_lock_pin_change_title,
                                                    descriptionStringRes =
                                                        R.string.settings_app_lock_pin_change_summary,
                                                    iconDrawableId = R.drawable.ic_lock,
                                                    onClick = {
                                                        viewModelScope.launch {
                                                            eventsChannel.send(
                                                                SettingsEvent.ShowAppLockPinSetup
                                                            )
                                                        }
                                                    },
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource =
                                                        R.string.settings_app_lock_wipe_title,
                                                    descriptionStringRes =
                                                        R.string.settings_app_lock_wipe_summary,
                                                    iconDrawableId = R.drawable.ic_lock,
                                                    backendPreference =
                                                        appPreferences.appLockWipeOnFail,
                                                ),
                                                PreferenceIntInput(
                                                    nameStringResource =
                                                        R.string.settings_app_lock_attempts_title,
                                                    descriptionStringRes =
                                                        R.string.settings_app_lock_attempts_summary,
                                                    iconDrawableId = R.drawable.ic_lock,
                                                    backendPreference =
                                                        appPreferences.appLockMaxAttempts,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource =
                                                        R.string.settings_content_encryption_title,
                                                    descriptionStringRes =
                                                        R.string.settings_content_encryption_summary,
                                                    iconDrawableId = R.drawable.ic_lock,
                                                    backendPreference =
                                                        appPreferences.contentEncryptionEnabled,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource =
                                                        R.string.settings_usb_encrypted_storage_title,
                                                    descriptionStringRes =
                                                        R.string.settings_usb_encrypted_storage_summary,
                                                    iconDrawableId = R.drawable.ic_lock,
                                                    backendPreference =
                                                        appPreferences.usbEncryptedStorageEnabled,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource =
                                                        R.string.settings_usb_auto_open_downloads_title,
                                                    descriptionStringRes =
                                                        R.string.settings_usb_auto_open_downloads_summary,
                                                    iconDrawableId = R.drawable.ic_lock,
                                                    backendPreference =
                                                        appPreferences.usbAutoOpenDownloadsOnAttach,
                                                ),
                                                PreferenceCategory(
                                                    nameStringResource =
                                                        R.string.settings_delete_unencrypted_title,
                                                    descriptionStringRes =
                                                        R.string.settings_delete_unencrypted_summary,
                                                    iconDrawableId = R.drawable.ic_lock,
                                                    onClick = {
                                                        viewModelScope.launch {
                                                            eventsChannel.send(
                                                                SettingsEvent.ShowDeleteUnencryptedDialog
                                                            )
                                                        }
                                                    },
                                                ),
                                            )
                                    )
                                ),
                        )
                    )
            ),
            PreferenceGroup(
                preferences =
                    listOf(
                        PreferenceCategory(
                            nameStringResource = R.string.settings_device_setup_title,
                            iconDrawableId = R.drawable.ic_network,
                            supportedDeviceTypes = listOf(DeviceType.XR),
                            onClick = {
                                viewModelScope.launch {
                                    eventsChannel.send(
                                        SettingsEvent.NavigateToSettings(
                                            intArrayOf(it.nameStringResource)
                                        )
                                    )
                                }
                            },
                            nestedPreferenceGroups =
                                listOf(
                                    PreferenceGroup(
                                        preferences =
                                            listOfNotNull(
                                                PreferenceCategory(
                                                    nameStringResource = R.string.welcome_companion_title,
                                                    descriptionStringRes = R.string.settings_companion_server_label,
                                                    iconDrawableId = R.drawable.ic_network,
                                                    supportedDeviceTypes = listOf(DeviceType.XR),
                                                    onClick = {
                                                        viewModelScope.launch {
                                                            eventsChannel.send(
                                                                SettingsEvent.NavigateToSetUpFromDevice
                                                            )
                                                        }
                                                    },
                                                ),
                                                if (!isServerAuthenticated) {
                                                    PreferenceCategory(
                                                        nameStringResource = R.string.settings_connect_to_jellyfin_server,
                                                        iconDrawableId = R.drawable.ic_server,
                                                        supportedDeviceTypes = listOf(DeviceType.XR),
                                                        onClick = {
                                                            viewModelScope.launch {
                                                                eventsChannel.send(
                                                                    SettingsEvent.NavigateToConnectServer
                                                                )
                                                            }
                                                        },
                                                    )
                                                } else {
                                                    null
                                                },
                                                PreferenceCategory(
                                                    nameStringResource = R.string.settings_approve_qc_title,
                                                    descriptionStringRes =
                                                        if (isServerAuthenticated) {
                                                            null
                                                        } else {
                                                            R.string.settings_approve_qc_disabled_hint
                                                        },
                                                    iconDrawableId = R.drawable.ic_lock,
                                                    enabled = isServerAuthenticated,
                                                    supportedDeviceTypes = listOf(DeviceType.XR),
                                                    onClick = {
                                                        if (isServerAuthenticated) {
                                                            viewModelScope.launch {
                                                                eventsChannel.send(
                                                                    SettingsEvent.ShowQuickConnectApprover
                                                                )
                                                            }
                                                        }
                                                    },
                                                ),
                                                if (isServerAuthenticated) {
                                                    PreferenceCategory(
                                                        nameStringResource = R.string.settings_sign_out,
                                                        iconDrawableId = R.drawable.ic_user,
                                                        supportedDeviceTypes = listOf(DeviceType.XR),
                                                        onClick = {
                                                            viewModelScope.launch {
                                                                eventsChannel.send(SettingsEvent.SignOut)
                                                            }
                                                        },
                                                    )
                                                } else {
                                                    null
                                                },
                                            )
                                    )
                                ),
                        )
                    )
            ),
            // Diagnostics: tucks the offline-mode toggle (phone only — XR/TV
            // stay always-online) and the logging toggle together, matching
            // Beam's "Diagnostics" card. Previously these were an unlabeled
            // group at the top of Settings; moving them into a named
            // category makes the hub a clean list of equally-weighted
            // cards instead of a jumble.
            PreferenceGroup(
                preferences =
                    listOf(
                        PreferenceCategory(
                            nameStringResource = R.string.settings_category_diagnostics,
                            iconDrawableId = R.drawable.ic_info,
                            onClick = {
                                viewModelScope.launch {
                                    eventsChannel.send(
                                        SettingsEvent.NavigateToSettings(
                                            intArrayOf(it.nameStringResource)
                                        )
                                    )
                                }
                            },
                            nestedPreferenceGroups =
                                listOf(
                                    PreferenceGroup(
                                        preferences =
                                            listOf(
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.offline_mode,
                                                    descriptionStringRes = R.string.offline_mode_summary,
                                                    iconDrawableId = R.drawable.ic_server_off,
                                                    supportedDeviceTypes = listOf(DeviceType.PHONE),
                                                    onClick = {
                                                        viewModelScope.launch {
                                                            eventsChannel.send(SettingsEvent.RestartActivity)
                                                        }
                                                    },
                                                    backendPreference = appPreferences.offlineMode,
                                                ),
                                                PreferenceSwitch(
                                                    nameStringResource = R.string.logging_enabled,
                                                    descriptionStringRes = R.string.logging_enabled_summary,
                                                    backendPreference = appPreferences.loggingEnabled,
                                                ),
                                            )
                                    )
                                ),
                        )
                    )
            ),
            PreferenceGroup(
                preferences =
                    listOf(
                        PreferenceCategory(
                            nameStringResource = R.string.about,
                            iconDrawableId = R.drawable.ic_info,
                            onClick = {
                                viewModelScope.launch {
                                    eventsChannel.send(SettingsEvent.NavigateToAbout)
                                }
                            },
                        )
                    )
            ),
        )

    init {
        appPreferences.sharedPreferences.registerOnSharedPreferenceChangeListener(
            preferenceChangeListener
        )
        // Resume download if the user had Gemma enabled but the model isn't ready yet
        if (appPreferences.getValue(appPreferences.voiceAssistantGemmaEnabled) &&
            downloadManager.downloadState.value.let { it is DownloadState.Idle || it is DownloadState.Error }) {
            viewModelScope.launch { downloadManager.downloadModel() }
        }
        viewModelScope.launch {
            downloadManager.downloadState.collect {
                refreshLoadedPreferences()
            }
        }
        viewModelScope.launch {
            downloadManager.modelState.collect {
                refreshLoadedPreferences()
            }
        }
    }

    override fun onCleared() {
        appPreferences.sharedPreferences.unregisterOnSharedPreferenceChangeListener(
            preferenceChangeListener
        )
        super.onCleared()
    }

    fun loadPreferences(
        indexes: IntArray = intArrayOf(),
        deviceType: DeviceType,
        isServerAuthenticated: Boolean? = null,
        canRemoteControlOtherUsers: Boolean? = null,
        updateCanRemoteControlOtherUsers: Boolean = false,
    ) {
        currentIndexes = indexes
        currentDeviceType = deviceType
        if (isServerAuthenticated != null) {
            lastIsServerAuthenticated = isServerAuthenticated
        }
        if (updateCanRemoteControlOtherUsers || canRemoteControlOtherUsers != null) {
            lastCanRemoteControlOtherUsers = canRemoteControlOtherUsers
        }
        refreshLoadedPreferences()
    }

    private fun refreshLoadedPreferences() {
        viewModelScope.launch {
            val wasPopulated = _state.value.preferenceGroups.isNotEmpty()
            if (!wasPopulated) {
                _state.emit(_state.value.copy(isLoading = true))
            }
            val computed = withContext(Dispatchers.Default) { computePreferences() }
            _state.emit(
                _state.value.copy(
                    isLoading = false,
                    preferenceGroups = computed,
                    companionSyncStatus = appPreferences.getValue(appPreferences.companionUrl),
                    lastSyncTime = appPreferences.getValue(appPreferences.lastCompanionSyncTime),
                )
            )
        }
    }

    private fun computePreferences(): List<PreferenceGroup> {
        var preferences = buildTopLevelPreferences(lastIsServerAuthenticated, lastCanRemoteControlOtherUsers)

            // Show preferences based on the name of the parent
            for (index in currentIndexes) {
                // If index is root (Settings) don't search for category
                if (index == R.string.title_settings) {
                    break
                }
                if (index == R.string.voice_controls) {
                    preferences = voicePreferenceGroups()
                    continue
                }
                val preference =
                    preferences
                        .flatMap { it.preferences }
                        .filterIsInstance<PreferenceCategory>()
                        .find { it.nameStringResource == index }
                if (preference != null) {
                    preferences = preference.nestedPreferenceGroups
                }
            }

            // Update all (visible) preferences with there current values
            preferences =
                preferences
                    .map { preferenceGroup ->
                        preferenceGroup.copy(
                            preferences =
                                preferenceGroup.preferences
                                    .filter { it.supportedDeviceTypes.contains(currentDeviceType) }
                                    .map { preference ->
                                        when (preference) {
                                            is PreferenceSwitch -> {
                                                val resolvedValue =
                                                    if (preference.nameStringResource == R.string.home_up_next) {
                                                        homeRowPreferences.isVisible(HomeRowIds.UP_NEXT)
                                                    } else {
                                                        appPreferences.getValue(
                                                            preference.backendPreference
                                                        )
                                                    }
                                                preference.copy(
                                                    enabled =
                                                        preference.enabled &&
                                                            preference.dependencies.all {
                                                                appPreferences.getValue(it)
                                                            },
                                                    value = resolvedValue,
                                                )
                                            }
                                            is PreferenceSelect -> {
                                                preference.copy(
                                                    enabled =
                                                        preference.enabled &&
                                                            preference.dependencies.all {
                                                                appPreferences.getValue(it)
                                                            },
                                                    value =
                                                        // Cast through Preference<*> first to read
                                                        // defaultValue as Any? (avoids bytecode
                                                        // checkcast that throws ClassCastException
                                                        // when backendPreference is a Long pref
                                                        // unsafely cast to Preference<String?>).
                                                        @Suppress("UNCHECKED_CAST")
                                                        if ((preference.backendPreference as Preference<*>).defaultValue is Long) {
                                                            appPreferences.getValue(
                                                                preference.backendPreference
                                                                    as Preference<Long>
                                                            ).toString()
                                                        } else {
                                                            appPreferences.getValue(
                                                                preference.backendPreference
                                                            ).toString()
                                                        },
                                                )
                                            }
                                            is PreferenceMultiSelect -> {
                                                preference.copy(
                                                    enabled =
                                                        preference.enabled &&
                                                            preference.dependencies.all {
                                                                appPreferences.getValue(it)
                                                            },
                                                    value =
                                                        appPreferences.getValue(
                                                            preference.backendPreference
                                                        ),
                                                )
                                            }
                                            is PreferenceIntInput -> {
                                                val resolvedValue =
                                                    if (
                                                        preference.backendPreference.backendName ==
                                                            appPreferences.imageCacheSize.backendName
                                                    ) {
                                                        val defaultMb =
                                                            if (currentDeviceType == DeviceType.TV) 32 else 64
                                                        appPreferences.effectiveImageCacheSizeMb(defaultMb)
                                                    } else {
                                                        appPreferences.getValue(
                                                            preference.backendPreference
                                                        )
                                                    }
                                                preference.copy(
                                                    enabled =
                                                        preference.enabled &&
                                                            preference.dependencies.all {
                                                                appPreferences.getValue(it)
                                                            },
                                                    value = resolvedValue,
                                                )
                                            }
                                            is PreferenceLongInput -> {
                                                preference.copy(
                                                    enabled =
                                                        preference.enabled &&
                                                            preference.dependencies.all {
                                                                appPreferences.getValue(it)
                                                            },
                                                    value =
                                                        appPreferences.getValue(
                                                            preference.backendPreference
                                                        ),
                                                )
                                            }
                                            is PreferenceSmartLanguage -> {
                                                preference.copy(
                                                    enabled =
                                                        preference.enabled &&
                                                            preference.dependencies.all {
                                                                appPreferences.getValue(it)
                                                            },
                                                    summary = smartLanguageSummary(),
                                                )
                                            }
                                            is PreferenceVoicePicker -> {
                                                preference.copy(
                                                    enabled =
                                                        preference.enabled &&
                                                            preference.dependencies.all {
                                                                appPreferences.getValue(it)
                                                            },
                                                    summary = voiceAssistantVoiceSummary(),
                                                )
                                            }
                                            is PreferenceCategory -> {
                                                preference.copy(
                                                    enabled =
                                                        preference.enabled &&
                                                            preference.dependencies.all {
                                                                appPreferences.getValue(it)
                                                            },
                                                )
                                            }
                                            else -> preference
                                        }
                                    }
                        )
                    }
                    .filter { it.preferences.isNotEmpty() }

            return preferences
    }

    fun onAction(action: SettingsAction) {
        when (action) {
            is SettingsAction.OnPreferenceClick -> {
                when (action.preference) {
                    is PreferenceCategory -> action.preference.onClick(action.preference)
                    is PreferenceSmartLanguage -> action.preference.onClick(action.preference)
                    is PreferenceVoicePicker -> action.preference.onClick(action.preference)
                    else -> Unit
                }
            }
            is SettingsAction.OnUpdate -> {
                when (action.preference) {
                    is PreferenceSwitch -> {
                        if (action.preference.nameStringResource == R.string.home_up_next) {
                            homeRowPreferences.setVisible(
                                HomeRowIds.UP_NEXT,
                                action.preference.value,
                            )
                        } else {
                            appPreferences.setValue(
                                action.preference.backendPreference,
                                action.preference.value,
                            )
                        }
                        if (action.preference.backendPreference.backendName ==
                            appPreferences.voiceAssistantGemmaEnabled.backendName) {
                            if (action.preference.value &&
                                downloadManager.downloadState.value.let { it is DownloadState.Idle || it is DownloadState.Error }) {
                                viewModelScope.launch { downloadManager.downloadModel() }
                            } else if (!action.preference.value) {
                                downloadManager.deleteModel()
                            }
                        }
                    }
                    is PreferenceSelect -> {
                        if (action.preference.backendPreference.backendName ==
                            appPreferences.appLockMode.backendName) {
                            // Do NOT pre-persist appLockMode; AppLockManager is the sole atomic writer.
                            viewModelScope.launch {
                                eventsChannel.send(
                                    SettingsEvent.ChangeAppLockMode(
                                        action.preference.value ?: "off"
                                    )
                                )
                            }
                        } else {
                            @Suppress("UNCHECKED_CAST")
                            if (action.preference.backendPreference.defaultValue?.let { it::class } == Long::class) {
                                appPreferences.setValue(
                                    action.preference.backendPreference as Preference<Long>,
                                    action.preference.value?.toLongOrNull() ?: 0L
                                )
                            } else {
                                appPreferences.setValue(
                                    action.preference.backendPreference,
                                    action.preference.value,
                                )
                            }
                        }
                    }
                    is PreferenceMultiSelect ->
                        appPreferences.setValue(
                            action.preference.backendPreference,
                            action.preference.value,
                        )
                    is PreferenceIntInput ->
                        appPreferences.setValue(
                            action.preference.backendPreference,
                            action.preference.value,
                        )
                    is PreferenceLongInput ->
                        appPreferences.setValue(
                            action.preference.backendPreference,
                            action.preference.value,
                        )
                }
                refreshLoadedPreferences()
            }
            else -> Unit
        }
    }

    fun showCloudApiKeyDialog() {
        viewModelScope.launch {
            eventsChannel.send(
                SettingsEvent.ShowCloudApiKeyDialog(
                    appPreferences.getValue(appPreferences.voiceAssistantCloudApiKey)
                )
            )
        }
    }

    fun saveCloudApiKey(value: String) {
        appPreferences.setValue(
            appPreferences.voiceAssistantCloudApiKey,
            value.trim().takeIf { it.isNotEmpty() },
        )
        refreshLoadedPreferences()
    }

    fun showTmdbApiKeyDialog() {
        viewModelScope.launch {
            eventsChannel.send(
                SettingsEvent.ShowTmdbApiKeyDialog(
                    appPreferences.getValue(appPreferences.tmdbApiKey)
                )
            )
        }
    }

    fun saveTmdbApiKey(value: String) {
        appPreferences.setValue(
            appPreferences.tmdbApiKey,
            value.trim().takeIf { it.isNotEmpty() },
        )
        refreshLoadedPreferences()
    }

    fun showOmdbApiKeyDialog() {
        viewModelScope.launch {
            eventsChannel.send(
                SettingsEvent.ShowOmdbApiKeyDialog(
                    appPreferences.getValue(appPreferences.omdbApiKey)
                )
            )
        }
    }

    fun saveOmdbApiKey(value: String) {
        appPreferences.setValue(
            appPreferences.omdbApiKey,
            value.trim().takeIf { it.isNotEmpty() },
        )
        refreshLoadedPreferences()
    }

    fun showSeerrUrlDialog() {
        viewModelScope.launch {
            eventsChannel.send(
                SettingsEvent.ShowSeerrUrlDialog(
                    appPreferences.getValue(appPreferences.seerrUrl)
                )
            )
        }
    }

    fun saveSeerrUrl(value: String) {
        appPreferences.setValue(
            appPreferences.seerrUrl,
            value.trim().takeIf { it.isNotEmpty() },
        )
        refreshLoadedPreferences()
    }

    fun showSeerrApiKeyDialog() {
        viewModelScope.launch {
            eventsChannel.send(
                SettingsEvent.ShowSeerrApiKeyDialog(
                    appPreferences.getValue(appPreferences.seerrApiKey)
                )
            )
        }
    }

    fun saveSeerrApiKey(value: String) {
        appPreferences.setValue(
            appPreferences.seerrApiKey,
            value.trim().takeIf { it.isNotEmpty() },
        )
        refreshLoadedPreferences()
    }

    fun showSmartLanguageDialog() {
        viewModelScope.launch {
            eventsChannel.send(
                SettingsEvent.ShowSmartLanguageDialog(
                    appPreferences.getSmartLanguageSettings(context)
                )
            )
        }
    }

    fun saveSmartLanguageSettings(settings: SmartLanguageSettings) {
        appPreferences.setSmartLanguageSettings(
            settings.copy(
                spokenLanguageCodes =
                    settings.spokenLanguageCodes
                        .mapNotNull { LanguageCatalog.normalize(context, it) }
                        .distinct()
                        .ifEmpty { listOf(LanguageCatalog.defaultDeviceLanguageCode(context)) },
            )
        )
        refreshLoadedPreferences()
    }

    private fun smartLanguageSummary(): String {
        val settings = appPreferences.getSmartLanguageSettings(context)
        val spokenLanguages = LanguageCatalog.summarize(context, settings.spokenLanguageCodes)
        val audioMode =
            if (settings.preferOriginalAudio) {
                context.getString(R.string.settings_original_audio_enabled)
            } else {
                context.getString(R.string.settings_original_audio_disabled)
            }
        return "$audioMode. $spokenLanguages."
    }

    fun showVoicePickerDialog() {
        viewModelScope.launch {
            eventsChannel.send(
                SettingsEvent.ShowVoicePickerDialog(
                    appPreferences.getValue(appPreferences.voiceAssistantVoice)
                )
            )
        }
    }

    fun saveVoiceAssistantVoice(voiceName: String?) {
        appPreferences.setValue(
            appPreferences.voiceAssistantVoice,
            voiceName?.trim()?.takeIf { it.isNotEmpty() },
        )
        refreshLoadedPreferences()
    }

    private fun voiceAssistantVoiceSummary(): String {
        val saved = appPreferences.getValue(appPreferences.voiceAssistantVoice)
        return if (saved.isNullOrBlank() || saved in legacyVoiceValues) {
            context.getString(R.string.voice_assistant_voice_system_default)
        } else {
            saved
        }
    }

    private val legacyVoiceValues = setOf("male", "female", "system")

    private fun voicePreferenceGroups(): List<PreferenceGroup> {
        val handTrackingPermission = "android.permission.HAND_TRACKING"
        val hasMicPermission =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        val hasHandPermission =
            ContextCompat.checkSelfPermission(context, handTrackingPermission) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        val speechAvailable = SpeechRecognizer.isRecognitionAvailable(context)
        val aicoreInstalled = isPackageInstalled("com.google.android.aicore")
        val cloudApiKeyConfigured =
            !appPreferences.getValue(appPreferences.voiceAssistantCloudApiKey).isNullOrBlank()
        val telemetry = voiceTelemetryStore.summary()

        val gemmaStatusDescription = when (val s = downloadManager.downloadState.value) {
            is DownloadState.Downloading -> "Downloading: ${(s.progress * 100).toInt()}%"
            is DownloadState.Ready -> when (downloadManager.modelState.value) {
                is ModelState.Initializing -> "Initializing engine…"
                is ModelState.Ready -> context.getString(R.string.voice_assistant_gemma_enabled_summary)
                is ModelState.Error -> "Engine error — see backend status below"
                else -> "Model ready — initializing…"
            }
            is DownloadState.Error -> "Download failed: ${s.message}. Toggle to retry."
            else -> "Enable to download model for on-device AI"
        }

        val recentEntries =
            telemetry.recentEntries.joinToString("\n") { entry ->
                buildString {
                    append("${entry.action} via ${entry.strategy} in ${entry.latencyMs}ms")
                    if (entry.details.isNotBlank()) {
                        append("\n")
                        append(entry.details)
                    }
                }
            }.ifBlank { "No voice sessions recorded yet." }

        return listOf(
            PreferenceGroup(
                preferences =
                    listOf(
                        PreferenceSwitch(
                            nameStringResource = R.string.voice_controls,
                            descriptionStringRes = R.string.voice_controls_summary,
                            iconDrawableId = R.drawable.ic_microphone,
                            backendPreference = appPreferences.voiceControlEnabled,
                        ),
                        PreferenceSwitch(
                            nameStringResource = R.string.voice_gesture_enabled,
                            descriptionStringRes = R.string.voice_gesture_enabled_summary,
                            iconDrawableId = R.drawable.ic_microphone,
                            backendPreference = appPreferences.voiceGestureEnabled,
                            supportedDeviceTypes = listOf(DeviceType.XR),
                            dependencies = listOf(appPreferences.voiceControlEnabled),
                        ),
                        PreferenceSelect(
                            nameStringResource = R.string.voice_gesture_hand,
                            descriptionStringRes = R.string.voice_gesture_hand_summary,
                            iconDrawableId = R.drawable.ic_microphone,
                            backendPreference = appPreferences.voiceGestureHand,
                            options = R.array.voice_gesture_hand_options,
                            optionValues = R.array.voice_gesture_hand_values,
                            value = appPreferences.getValue(appPreferences.voiceGestureHand),
                            supportedDeviceTypes = listOf(DeviceType.XR),
                            dependencies = listOf(
                                appPreferences.voiceControlEnabled,
                                appPreferences.voiceGestureEnabled,
                            ),
                        ),
                        PreferenceSelect(
                            nameStringResource = R.string.voice_assistant_verbosity,
                            descriptionStringRes = R.string.voice_assistant_verbosity_summary,
                            iconDrawableId = R.drawable.ic_info,
                            backendPreference = appPreferences.voiceAssistantVerbosity,
                            options = R.array.voice_assistant_verbosity_options,
                            optionValues = R.array.voice_assistant_verbosity_values,
                            value = appPreferences.getValue(appPreferences.voiceAssistantVerbosity),
                            dependencies = listOf(appPreferences.voiceControlEnabled),
                        ),
                        PreferenceSelect(
                            nameStringResource = R.string.voice_assistant_spoiler_policy,
                            descriptionStringRes = R.string.voice_assistant_spoiler_policy_summary,
                            iconDrawableId = R.drawable.ic_info,
                            backendPreference = appPreferences.voiceAssistantSpoilerPolicy,
                            options = R.array.voice_assistant_spoiler_policy_options,
                            optionValues = R.array.voice_assistant_spoiler_policy_values,
                            value = appPreferences.getValue(appPreferences.voiceAssistantSpoilerPolicy),
                            dependencies = listOf(appPreferences.voiceControlEnabled),
                        ),
                        PreferenceSwitch(
                            nameStringResource = R.string.voice_assistant_spoken_replies,
                            descriptionStringRes = R.string.voice_assistant_spoken_replies_summary,
                            iconDrawableId = R.drawable.ic_microphone,
                            backendPreference = appPreferences.voiceAssistantSpokenReplies,
                        ),
                        PreferenceVoicePicker(
                            nameStringResource = R.string.voice_assistant_voice,
                            descriptionStringRes = R.string.voice_assistant_voice_summary,
                            iconDrawableId = R.drawable.ic_microphone,
                            backendPreference = appPreferences.voiceAssistantVoice,
                            summary = voiceAssistantVoiceSummary(),
                            dependencies = listOf(appPreferences.voiceControlEnabled),
                            onClick = { showVoicePickerDialog() },
                        ),
                        PreferenceCategory(
                            nameStringResource = R.string.voice_cloud_api_key,
                            descriptionStringRes = R.string.voice_cloud_api_key_summary,
                            iconDrawableId = R.drawable.ic_info,
                            onClick = { showCloudApiKeyDialog() },
                        ),
                        PreferenceSwitch(
                            nameStringResource = R.string.voice_assistant_gemma_enabled,
                            description = gemmaStatusDescription,
                            iconDrawableId = R.drawable.ic_download,
                            backendPreference = appPreferences.voiceAssistantGemmaEnabled,
                        ),
                        PreferenceInfo(
                            title = context.getString(R.string.voice_assistant_gemma_backend),
                            description = when (val ms = downloadManager.modelState.value) {
                                is ModelState.Initializing -> "Detecting backend…"
                                is ModelState.Ready -> ms.backendName
                                is ModelState.Error -> "Error: ${ms.message}"
                                else -> appPreferences.getValue(appPreferences.voiceAssistantGemmaBackend)
                                    .let { stored ->
                                        if (stored == "Requires Model" &&
                                            downloadManager.downloadState.value is DownloadState.Ready) {
                                            "Model downloaded — initializing…"
                                        } else {
                                            stored
                                        }
                                    }
                            },
                            iconDrawableId = R.drawable.ic_info,
                        ),
                        PreferenceCategory(
                            nameStringResource = R.string.voice_permissions,
                            descriptionStringRes = R.string.voice_permissions_summary,
                            iconDrawableId = R.drawable.ic_info,
                            onClick = {
                                viewModelScope.launch {
                                    val intent =
                                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                            data = android.net.Uri.parse("package:${context.packageName}")
                                        }
                                    eventsChannel.send(SettingsEvent.LaunchIntent(intent))
                                }
                            },
                        ),
                    )
            ),
            PreferenceGroup(
                nameStringResource = R.string.voice_status,
                preferences =
                    listOf(
                        PreferenceInfo(
                            title = "Permissions",
                            description =
                                "Microphone: ${if (hasMicPermission) "Granted" else "Missing"}\n" +
                                    "Hand tracking: ${if (hasHandPermission) "Granted" else "Missing"}",
                            iconDrawableId = R.drawable.ic_info,
                        ),
                        PreferenceInfo(
                            title = "On-device availability",
                            description =
                                "Offline speech recognition: ${if (speechAvailable) "Available" else "Unavailable"}\n" +
                                    "AICore package: ${if (aicoreInstalled) "Installed" else "Missing on this device"}\n" +
                                    "Gemini Nano parsing: ${if (aicoreInstalled) "Check voice telemetry after a test run for exact AICore/model status" else "Unavailable until AICore is present on the device"}",
                            iconDrawableId = R.drawable.ic_microphone,
                        ),
                        PreferenceInfo(
                            title = "Cloud AI fallback",
                            description =
                                "API key: ${if (cloudApiKeyConfigured) "Configured" else "Not configured"}\n" +
                                    "When configured, SpatialFin uses Gemini 3.1 Flash-Lite Preview as a cloud fallback for AI parsing and chat on devices without AICore.",
                            iconDrawableId = R.drawable.ic_microphone,
                        ),
                        PreferenceInfo(
                            title = "Example commands",
                            description =
                                "pause\nrewind 30 seconds\nwhat just happened?\nwho is that character?\nshow me cyberpunk anime\nrecommend something like Dune\nsearch for Cowboy Bebop",
                            iconDrawableId = R.drawable.ic_info,
                        ),
                    )
            ),
            PreferenceGroup(
                nameStringResource = R.string.voice_telemetry_dashboard,
                preferences =
                    listOf(
                        PreferenceInfo(
                            title = "Summary",
                            description =
                                "Attempts: ${telemetry.totalAttempts}\n" +
                                    "Successful: ${telemetry.successfulAttempts}\n" +
                                    "Average latency: ${telemetry.averageLatencyMs}ms\n" +
                                    "Last transcript: ${telemetry.lastTranscript}\n" +
                                    "Last action: ${telemetry.lastAction}",
                            iconDrawableId = R.drawable.ic_info,
                        ),
                        PreferenceInfo(
                            title = "Recent sessions",
                            description = recentEntries,
                            iconDrawableId = R.drawable.ic_info,
                        ),
                    )
            ),
        )
    }

    private fun isPackageInstalled(packageName: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(packageName, 0)
            }
            true
        } catch (_: Exception) {
            false
        }
    }
}
