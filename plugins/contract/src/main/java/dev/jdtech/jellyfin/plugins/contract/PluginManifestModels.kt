package dev.jdtech.jellyfin.plugins.contract

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Clean-room plugin manifest and configuration DTOs.
 *
 * NOTE: Keep all `@Serializable` classes free of named companion objects per
 * `data/proguard-rules.pro` (R8 only keeps default `Companion` serializer accessors).
 */
@Serializable
data class PluginConfig(
    val id: String? = null,
    val name: String? = null,
    val author: String? = null,
    val authorUrl: String? = null,
    val description: String? = null,
    val version: Int = 0,
    val iconUrl: String? = null,
    val sourceUrl: String? = null,
    val repositoryUrl: String? = null,
    val websiteUrl: String? = null,
    val scriptUrl: String? = null,
    val scriptSignature: String? = null,
    val scriptPublicKey: String? = null,
    val minEngineVersion: Int = 0,
    val allowUrls: List<String> = emptyList(),
    val allowEval: Boolean = false,
    val packages: List<String> = emptyList(),
    val packagesOptional: List<String> = emptyList(),
    val constants: Map<String, JsonElement> = emptyMap(),
    val authentication: PluginAuthConfig? = null,
    val captcha: PluginCaptchaConfig? = null,
    val capabilities: List<String> = emptyList(),
    val presentation: String? = null,
    val projection: String? = null,
    val stereoMode: String? = null,
    val homeRows: List<PluginHomeRow> = emptyList(),
    val homeRowTemplates: List<PluginHomeRowTemplate> = emptyList(),
    val settings: List<PluginSetting> = emptyList(),
)

@Serializable
data class PluginAuthConfig(
    val loginUrl: String = "",
    val completionUrl: String? = null,
    val userAgent: String? = null,
    val loginButton: String? = null,
    val headersToFind: List<String> = emptyList(),
    val cookiesToFind: List<String> = emptyList(),
    val cookiesExclHttpOnly: Boolean = false,
    val domainHeadersToFind: Map<String, List<String>> = emptyMap(),
    val allowedDomains: List<String> = emptyList(),
)

@Serializable
data class PluginCaptchaConfig(
    val url: String = "",
    val completionUrl: String? = null,
    val userAgent: String? = null,
    val cookiesToFind: List<String> = emptyList(),
    val headersToFind: List<String> = emptyList(),
    val domainHeadersToFind: Map<String, List<String>> = emptyMap(),
    val cookiesExclHttpOnly: Boolean = false,
)

@Serializable
data class PluginHomeRow(
    val id: String,
    val name: String,
    val description: String? = null,
    val type: String? = null,
    val presentation: String? = null,
    val defaultEnabled: Boolean = true,
    val options: JsonElement? = null,
)

@Serializable
data class PluginHomeRowTemplate(
    val id: String,
    val name: String,
    val description: String? = null,
    val type: String,
    val namePrefix: String? = null,
    val fields: List<PluginHomeRowField> = emptyList(),
)

@Serializable
data class PluginHomeRowField(
    val id: String,
    val name: String,
    val description: String? = null,
    val type: String = "text",
    val default: String? = null,
    val required: Boolean = true,
)

@Serializable
data class PluginSetting(
    val variable: String? = null,
    val name: String? = null,
    val type: String? = null,
    val default: String? = null,
    val description: String? = null,
    val warningDialog: String? = null,
    val dependency: String? = null,
    val options: JsonElement? = null,
)
