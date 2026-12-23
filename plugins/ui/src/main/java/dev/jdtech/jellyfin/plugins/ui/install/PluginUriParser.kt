package dev.jdtech.jellyfin.plugins.ui.install

import dev.jdtech.jellyfin.plugins.contract.AuthHandoffQrData
import dev.jdtech.jellyfin.plugins.contract.InteractionMode
import java.net.URI
import java.net.URLDecoder

sealed interface ParsedPluginUri {
    data class ManifestInstall(
        val manifestUrl: String,
        val sourceScheme: String,
    ) : ParsedPluginUri

    data class AuthHandoff(
        val data: AuthHandoffQrData,
    ) : ParsedPluginUri

    data class Invalid(
        val reason: String,
    ) : ParsedPluginUri
}

/**
 * Pure parser for plugin installation and TV/XR auth-handoff URIs pasted by the user,
 * scanned via QR, or received via `spatialfin://plugin?url=...`.
 *
 * Note: `grayjay://plugin/...` is accepted ONLY from explicit in-app paste or QR scan —
 * SpatialFin NEVER registers a `grayjay://` `<intent-filter>` in `AndroidManifest.xml`.
 */
object PluginUriParser {
    private val HEX_TOKEN_REGEX = Regex("^[0-9a-fA-F]{32,128}$")
    private val B64URL_PIN_REGEX = Regex("^[A-Za-z0-9_-]{43}$")

    fun parse(rawInput: String): ParsedPluginUri {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return ParsedPluginUri.Invalid("URL cannot be empty")

        val lower = trimmed.lowercase()
        return when {
            lower.startsWith("grayjay://plugin/") -> {
                val inner = trimmed.substring("grayjay://plugin/".length).trim()
                val decoded = runCatching { URLDecoder.decode(inner, "UTF-8") }.getOrDefault(inner)
                validateManifestUrl(decoded, sourceScheme = "grayjay")
            }
            lower.startsWith("grayjay://plugin?") -> {
                val query = trimmed.substringAfter('?', "")
                val params = parseQueryParams(query)
                val targetUrl = params["url"]?.trim().orEmpty()
                if (targetUrl.isEmpty()) {
                    ParsedPluginUri.Invalid("Missing url parameter in grayjay://plugin link")
                } else {
                    validateManifestUrl(targetUrl, sourceScheme = "grayjay")
                }
            }
            lower.startsWith("spatialfin://plugin") -> {
                val query = trimmed.substringAfter('?', "")
                val params = parseQueryParams(query)
                val targetUrl = params["url"]?.trim().orEmpty()
                if (targetUrl.isEmpty()) {
                    ParsedPluginUri.Invalid("Missing url parameter in spatialfin://plugin deep link")
                } else {
                    validateManifestUrl(targetUrl, sourceScheme = "spatialfin")
                }
            }
            lower.startsWith("sfauth://v1") -> parseAuthHandoff(trimmed)
            lower.startsWith("https://") -> validateManifestUrl(trimmed, sourceScheme = "https")
            lower.startsWith("http://") -> ParsedPluginUri.Invalid("Only HTTPS plugin manifest URLs are supported")
            else -> ParsedPluginUri.Invalid("Unsupported URI scheme. Paste an https:// manifest URL or grayjay://plugin/ link.")
        }
    }

    /** Strictly parses `spatialfin://plugin?url=...` from an Android OS `ACTION_VIEW` intent. */
    fun parseOsDeepLink(rawUri: String?): String? {
        val trimmed = rawUri?.trim().orEmpty()
        if (!trimmed.startsWith("spatialfin://plugin", ignoreCase = true)) return null
        return when (val parsed = parse(trimmed)) {
            is ParsedPluginUri.ManifestInstall -> parsed.manifestUrl
            else -> null
        }
    }

    private fun validateManifestUrl(candidate: String, sourceScheme: String): ParsedPluginUri {
        val uri = runCatching { URI(candidate) }.getOrNull()
            ?: return ParsedPluginUri.Invalid("Malformed manifest URL")
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            return ParsedPluginUri.Invalid("Plugin manifest URL must use https://")
        }
        if (uri.host.isNullOrBlank()) {
            return ParsedPluginUri.Invalid("Plugin manifest URL must include a host")
        }
        if (!uri.userInfo.isNullOrBlank()) {
            return ParsedPluginUri.Invalid("Embedded credentials in URL are not allowed")
        }
        return ParsedPluginUri.ManifestInstall(manifestUrl = candidate, sourceScheme = sourceScheme)
    }

    private fun parseAuthHandoff(raw: String): ParsedPluginUri {
        val query = raw.substringAfter('?', "")
        val params = parseQueryParams(query)
        val ip = params["ip"]?.trim().orEmpty()
        val port = params["port"]?.trim()?.toIntOrNull() ?: 0
        val pin = params["pin"]?.trim().orEmpty()
        val token = params["token"]?.trim().orEmpty()
        val pluginId = params["plugin"]?.trim().orEmpty()
        val mode = when (params["mode"]?.trim()?.uppercase()) {
            "CAPTCHA" -> InteractionMode.CAPTCHA
            else -> InteractionMode.LOGIN
        }

        if (ip.isEmpty() || port !in 1024..65535) {
            return ParsedPluginUri.Invalid("Invalid LAN host or port in auth handoff QR")
        }
        if (!B64URL_PIN_REGEX.matches(pin)) {
            return ParsedPluginUri.Invalid("Invalid TLS SPKI pin in auth handoff QR")
        }
        if (!HEX_TOKEN_REGEX.matches(token)) {
            return ParsedPluginUri.Invalid("Invalid handoff token in auth handoff QR")
        }
        if (pluginId.isEmpty()) {
            return ParsedPluginUri.Invalid("Missing plugin ID in auth handoff QR")
        }

        return ParsedPluginUri.AuthHandoff(
            AuthHandoffQrData(
                ip = ip,
                port = port,
                spkiPinSha256B64Url = pin,
                tokenHex = token,
                pluginId = pluginId,
                mode = mode,
            ),
        )
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = runCatching { URLDecoder.decode(pair.substring(0, eq), "UTF-8") }.getOrDefault(pair.substring(0, eq))
            val v = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrDefault(pair.substring(eq + 1))
            out[k] = v
        }
        return out
    }
}
