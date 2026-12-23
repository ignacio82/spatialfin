package dev.jdtech.jellyfin.plugins.runtime.bridge

import dev.jdtech.jellyfin.plugins.contract.PluginConfig
import dev.jdtech.jellyfin.plugins.contract.PluginNetworkPolicy
import dev.jdtech.jellyfin.plugins.runtime.ActiveCallTracker
import dev.jdtech.jellyfin.plugins.runtime.JsRuntime
import dev.jdtech.jellyfin.plugins.runtime.PluginAuthVault
import dev.jdtech.jellyfin.plugins.runtime.PluginNetworkClientFactory
import dev.jdtech.jellyfin.plugins.runtime.PluginRepositoryImpl
import dev.jdtech.jellyfin.plugins.runtime.PluginRuntimeManager
import dev.jdtech.jellyfin.plugins.runtime.browser.HeadlessBrowserRunner
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Optional headless Browser bridge delegate plugged in by Slice 4 (`HeadlessBrowserRunner`).
 */
interface HeadlessBrowserBridgeDelegate {
    fun loadUrl(pluginId: String, allowUrls: List<String>, allowLanAccess: Boolean, url: String, optionsJson: String): String
    fun evaluateJs(pluginId: String, script: String): String
    fun close(pluginId: String)
}

