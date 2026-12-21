package dev.jdtech.jellyfin.player.local.presentation

import android.app.Application
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import dev.jdtech.jellyfin.models.SpatialFinMediaStream
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.local.domain.pairedStream
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.XrProcessPreferenceBridge
import dev.jdtech.jellyfin.settings.language.LanguageCatalog
import dev.jdtech.jellyfin.settings.language.SeriesLanguageOverride
import org.jellyfin.sdk.model.api.MediaStreamType
import timber.log.Timber

/**
 * Track-selection + smart language logic lifted out of PlayerViewModel.
 *
 * Owns the auto-selection dedupe cursor (`lastAutoLanguageSelectionMediaId`), applies
 * the anime / spoken-language / series-override ranking that picks audio and subtitle
 * tracks, and drives manual `switchToTrack` edits. The host forwards `visualSubtitlesEnabled`
 * writes back into the ViewModel's UiState.
 */
internal class PlayerTrackSelector(
    private val application: Application,
    private val appPreferences: AppPreferences,
    private val host: Host,
    private val xrProcessPreferenceBridge: XrProcessPreferenceBridge = XrProcessPreferenceBridge.NoOp,
) {

    interface Host {
        val player: Player
        val currentMediaSourceStreams: List<SpatialFinMediaStream>
            get() = emptyList()
        fun currentPlayerItem(): PlayerItem?
        fun setVisualSubtitlesEnabled(enabled: Boolean)
    }

    private var lastAutoLanguageSelectionMediaId: String? = null
    private var requestedAudioStreamIndex: Int? = null
    private var requestedSubtitleStreamIndex: Int? = null
    private var requestedSubtitlesDisabled: Boolean = false

    fun setRequestedTracks(
        audioStreamIndex: Int?,
        subtitleStreamIndex: Int?,
        subtitlesDisabled: Boolean = false,
    ) {
        requestedAudioStreamIndex = audioStreamIndex
        requestedSubtitleStreamIndex = subtitleStreamIndex
        requestedSubtitlesDisabled = subtitlesDisabled
    }

    /** Called from `onMediaItemTransition` so the next track apply pass re-runs smart selection. */
    fun resetAutoSelection() {
        lastAutoLanguageSelectionMediaId = null
    }

    fun applySmart() {
        val player = host.player
        val mediaId = player.currentMediaItem?.mediaId ?: return
        if (lastAutoLanguageSelectionMediaId == mediaId) return

        val spokenLanguages = appPreferences.getSmartSpokenLanguageCodes(application)
        val currentItem = host.currentPlayerItem() ?: return
        val seriesOverride = host.currentPlayerItem()?.seriesId?.let {
            xrProcessPreferenceBridge.getSeriesLanguageOverride(it.toString())
                ?: appPreferences.getSeriesLanguageOverride(it.toString())
        }
        val audioGroups =
            player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO && it.isSupported }
        if (audioGroups.isEmpty()) return
        val subtitleGroups =
            player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }

        // Sideloaded subtitle tracks arrive in a separate onTracksChanged callback after audio
        // tracks. If the item has declared external subtitles but none have appeared in the player
        // yet, skip and let the next onTracksChanged call retry rather than locking the dedup with
        // no subtitle tracks available — which would permanently suppress smart auto-enable.
        if (subtitleGroups.isEmpty() && currentItem.externalSubtitles.isNotEmpty()) return

        val isAnime =
            currentItem.genres.any { genre -> genre.contains("anime", ignoreCase = true) } ||
                (
                    audioGroups.any { group -> groupMatchesLanguage(group, "jpn") } &&
                        (currentItem.genres.any { genre -> genre.contains("animation", ignoreCase = true) } ||
                        subtitleGroups.any { group ->
                            val mime = group.getTrackFormat(0).sampleMimeType.orEmpty()
                            mime == "text/x-ssa" || mime == MimeTypes.TEXT_SSA
                        })
                )
        val preferredAudioForContent =
            if (isAnime) {
                appPreferences.getValue(appPreferences.animeAudioLanguage)
            } else {
                appPreferences.getValue(appPreferences.nonAnimeAudioLanguage)
                    ?: appPreferences.getValue(appPreferences.preferredAudioLanguage)
            }
        val preferredSubtitleForContent =
            if (isAnime) {
                appPreferences.getValue(appPreferences.animeSubtitleLanguage)
                    ?: appPreferences.getValue(appPreferences.preferredSubtitleLanguage)
            } else {
                appPreferences.getValue(appPreferences.nonAnimeSubtitleLanguage)
                    ?: appPreferences.getValue(appPreferences.preferredSubtitleLanguage)
            }
        val defaultSubtitleDisabled = !isAnime && appPreferences.getValue(appPreferences.nonAnimeSubtitleDisabled)

        val inferredOriginalAudio = inferOriginalAudioLanguage(audioGroups, spokenLanguages)
        val seriesOverrideAudio = seriesOverride?.audioLanguageCode
        val seriesOverrideAudioSignature = seriesOverride?.audioTrackSignature

        val requestedAudioGroup = if (requestedAudioStreamIndex != null) {
            audioGroups.firstOrNull { group ->
                matchingMediaStream(group)?.index == requestedAudioStreamIndex
            } ?: audioGroups.getOrNull(
                host.currentMediaSourceStreams.filter { it.type == MediaStreamType.AUDIO }
                    .indexOfFirst { it.index == requestedAudioStreamIndex }
            )
        } else null

        val selectedAudioGroup = requestedAudioGroup ?: when {
            seriesOverrideAudioSignature != null ->
                audioGroups.firstOrNull { group ->
                    audioTrackSignature(group) == seriesOverrideAudioSignature
                } ?: audioGroups.firstOrNull {
                    seriesOverrideAudio != null && groupMatchesLanguage(it, seriesOverrideAudio)
                } ?: audioGroups.first()
            seriesOverrideAudio != null ->
                audioGroups.firstOrNull {
                    groupMatchesLanguage(it, seriesOverrideAudio)
                } ?: audioGroups.first()
            !preferredAudioForContent.isNullOrBlank() ->
                audioGroups.firstOrNull {
                    groupMatchesLanguage(it, preferredAudioForContent)
                } ?: audioGroups.first()
            appPreferences.getValue(appPreferences.smartPreferOriginalAudio) &&
                inferredOriginalAudio != null -> {
                audioGroups.firstOrNull {
                    groupMatchesLanguage(it, inferredOriginalAudio)
                } ?: audioGroups.first()
            }
            else ->
                spokenLanguages.firstNotNullOfOrNull { preferredCode ->
                    audioGroups.firstOrNull { group ->
                        groupMatchesLanguage(group, preferredCode)
                    }
                } ?: audioGroups.first()
        }

        val selectedAudioLanguage = groupPrimaryLanguage(selectedAudioGroup)
        val audioUnderstood =
            if (selectedAudioLanguage == null) {
                // No language tag on the audio track. Defaulting to false would flip the fallback
                // branch to "force-on spoken-language subs" for untagged English dubs, which is
                // the opposite of what a user who has "subs off by default" set actually wants.
                true
            } else {
                spokenLanguages.any { preferredCode ->
                    LanguageCatalog.matches(application, selectedAudioLanguage, preferredCode)
                }
            }

        val seriesOverrideSubtitle = seriesOverride?.subtitleLanguageCode
        val seriesOverrideSubtitleSignature = seriesOverride?.subtitleTrackSignature

        val requestedSubtitleGroup = if (requestedSubtitleStreamIndex != null) {
            subtitleGroups.firstOrNull { group ->
                matchingMediaStream(group)?.index == requestedSubtitleStreamIndex
            } ?: subtitleGroups.getOrNull(
                host.currentMediaSourceStreams.filter { it.type == MediaStreamType.SUBTITLE }
                    .indexOfFirst { it.index == requestedSubtitleStreamIndex }
            )
        } else null

        var selectedSubtitleGroup =
            if (requestedSubtitlesDisabled) {
                null
            } else if (requestedSubtitleGroup != null) {
                requestedSubtitleGroup
            } else if (seriesOverride?.subtitlesEnabled == false) {
                null
            } else if (seriesOverrideSubtitleSignature != null) {
                // Explicit user pick by signature — respect even a forced/signs track.
                subtitleGroups.firstOrNull { group ->
                    subtitleTrackSignature(group) == seriesOverrideSubtitleSignature
                } ?: autoPickDialogueSubtitle(subtitleGroups, seriesOverrideSubtitle)
            } else if (seriesOverrideSubtitle != null) {
                autoPickDialogueSubtitle(subtitleGroups, seriesOverrideSubtitle)
            } else if (defaultSubtitleDisabled && audioUnderstood) {
                null
            } else if (!preferredSubtitleForContent.isNullOrBlank()) {
                autoPickDialogueSubtitle(subtitleGroups, preferredSubtitleForContent)
                    ?.takeIf { !audioUnderstood || isAnime }
            } else if (audioUnderstood) {
                null
            } else {
                spokenLanguages.firstNotNullOfOrNull { preferredCode ->
                    autoPickDialogueSubtitle(subtitleGroups, preferredCode)
                }
            }

        // If we want subtitles because the audio is foreign or it's anime, but couldn't find a language match,
        // fall back to a default or single available track rather than silently disabling subtitles.
        if (selectedSubtitleGroup == null && !requestedSubtitlesDisabled && requestedSubtitleStreamIndex == null && (!audioUnderstood || isAnime) && seriesOverride?.subtitlesEnabled != false) {
            selectedSubtitleGroup = subtitleGroups.firstOrNull { (it.getTrackFormat(0).selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0 }
                ?: subtitleGroups.takeIf { it.size == 1 }?.firstOrNull()
        }

        // The viewer understands the audio, so full dialogue subtitles stay off — but a forced /
        // signs-only track in that SAME language only renders during the foreign-language portions
        // of the show (e.g. an otherwise-English show with occasional Spanish scenes). Enabling it
        // translates just those parts without subtitling the whole conversation. Respect explicit
        // per-series disables and manual signature picks, and skip if the user opted out.
        if (
            selectedSubtitleGroup == null &&
            !requestedSubtitlesDisabled &&
            requestedSubtitleStreamIndex == null &&
            audioUnderstood &&
            seriesOverride?.subtitlesEnabled != false &&
            seriesOverrideSubtitleSignature == null &&
            appPreferences.getValue(appPreferences.smartForcedSubtitles)
        ) {
            selectedSubtitleGroup = autoPickForcedSubtitle(
                groups = subtitleGroups,
                audioLanguageCode = selectedAudioLanguage,
                spokenLanguageCodes = spokenLanguages,
            )
        }

        val keepAudioDisabled =
            player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_AUDIO)
        val builder = player.trackSelectionParameters
            .buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .apply {
                if (!keepAudioDisabled) {
                    clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                    setOverrideForType(
                        TrackSelectionOverride(selectedAudioGroup.mediaTrackGroup, 0),
                    )
                    setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                }
            }

        if (selectedSubtitleGroup != null) {
            host.setVisualSubtitlesEnabled(true)
            builder
                .setOverrideForType(
                    TrackSelectionOverride(selectedSubtitleGroup.mediaTrackGroup, 0),
                )
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setIgnoredTextSelectionFlags(0)
        } else {
            host.setVisualSubtitlesEnabled(false)
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        }

        if (requestedAudioGroup != null) {
            persistSeriesLanguageOverride(
                trackType = C.TRACK_TYPE_AUDIO,
                languageCode = selectedAudioLanguage,
                trackSignature = audioTrackSignature(selectedAudioGroup),
                enabled = true,
            )
        }
        if (requestedSubtitlesDisabled) {
            persistSeriesLanguageOverride(
                trackType = C.TRACK_TYPE_TEXT,
                languageCode = null,
                trackSignature = null,
                enabled = false,
            )
        } else if (requestedSubtitleGroup != null) {
            persistSeriesLanguageOverride(
                trackType = C.TRACK_TYPE_TEXT,
                languageCode = groupPrimaryLanguage(requestedSubtitleGroup),
                trackSignature = subtitleTrackSignature(requestedSubtitleGroup),
                enabled = true,
            )
        }

        player.trackSelectionParameters = builder.build()
        lastAutoLanguageSelectionMediaId = mediaId

        val wasRequestedAudio = requestedAudioStreamIndex
        val wasRequestedSub = requestedSubtitleStreamIndex
        val wasRequestedDisabled = requestedSubtitlesDisabled

        requestedAudioStreamIndex = null
        requestedSubtitleStreamIndex = null
        requestedSubtitlesDisabled = false

        Timber.i(
            "Smart language track apply: mediaId=%s requestedAudio=%s requestedSub=%s requestedSubDisabled=%b selectedAudio=%s (lang=%s) selectedSubtitle=%s (disabled=%b)",
            mediaId,
            wasRequestedAudio,
            wasRequestedSub,
            wasRequestedDisabled,
            audioTrackSignature(selectedAudioGroup),
            selectedAudioLanguage,
            selectedSubtitleGroup?.let(::subtitleTrackSignature),
            selectedSubtitleGroup == null,
        )
    }

    fun switchToTrack(trackType: @C.TrackType Int, index: Int) {
        val player = host.player
        val groups = player.currentTracks.groups.filter { it.type == trackType && (trackType == C.TRACK_TYPE_TEXT || it.isSupported) }

        if (trackType == C.TRACK_TYPE_TEXT) {
            host.setVisualSubtitlesEnabled(index != -1)
        }

        if (index == -1) {
            player.trackSelectionParameters =
                player.trackSelectionParameters
                    .buildUpon()
                    .clearOverridesOfType(trackType)
                    .setTrackTypeDisabled(trackType, true)
                    .build()
            persistSeriesLanguageOverride(
                trackType = trackType,
                languageCode = null,
                trackSignature = null,
                enabled = false,
            )
        } else {
            val selectedGroup = groups[index]
            val selectedLanguage = groupPrimaryLanguage(selectedGroup)
            player.trackSelectionParameters =
                player.trackSelectionParameters
                    .buildUpon()
                    .clearOverridesOfType(trackType)
                    .setOverrideForType(
                        TrackSelectionOverride(selectedGroup.mediaTrackGroup, 0),
                    )
                    .setTrackTypeDisabled(trackType, false)
                    .apply {
                        if (trackType == C.TRACK_TYPE_TEXT) {
                            setIgnoredTextSelectionFlags(0)
                        }
                    }
                    .build()

            if (trackType == C.TRACK_TYPE_AUDIO) {
                persistSeriesLanguageOverride(
                    trackType = trackType,
                    languageCode = selectedLanguage,
                    trackSignature = audioTrackSignature(selectedGroup),
                    enabled = true,
                )
                maybeEnableSubtitleForManualAudioSelection(selectedLanguage)
            } else {
                persistSeriesLanguageOverride(
                    trackType = trackType,
                    languageCode = selectedLanguage,
                    trackSignature = subtitleTrackSignature(selectedGroup),
                    enabled = true,
                )
            }
        }
    }

    private fun maybeEnableSubtitleForManualAudioSelection(audioLanguageCode: String?) {
        val normalizedAudio = LanguageCatalog.normalize(application, audioLanguageCode) ?: return
        val spokenLanguages = appPreferences.getSmartSpokenLanguageCodes(application)
        val audioUnderstood =
            spokenLanguages.any { preferred ->
                LanguageCatalog.matches(application, normalizedAudio, preferred)
            }
        if (audioUnderstood) return

        val player = host.player
        val subtitleGroups =
            player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val selectedSubtitleGroup =
            spokenLanguages.firstNotNullOfOrNull { preferredCode ->
                autoPickDialogueSubtitle(subtitleGroups, preferredCode)
            } ?: return

        val subtitleLanguage = groupPrimaryLanguage(selectedSubtitleGroup)
        player.trackSelectionParameters =
            player.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setIgnoredTextSelectionFlags(0)
                .setOverrideForType(
                    TrackSelectionOverride(selectedSubtitleGroup.mediaTrackGroup, 0)
                )
                .build()

        persistSeriesLanguageOverride(
            trackType = C.TRACK_TYPE_TEXT,
            languageCode = subtitleLanguage,
            trackSignature = subtitleTrackSignature(selectedSubtitleGroup),
            enabled = true,
        )
        Timber.d(
            "Enabled spoken-language subtitles after manual audio switch audio=%s subtitle=%s",
            normalizedAudio,
            subtitleLanguage,
        )
    }

    private fun inferOriginalAudioLanguage(
        audioGroups: List<Tracks.Group>,
        spokenLanguages: List<String>,
    ): String? {
        val availableLanguages = audioGroups.mapNotNull { groupPrimaryLanguage(it) }.distinct()
        if (availableLanguages.isEmpty()) return null
        if (availableLanguages.size == 1) return availableLanguages.first()

        return availableLanguages.firstOrNull { available ->
            spokenLanguages.none { preferred ->
                LanguageCatalog.matches(application, available, preferred)
            }
        } ?: availableLanguages.first()
    }

    /**
     * Jellyfin's metadata for [group], when it can be attributed with
     * confidence. See [pairedStream] — during a transcode the player's track
     * list and the source's stream list do not correspond, and guessing there
     * would mislabel the one delivered track.
     */
    private fun matchingMediaStream(group: Tracks.Group): SpatialFinMediaStream? =
        group.pairedStream(
            allGroups = host.player.currentTracks.groups.filter { it.type == group.type },
            mediaStreams = host.currentMediaSourceStreams,
        )

    private fun groupPrimaryLanguage(group: Tracks.Group?): String? {
        if (group == null) return null
        val fromFormat = (0 until group.length)
            .mapNotNull { index ->
                val format = group.getTrackFormat(index)
                LanguageCatalog.normalize(
                    application,
                    format.language?.takeUnless { it.equals("und", ignoreCase = true) } ?: format.label,
                )
            }
            .firstOrNull()
        if (fromFormat != null) return fromFormat

        val stream = matchingMediaStream(group) ?: return null
        val streamCandidate = stream.language.takeUnless { it.isBlank() || it.equals("und", ignoreCase = true) }
            ?: stream.title.takeIf { it.isNotBlank() }
            ?: stream.displayTitle?.takeIf { it.isNotBlank() }
        return LanguageCatalog.normalize(application, streamCandidate)
    }

    private fun groupMatchesLanguage(group: Tracks.Group, languageCode: String): Boolean {
        val formatMatch = (0 until group.length).any { index ->
            val format = group.getTrackFormat(index)
            LanguageCatalog.matches(application, format.language, languageCode) ||
                LanguageCatalog.matches(application, format.label, languageCode)
        }
        if (formatMatch) return true

        val stream = matchingMediaStream(group) ?: return false
        return LanguageCatalog.matches(application, stream.language, languageCode) ||
            LanguageCatalog.matches(application, stream.title, languageCode) ||
            LanguageCatalog.matches(application, stream.displayTitle, languageCode)
    }

    private fun persistSeriesLanguageOverride(
        trackType: @C.TrackType Int,
        languageCode: String?,
        trackSignature: String?,
        enabled: Boolean,
    ) {
        val currentItem = host.currentPlayerItem() ?: return
        if (!currentItem.contentSource.persistsLanguageOverrides) return
        val seriesId = currentItem.seriesId?.toString() ?: return
        val existingOverride =
            xrProcessPreferenceBridge.getSeriesLanguageOverride(seriesId)
                ?: appPreferences.getSeriesLanguageOverride(seriesId)
                ?: SeriesLanguageOverride()
        val updatedOverride =
            when (trackType) {
                C.TRACK_TYPE_AUDIO ->
                    existingOverride.copy(
                        audioLanguageCode = if (enabled) languageCode else null,
                        audioTrackSignature = if (enabled) trackSignature else null,
                    )
                C.TRACK_TYPE_TEXT ->
                    existingOverride.copy(
                        subtitleLanguageCode = if (enabled) languageCode else null,
                        subtitleTrackSignature = if (enabled) trackSignature else null,
                        subtitlesEnabled = enabled,
                    )
                else -> existingOverride
            }

        xrProcessPreferenceBridge.setSeriesLanguageOverride(seriesId, updatedOverride)
        if (appPreferences.isMainProcess && xrProcessPreferenceBridge === XrProcessPreferenceBridge.NoOp) {
            appPreferences.setSeriesLanguageOverride(seriesId, updatedOverride)
        }
        Timber.d("Saved series language override seriesId=%s override=%s", seriesId, updatedOverride)
    }

    private fun subtitleTrackSignature(group: Tracks.Group): String {
        val format = group.getTrackFormat(0)
        val stream = matchingMediaStream(group)
        val language = format.language?.takeUnless { it.isBlank() || it.equals("und", ignoreCase = true) }
            ?: stream?.language?.takeUnless { it.isBlank() || it.equals("und", ignoreCase = true) }
        val label = format.label?.takeIf { it.isNotBlank() }
            ?: stream?.title?.takeIf { it.isNotBlank() }
            ?: stream?.displayTitle
        return PlayerTrackSignatures.subtitle(
            language = language,
            label = label,
            roleFlags = format.roleFlags,
            selectionFlags = format.selectionFlags,
            mimeType = format.sampleMimeType ?: stream?.codec,
        )
    }

    private fun audioTrackSignature(group: Tracks.Group): String {
        val format = group.getTrackFormat(0)
        val stream = matchingMediaStream(group)
        val language = format.language?.takeUnless { it.isBlank() || it.equals("und", ignoreCase = true) }
            ?: stream?.language?.takeUnless { it.isBlank() || it.equals("und", ignoreCase = true) }
        val label = format.label?.takeIf { it.isNotBlank() }
            ?: stream?.title?.takeIf { it.isNotBlank() }
            ?: stream?.displayTitle
        return PlayerTrackSignatures.audio(
            language = language,
            label = label,
            roleFlags = format.roleFlags,
            selectionFlags = format.selectionFlags,
            mimeType = format.sampleMimeType ?: stream?.codec,
            codecs = format.codecs ?: stream?.codec,
        )
    }

    /**
     * Automatic dialogue-subtitle picker: finds the best full-dialogue subtitle group for
     * [preferredLanguageCode], excluding forced / signs-only tracks.
     *
     * Forced tracks (and similar "Signs & Songs" tracks) only contain translations of
     * on-screen text and a handful of karaoke / title events — they're useless to a viewer
     * who doesn't speak the audio language. Auto-selecting one would leave most of the
     * dialogue un-subtitled. This helper hard-filters those tracks out so the smart
     * selector never lands on them, and only falls back to scoring via [scoreSubtitleGroup]
     * for tiebreaking among full tracks (e.g. "Full Dialogue" vs "SDH").
     *
     * Returns null if [preferredLanguageCode] is null/blank or if no non-forced track
     * matches — the caller is expected to leave subtitles off in that case rather than
     * surprise the user with signs-only output. Manual picks via [switchToTrack] and
     * explicit signature restores stay free to select a forced track.
     */
    private fun autoPickDialogueSubtitle(
        groups: List<Tracks.Group>,
        preferredLanguageCode: String?,
    ): Tracks.Group? {
        if (preferredLanguageCode.isNullOrBlank()) return null
        val matches = groups.filter { groupMatchesLanguage(it, preferredLanguageCode) }
        val dialogMatches = matches.filter { !PlayerTrackHeuristics.isForcedOrSignsOnly(it) }
        return (dialogMatches.takeIf { it.isNotEmpty() } ?: matches)
            .maxByOrNull { scoreSubtitleGroup(it, preferredLanguageCode = preferredLanguageCode) }
    }

    /**
     * Picks the best forced / signs-only subtitle track in [audioLanguageCode], any of [spokenLanguageCodes],
     * or an untagged forced track (the language the viewer already understands).
     * Unlike [autoPickDialogueSubtitle], this *only* considers forced/signs tracks — a full dialogue
     * track in an understood language would needlessly subtitle speech the viewer can already follow.
     * Used to translate foreign-language portions of an otherwise-understood show (e.g. a Spanish scene
     * in an English series, or foreign dialogue).
     */
    private fun autoPickForcedSubtitle(
        groups: List<Tracks.Group>,
        audioLanguageCode: String?,
        spokenLanguageCodes: List<String>,
    ): Tracks.Group? {
        val forcedGroups = groups.filter { PlayerTrackHeuristics.isForcedOrSignsOnly(it) }
        if (forcedGroups.isEmpty()) return null

        val targetLanguages = (listOfNotNull(audioLanguageCode) + spokenLanguageCodes)
            .filter { it.isNotBlank() }
            .distinct()

        if (targetLanguages.isNotEmpty()) {
            for (targetLang in targetLanguages) {
                val matched = forcedGroups.filter { groupMatchesLanguage(it, targetLang) }
                if (matched.isNotEmpty()) {
                    return matched.maxByOrNull { PlayerTrackHeuristics.forcedSubtitlePriority(it) }
                }
            }
        }

        return forcedGroups
            .filter { group ->
                val lang = groupPrimaryLanguage(group)
                lang.isNullOrBlank() || lang.equals("und", ignoreCase = true)
            }
            .maxByOrNull { PlayerTrackHeuristics.forcedSubtitlePriority(it) }
    }

    private fun scoreSubtitleGroup(
        group: Tracks.Group,
        preferredLanguageCode: String?,
    ): Int {
        val format = group.getTrackFormat(0)
        val stream = matchingMediaStream(group)
        val label = (format.label?.takeIf { it.isNotBlank() } ?: stream?.title ?: stream?.displayTitle).orEmpty().lowercase()
        var score = 0

        if (preferredLanguageCode != null && groupMatchesLanguage(group, preferredLanguageCode)) {
            score += 100
        }
        if (label.contains("full") || label.contains("dialog")) {
            score += 35
        }
        if (label.contains("default")) {
            score += 30
        }
        if ((format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0 || stream?.displayTitle?.contains("Default", ignoreCase = true) == true) {
            score += 25
        }
        if ((format.selectionFlags and C.SELECTION_FLAG_FORCED) != 0 || stream?.displayTitle?.contains("Forced", ignoreCase = true) == true) {
            score -= 40
        }
        if (label.contains("sign") || label.contains("song")) {
            score -= 60
        }
        if (label.contains("forced")) {
            score -= 50
        }
        if (label.contains("sdh") || label.contains("cc")) {
            score -= 15
        }
        return score
    }
}
