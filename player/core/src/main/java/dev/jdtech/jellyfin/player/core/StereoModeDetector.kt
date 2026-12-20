package dev.jdtech.jellyfin.player.core

import java.util.Locale

object StereoModeDetector {
    enum class StereoMode {
        MONO,
        SIDE_BY_SIDE,
        TOP_BOTTOM,
        MULTIVIEW,
    }

    enum class StereoLayout(val extraKey: String, val label: String) {
        MONO("mono", "2D"),
        HALF_SBS("hsbs", "Half-SBS"),
        FULL_SBS("fsbs", "Full-SBS"),
        HALF_OU("hou", "Half-OU"),
        FULL_OU("fou", "Full-OU"),
        MULTIVIEW("multiview", "MV-HEVC"),
        ;

        val isSbs: Boolean get() = this == HALF_SBS || this == FULL_SBS
        val isOu: Boolean get() = this == HALF_OU || this == FULL_OU
        val isPacked3D: Boolean get() = isSbs || isOu

        companion object {
            fun fromExtra(raw: String?): StereoLayout? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "mono", "2d" -> MONO
                "hsbs", "halfsbs", "half_sbs", "half-sbs" -> HALF_SBS
                "fsbs", "fullsbs", "full_sbs", "full-sbs" -> FULL_SBS
                "hou", "htab", "halfou", "half_ou", "half-ou", "half_tab" -> HALF_OU
                "fou", "ftab", "fullou", "full_ou", "full-ou", "full_tab" -> FULL_OU
                "multiview", "mv-hevc", "mvhevc" -> MULTIVIEW
                else -> null
            }
        }
    }

    /**
     * Classifies [StereoLayout] from metadata and optional decoded video dimensions.
     *
     * Generic SBS/OU tags default to [StereoLayout.HALF_SBS]/[StereoLayout.HALF_OU] before decode
     * and re-evaluate once [frameWidth]/[frameHeight] arrive (`>= 2.6f` for `FULL_SBS` so `4:3`
     * FSBS at `2.67` is classified accurately, `<= 1.35f` for `FULL_OU` so `2.39:1` FOU at `1.20`
     * is classified accurately).
     */
    fun detectLayout(
        title: String?,
        video3DFormat: String?,
        sourceNames: List<String>,
        videoCodecs: List<String> = emptyList(),
        frameWidth: Int = 0,
        frameHeight: Int = 0,
        pixelWidthHeightRatio: Float = 1f,
    ): StereoLayout {
        val explicitFromFormat = parseExplicitLayoutToken(video3DFormat)
        if (explicitFromFormat != null) return explicitFromFormat

        val mode = detect(title, video3DFormat, sourceNames, videoCodecs)
        if (mode == StereoMode.MONO) return StereoLayout.MONO
        if (mode == StereoMode.MULTIVIEW) return StereoLayout.MULTIVIEW

        val haystack = buildString {
            append(video3DFormat.orEmpty())
            append(' ')
            append(title.orEmpty())
            append(' ')
            append(sourceNames.joinToString(" "))
        }.lowercase(Locale.ROOT)

        val aspect = if (frameWidth > 0 && frameHeight > 0 && pixelWidthHeightRatio > 0f) {
            (frameWidth.toFloat() * pixelWidthHeightRatio) / frameHeight.toFloat()
        } else {
            0f
        }

        return when (mode) {
            StereoMode.SIDE_BY_SIDE -> when {
                EXPLICIT_FULL_SBS_REGEX.containsMatchIn(haystack) -> StereoLayout.FULL_SBS
                EXPLICIT_HALF_SBS_REGEX.containsMatchIn(haystack) -> StereoLayout.HALF_SBS
                aspect >= 2.6f -> StereoLayout.FULL_SBS
                else -> StereoLayout.HALF_SBS
            }
            StereoMode.TOP_BOTTOM -> when {
                EXPLICIT_FULL_OU_REGEX.containsMatchIn(haystack) -> StereoLayout.FULL_OU
                EXPLICIT_HALF_OU_REGEX.containsMatchIn(haystack) -> StereoLayout.HALF_OU
                aspect > 0f && aspect <= 1.35f -> StereoLayout.FULL_OU
                else -> StereoLayout.HALF_OU
            }
            else -> StereoLayout.MONO
        }
    }

    private fun parseExplicitLayoutToken(raw: String?): StereoLayout? {
        if (raw.isNullOrBlank()) return null
        val lower = raw.trim().lowercase(Locale.ROOT)
        return when {
            MV_HEVC_REGEX.containsMatchIn(lower) -> StereoLayout.MULTIVIEW
            EXPLICIT_FULL_SBS_REGEX.containsMatchIn(lower) -> StereoLayout.FULL_SBS
            EXPLICIT_HALF_SBS_REGEX.containsMatchIn(lower) -> StereoLayout.HALF_SBS
            EXPLICIT_FULL_OU_REGEX.containsMatchIn(lower) -> StereoLayout.FULL_OU
            EXPLICIT_HALF_OU_REGEX.containsMatchIn(lower) -> StereoLayout.HALF_OU
            else -> StereoLayout.fromExtra(lower)
        }
    }

    fun detect(
        title: String?,
        video3DFormat: String?,
        sourceNames: List<String>,
        videoCodecs: List<String> = emptyList(),
    ): StereoMode {
        if (!video3DFormat.isNullOrBlank()) {
            val fmt = video3DFormat.lowercase(Locale.ROOT)
            when {
                MV_HEVC_REGEX.containsMatchIn(fmt) -> return StereoMode.MULTIVIEW
                EXPLICIT_TOP_BOTTOM_REGEX.containsMatchIn(fmt) || CONTEXTUAL_TOP_BOTTOM_REGEX.containsMatchIn(fmt) -> return StereoMode.TOP_BOTTOM
                EXPLICIT_SIDE_BY_SIDE_REGEX.containsMatchIn(fmt) || CONTEXTUAL_SIDE_BY_SIDE_REGEX.containsMatchIn(fmt) -> return StereoMode.SIDE_BY_SIDE
            }
        }

        val haystack =
            buildString {
                append(title.orEmpty())
                append(' ')
                append(sourceNames.joinToString(separator = " "))
            }.lowercase(Locale.ROOT)

        val hasHevcSignal =
            HEVC_REGEX.containsMatchIn(haystack) ||
                videoCodecs.any { codec ->
                    val normalized = codec.lowercase(Locale.ROOT)
                    normalized.contains("hevc") ||
                        normalized.contains("h265") ||
                        normalized.contains("h.265") ||
                        normalized.contains("x265")
                }

        val has3dTag = GENERIC_3D_REGEX.containsMatchIn(haystack)

        return when {
            // Android XR multiview playback is MV-HEVC-based. Legacy MVC/H.264 titles may
            // still carry "mvc" or generic "multiview" tags, but routing those into the
            // multiview surface mode renders only the primary eye on-device.
            MV_HEVC_REGEX.containsMatchIn(haystack) -> StereoMode.MULTIVIEW
            MULTIVIEW_REGEX.containsMatchIn(haystack) && hasHevcSignal -> StereoMode.MULTIVIEW
            EXPLICIT_TOP_BOTTOM_REGEX.containsMatchIn(haystack) ||
                (has3dTag && CONTEXTUAL_TOP_BOTTOM_REGEX.containsMatchIn(haystack)) -> StereoMode.TOP_BOTTOM
            EXPLICIT_SIDE_BY_SIDE_REGEX.containsMatchIn(haystack) ||
                (has3dTag && CONTEXTUAL_SIDE_BY_SIDE_REGEX.containsMatchIn(haystack)) -> StereoMode.SIDE_BY_SIDE
            else -> StereoMode.MONO
        }
    }
}