@Singleton
internal class PluginBridgeBinder private constructor(
    private val networkClientFactory: PluginNetworkClientFactory,
    private val authVault: PluginAuthVault,
    private val pluginRepository: PluginRepositoryImpl,
    defaultBrowserDelegate: HeadlessBrowserBridgeDelegate?,
) : PluginRuntimeManager.BridgeBinder {
    @Inject
    constructor(
        networkClientFactory: PluginNetworkClientFactory,
        authVault: PluginAuthVault,
        pluginRepository: PluginRepositoryImpl,
        headlessBrowserRunner: HeadlessBrowserRunner,
    ) : this(
        networkClientFactory = networkClientFactory,
        authVault = authVault,
        pluginRepository = pluginRepository,
        defaultBrowserDelegate = headlessBrowserRunner,
    )

    internal constructor(
        networkClientFactory: PluginNetworkClientFactory,
        authVault: PluginAuthVault,
        pluginRepository: PluginRepositoryImpl,
    ) : this(
        networkClientFactory = networkClientFactory,
        authVault = authVault,
        pluginRepository = pluginRepository,
        defaultBrowserDelegate = null,
    )

    private val json = Json { encodeDefaults = true }

    @Volatile
    var headlessBrowserDelegate: HeadlessBrowserBridgeDelegate? = defaultBrowserDelegate

    override fun bind(
        runtime: JsRuntime,
        config: PluginConfig,
        userScope: String,
        policy: PluginNetworkPolicy,
        activeCallTracker: ActiveCallTracker,
        isTv: Boolean,
    ): AutoCloseable {
        val pluginId = config.id ?: "unknown"
        val httpBridge = RealHttpBridge(policy, networkClientFactory, activeCallTracker)
        val domBridge = RealDOMParserBridge()
        val utilBridge = RealUtilitiesBridge(pluginId)

        runtime.bindObject(
            "httpBridge",
            mapOf(
                "request" to { args ->
                    httpBridge.request(
                        method = args.getOrNull(0)?.toString() ?: "GET",
                        url = args.getOrNull(1)?.toString() ?: "",
                        headersJson = args.getOrNull(2)?.toString() ?: "{}",
                        body = args.getOrNull(3)?.toString(),
                        useAuth = (args.getOrNull(4) as? Boolean) == true,
                    )
                },
                "batchExecute" to { args ->
                    httpBridge.batchExecute(args.getOrNull(0)?.toString() ?: "[]")
                },
            ),
        )

        runtime.bindObject(
            "domParserBridge",
            mapOf(
                "parse" to { args ->
                    domBridge.parse(
                        args.getOrNull(0)?.toString().orEmpty(),
                        args.getOrNull(1)?.toString() ?: "text/html",
                    )
                },
                "querySelector" to { args -> domBridge.querySelector(args[0].toString(), args[1].toString()) },
                "querySelectorAllJson" to { args -> domBridge.querySelectorAllJson(args[0].toString(), args[1].toString()) },
                "getElementsByTagNameJson" to { args -> domBridge.getElementsByTagNameJson(args[0].toString(), args[1].toString()) },
                "getElementsByClassNameJson" to { args -> domBridge.getElementsByClassNameJson(args[0].toString(), args[1].toString()) },
                "getElementById" to { args -> domBridge.getElementById(args[0].toString(), args[1].toString()) },
                "getAttribute" to { args -> domBridge.getAttribute(args[0].toString(), args[1].toString()) },
                "getAttributesJson" to { args -> domBridge.getAttributesJson(args[0].toString()) },
                "getChildrenJson" to { args -> domBridge.getChildrenJson(args[0].toString()) },
                "getChildNodesJson" to { args -> domBridge.getChildNodesJson(args[0].toString()) },
                "getParent" to { args -> domBridge.getParent(args[0].toString()) },
                "getNextSibling" to { args -> domBridge.getNextSibling(args[0].toString()) },
                "getPreviousSibling" to { args -> domBridge.getPreviousSibling(args[0].toString()) },
                "getNextElementSibling" to { args -> domBridge.getNextElementSibling(args[0].toString()) },
                "getPreviousElementSibling" to { args -> domBridge.getPreviousElementSibling(args[0].toString()) },
                "getTagName" to { args -> domBridge.getTagName(args[0].toString()) },
                "getNodeName" to { args -> domBridge.getNodeName(args[0].toString()) },
                "getNodeType" to { args -> domBridge.getNodeType(args[0].toString()) },
                "getTextContent" to { args -> domBridge.getTextContent(args[0].toString()) },
                "getInnerHtml" to { args -> domBridge.getInnerHtml(args[0].toString()) },
                "getOuterHtml" to { args -> domBridge.getOuterHtml(args[0].toString()) },
                "closeHandle" to { args -> domBridge.closeHandle(args[0].toString()) },
            ),
        )

        runtime.bindObject(
            "utilitiesBridge",
            mapOf(
                "uuid" to { _ -> utilBridge.uuid() },
                "randomBytes" to { args -> utilBridge.randomBytes((args.getOrNull(0) as? Number)?.toInt() ?: 0) },
                "toBase64" to { args -> utilBridge.toBase64(coerceToIntArray(args.getOrNull(0))) },
                "fromBase64" to { args -> utilBridge.fromBase64(args.getOrNull(0)?.toString().orEmpty()) },
                "btoa" to { args -> utilBridge.btoa(args.getOrNull(0)?.toString().orEmpty()) },
                "atob" to { args -> utilBridge.atob(args.getOrNull(0)?.toString().orEmpty()) },
                "stringToBytes" to { args -> utilBridge.stringToBytes(args.getOrNull(0)?.toString().orEmpty()) },
                "bytesToString" to { args -> utilBridge.bytesToString(coerceToIntArray(args.getOrNull(0))) },
                "md5String" to { args -> utilBridge.md5String(args.getOrNull(0)?.toString().orEmpty()) },
                "sha1" to { args -> utilBridge.sha1(args.getOrNull(0)?.toString().orEmpty()) },
                "sha256" to { args -> utilBridge.sha256(args.getOrNull(0)?.toString().orEmpty()) },
                "hmacSha256" to { args ->
                    utilBridge.hmacSha256(
                        args.getOrNull(0)?.toString().orEmpty(),
                        args.getOrNull(1)?.toString().orEmpty(),
                    )
                },
                "log" to { args -> utilBridge.log(args.getOrNull(0)?.toString().orEmpty()) },
            ),
        )

        val supportedFeatures = if (isTv) {
            listOf("Http", "Utilities", "DOMParser")
        } else {
            listOf("Http", "Utilities", "DOMParser", "Browser")
        }

        runtime.bindObject(
            "bridgeMeta",
            mapOf(
                "supportedFeaturesJson" to { _ -> json.encodeToString(supportedFeatures) },
                "isLoggedIn" to { _ -> authVault.hasAuth(userScope, pluginId) },
                "hasPackage" to { args ->
                    val pkg = args.getOrNull(0)?.toString().orEmpty()
                    pkg in supportedFeatures
                },
                "getSettingsJson" to { _ -> json.encodeToString(pluginRepository.getPluginSettings(pluginId)) },
            ),
        )

        runtime.bindObject(
            "browserBridge",
            mapOf(
                "loadUrl" to { args ->
                    if (isTv) {
                        """{"errorCode":"BROWSER_UNSUPPORTED_ON_TV","errorMessage":"Headless Browser is unsupported on Android TV in v1"}"""
                    } else {
                        val delegate = headlessBrowserDelegate
                        if (delegate == null) {
                            """{"errorCode":"UNSUPPORTED_PACKAGE","errorMessage":"Headless Browser host is not attached"}"""
                        } else {
                            delegate.loadUrl(
                                pluginId = pluginId,
                                allowUrls = policy.allowUrls,
                                allowLanAccess = policy.allowLanAccess,
                                url = args.getOrNull(0)?.toString().orEmpty(),
                                optionsJson = args.getOrNull(1)?.toString() ?: "{}",
                            )
                        }
                    }
                },
                "evaluateJs" to { args ->
                    if (isTv) {
                        """{"errorCode":"BROWSER_UNSUPPORTED_ON_TV","errorMessage":"Headless Browser is unsupported on Android TV in v1"}"""
                    } else {
                        headlessBrowserDelegate?.evaluateJs(pluginId, args.getOrNull(0)?.toString().orEmpty())
                            ?: """{"errorCode":"UNSUPPORTED_PACKAGE","errorMessage":"Headless Browser host is not attached"}"""
                    }
                },
                "close" to { _ ->
                    headlessBrowserDelegate?.close(pluginId)
                    null
                },
            ),
        )

        return AutoCloseable {
            httpBridge.clearCookies()
            domBridge.close()
            headlessBrowserDelegate?.close(pluginId)
        }
    }

    private fun coerceToIntArray(raw: Any?): IntArray =
        when (raw) {
            is IntArray -> raw
            is ByteArray -> IntArray(raw.size) { raw[it].toInt() and 0xFF }
            is DoubleArray -> IntArray(raw.size) { raw[it].toInt() and 0xFF }
            is List<*> -> IntArray(raw.size) { ((raw[it] as? Number)?.toInt() ?: 0) and 0xFF }
            is Array<*> -> IntArray(raw.size) { ((raw[it] as? Number)?.toInt() ?: 0) and 0xFF }
            else -> IntArray(0)
        }
}