private val MV_HEVC_REGEX = Regex("""\b(mv-hevc|mvhevc|spatial(?:[\s.-]?video)?)\b""")
private val MULTIVIEW_REGEX = Regex("""\bmultiview\b""")
private val HEVC_REGEX = Regex("""\b(hevc|h265|h\.265|x265)\b""")
private val GENERIC_3D_REGEX = Regex("""\b3d\b""")

// Unambiguous 3D indicators (do not require explicit "3d" token)
private val EXPLICIT_SIDE_BY_SIDE_REGEX =
    Regex("""\b(hsbs|half[\s.-]?sbs|fsbs|full[\s.-]?sbs|side[\s.-]?by[\s.-]?side|side[\s.-]?and[\s.-]?side)\b""")

private val EXPLICIT_TOP_BOTTOM_REGEX =
    Regex("""\b(htab|half[\s.-]?tab|ftab|full[\s.-]?tab|hou|half[\s.-]?ou|fou|full[\s.-]?ou|top[\s.-]?bottom|top[\s.-]?and[\s.-]?bottom|over[\s.-]?under)\b""")

// Ambiguous short tokens (tab, ou, tb, sbs) that require a "3d" context tag or "3d-" prefix
private val CONTEXTUAL_SIDE_BY_SIDE_REGEX =
    Regex("""\b(3d[\s.-]?h?sbs|sbs)\b""")

private val CONTEXTUAL_TOP_BOTTOM_REGEX =
    Regex("""\b(3d[\s.-]?(tab|tb|ou)|tab|tb|ou)\b""")

private val EXPLICIT_FULL_SBS_REGEX =
    Regex("""\b(fsbs|full[\s._-]?sbs|full[\s._-]?side[\s._-]?by[\s._-]?side)\b""")

private val EXPLICIT_HALF_SBS_REGEX =
    Regex("""\b(hsbs|half[\s._-]?sbs|half[\s._-]?side[\s._-]?by[\s._-]?side)\b""")

private val EXPLICIT_FULL_OU_REGEX =
    Regex("""\b(fou|ftab|full[\s._-]?ou|full[\s._-]?tab|full[\s._-]?top[\s._-]?bottom|full[\s._-]?over[\s._-]?under)\b""")

private val EXPLICIT_HALF_OU_REGEX =
    Regex("""\b(hou|htab|half[\s._-]?ou|half[\s._-]?tab|half[\s._-]?top[\s._-]?bottom|half[\s._-]?over[\s._-]?under)\b""")

