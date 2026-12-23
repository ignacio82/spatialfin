package dev.jdtech.jellyfin.plugins.runtime

import android.content.Context
import android.content.pm.PackageManager
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.jdtech.jellyfin.plugins.contract.PluginConfig
import dev.jdtech.jellyfin.plugins.contract.PluginErrorCode
import dev.jdtech.jellyfin.plugins.contract.PluginNetworkPolicy
import dev.jdtech.jellyfin.plugins.contract.PluginRuntimeException
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.spatialfin.unified.applock.AppLockManager
import dev.spatialfin.unified.applock.AppLockObserver
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber

/**
 * `:main`-only persistent QuickJS LRU actor pool.
 *
 * - Max `2` runtimes on Android TV (`DeviceClass.TV`), max `4` on Phone/Beam/XR.
 * - Reference-counted pinning strictly for active `PlaybackTracker` + single focused Browse/Channel/Playlist
 *   screen (never Home/Search/URL fan-out).
 * - Natural `saveState()` checkpoints (`enable()`, auth/settings updates, `ON_STOP` before App Lock
 *   zeroes DEK, `120 s` idle / LRU eviction / `TRIM_MEMORY`), skipping JS `saveState()` on `AppLock.LOCKED` or aborts.
 * - Selective 3-consecutive-fault circuit breaker (untrusted JS/native faults only).
 */
@Singleton
class PluginRuntimeManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val appPreferences: AppPreferences,
    private val appLockObserver: AppLockObserver,
    private val pluginRepository: PluginRepositoryImpl,
    private val authVault: PluginAuthVault,
    private val networkClientFactory: PluginNetworkClientFactory,
) {
    init {
        check(appPreferences.isMainProcess) {
            "PluginRuntimeManager must only be instantiated in the :main process"
        }
    }

    internal interface BridgeBinder {
        fun bind(
            runtime: JsRuntime,
            config: PluginConfig,
            userScope: String,
            policy: PluginNetworkPolicy,
            activeCallTracker: ActiveCallTracker,
            isTv: Boolean,
        ): AutoCloseable?
    }

    internal var bridgeBinder: BridgeBinder? = null
    internal var isTvOverride: Boolean? = null

    private val isTvDevice: Boolean
        get() = isTvOverride ?: context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

    val maxPoolSize: Int
        get() = if (isTvDevice) 2 else 4

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val poolMutex = Mutex()
    private val epochCounter = AtomicLong(1L)

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    internal class ManagedRuntime(
        val key: String,
        val userScope: String,
        val pluginId: String,
        val config: PluginConfig,
        val runtime: JsRuntime,
        val activeCallTracker: ActiveCallTracker,
        val bridgeCleanup: AutoCloseable?,
        val runtimeEpoch: Long,
        val actorMutex: Mutex = Mutex(),
        val pinCount: AtomicInteger = AtomicInteger(0),
        @Volatile var lastUsedAtMs: Long = System.currentTimeMillis(),
        @Volatile var idleJob: Job? = null,
    )

    // Access order LinkedHashMap for LRU eviction
    private val pool = LinkedHashMap<String, ManagedRuntime>(8, 0.75f, true)
    private val faultCounts = ConcurrentHashMap<String, AtomicInteger>()

    init {
        appLockObserver.lockState
            .onEach { state ->
                if (state == AppLockManager.LockState.LOCKED) {
                    evictAllImmediate("AppLock.LOCKED")
                }
            }
            .launchIn(scope)
    }

    private fun key(userScope: String, pluginId: String): String = "$userScope/$pluginId"

    fun pin(userScope: String, pluginId: String): () -> Unit {
        val k = key(userScope, pluginId)
        val entry = pool[k]
        entry?.pinCount?.incrementAndGet()
        return {
            entry?.pinCount?.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
    }

    internal suspend fun <T> withPluginRuntime(
        pluginId: String,
        operation: String,
        timeoutMs: Long = BROWSE_TIMEOUT_MS,
        pinForCall: Boolean = false,
        block: suspend (JsRuntime, PluginConfig, Long) -> T,
    ): T {
        val userScope = pluginRepository.currentScope()
        val k = key(userScope, pluginId)
        val faults = faultCounts.computeIfAbsent(k) { AtomicInteger(0) }
        if (faults.get() >= CIRCUIT_BREAKER_THRESHOLD) {
            throw PluginRuntimeException(
                code = PluginErrorCode.JS_EXCEPTION,
                message = "Plugin '$pluginId' circuit breaker tripped after $CIRCUIT_BREAKER_THRESHOLD consecutive faults; reload or reinstall to reset",
                pluginId = pluginId,
            )
        }

        val managed = acquireOrCreate(userScope, pluginId)
        if (pinForCall) managed.pinCount.incrementAndGet()
        return try {
            managed.actorMutex.withLock {
                managed.lastUsedAtMs = System.currentTimeMillis()
                rescheduleIdleEviction(managed)
                val result = block(managed.runtime, managed.config, managed.runtimeEpoch)
                faults.set(0)
                result
            }
        } catch (e: PluginRuntimeException) {
            if (isUntrustedPluginFault(e.code)) {
                faults.incrementAndGet()
                if (e.code == PluginErrorCode.JS_TIMEOUT) {
                    evictOneImmediate(k, "Watchdog timeout")
                }
            }
            throw e
        } finally {
            if (pinForCall) managed.pinCount.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
    }

    fun resetCircuitBreaker(pluginId: String) {
        faultCounts.remove(key(pluginRepository.currentScope(), pluginId))
    }

    suspend fun checkpointAllStates() {
        val entries = poolMutex.withLock { pool.values.toList() }
        for (entry in entries) {
            runCatching {
                entry.actorMutex.withLock {
                    saveStateLocked(entry)
                }
            }
        }
    }

    suspend fun onTrimMemory() {
        val toEvict = poolMutex.withLock {
            val candidates = pool.values.filter { it.pinCount.get() == 0 }
            candidates.forEach { pool.remove(it.key) }
            candidates
        }
        toEvict.forEach { disposeGracefully(it) }
    }

    suspend fun evictPlugin(pluginId: String, graceful: Boolean = true) {
        val k = key(pluginRepository.currentScope(), pluginId)
        val entry = poolMutex.withLock { pool.remove(k) } ?: return
        if (graceful) disposeGracefully(entry) else disposeImmediate(entry, "Plugin updated/uninstalled")
    }

    fun evictAllImmediate(reason: String) {
        scope.launch {
            val entries = poolMutex.withLock {
                val all = pool.values.toList()
                pool.clear()
                all
            }
            entries.forEach { disposeImmediate(it, reason) }
            authVault.onAppLocked()
        }
    }

    private suspend fun evictOneImmediate(key: String, reason: String) {
        val entry = poolMutex.withLock { pool.remove(key) } ?: return
        disposeImmediate(entry, reason)
    }

    private suspend fun acquireOrCreate(userScope: String, pluginId: String): ManagedRuntime {
        val k = key(userScope, pluginId)
        var evicted: ManagedRuntime? = null

        val existingOrNew = poolMutex.withLock {
            pool[k]?.takeIf { !it.runtime.isClosed }?.let { return@withLock it }

            while (pool.size >= maxPoolSize) {
                val victim = pool.values.firstOrNull { it.pinCount.get() == 0 }
                    ?: pool.values.firstOrNull()
                    ?: break
                pool.remove(victim.key)
                evicted = victim
                break
            }
            null
        }

        evicted?.let { disposeGracefully(it) }
        if (existingOrNew != null) return existingOrNew

        val config = pluginRepository.getInstalledPlugins().find { it.id == pluginId }
            ?: throw PluginRuntimeException(
                code = PluginErrorCode.JS_EXCEPTION,
                message = "Plugin '$pluginId' is not installed",
                pluginId = pluginId,
            )
        val script = pluginRepository.getPluginScript(pluginId)
            ?: throw PluginRuntimeException(
                code = PluginErrorCode.JS_EXCEPTION,
                message = "Plugin '$pluginId' script is missing",
                pluginId = pluginId,
            )

        val trust = pluginRepository.getTrustRecord(pluginId)
        val policy = PluginNetworkPolicy(
            pluginId = pluginId,
            userScope = userScope,
            allowUrls = config.allowUrls,
            allowLanAccess = trust?.allowLanAccess == true,
            useAuth = false,
        )

        val activeCallTracker = ActiveCallTracker()
        val runtime = QuickJsRuntime(
            pluginId = pluginId,
            pluginVersion = config.version,
            memoryLimitBytes = if (isTvDevice) QuickJsRuntime.TV_HEAP_LIMIT_BYTES else QuickJsRuntime.PHONE_XR_HEAP_LIMIT_BYTES,
            maxStackBytes = if (isTvDevice) QuickJsRuntime.TV_STACK_LIMIT_BYTES else QuickJsRuntime.PHONE_XR_STACK_LIMIT_BYTES,
            activeCallTracker = activeCallTracker,
        )

        val bridgeCleanup = try {
            val cleanup = bridgeBinder?.bind(runtime, config, userScope, policy, activeCallTracker, isTvDevice)
            loadShimsAndEnable(runtime, config, userScope, pluginId, script)
            cleanup
        } catch (t: Throwable) {
            runtime.close()
            throw t
        }

        val managed = ManagedRuntime(
            key = k,
            userScope = userScope,
            pluginId = pluginId,
            config = config,
            runtime = runtime,
            activeCallTracker = activeCallTracker,
            bridgeCleanup = bridgeCleanup,
            runtimeEpoch = epochCounter.incrementAndGet(),
        )

        val raceExisting = poolMutex.withLock {
            val current = pool[k]
            if (current != null && !current.runtime.isClosed) {
                current
            } else {
                pool[k] = managed
                rescheduleIdleEviction(managed)
                null
            }
        }

        if (raceExisting != null) {
            disposeImmediate(managed, "Concurrent creation race")
            return raceExisting
        }

        // Checkpoint state immediately after enable()
        runCatching { managed.actorMutex.withLock { saveStateLocked(managed) } }
        return managed
    }

    private suspend fun loadShimsAndEnable(
        runtime: JsRuntime,
        config: PluginConfig,
        userScope: String,
        pluginId: String,
        script: String,
    ) {
        val shims = loadShimAssets()
        for ((name, source) in shims) {
            runtime.evaluate(source, filename = name, operation = "shim_$name", timeoutMs = 10_000L)
        }

        val settingsMap = pluginRepository.getPluginSettings(pluginId)
        val savedState = authVault.loadState(userScope, pluginId) ?: ""
        val configJson = json.encodeToString(config)
        val settingsJson = json.encodeToString(settingsMap)
        val allowEval = config.allowEval

        val bootstrap = buildString {
            append("(function() {\n")
            append("  const __cfg = __spatialfinParseJson(").append(json.encodeToString(configJson)).append(");\n")
            append("  const __settings = __spatialfinParseJson(").append(json.encodeToString(settingsJson)).append(");\n")
            append("  if (typeof __spatialfinInitPlugin === 'function') {\n")
            append("    __spatialfinInitPlugin(__cfg, __settings, ").append(allowEval).append(");\n")
            append("  }\n")
            append("})();\n")
        }
        runtime.evaluate(bootstrap, filename = "bootstrap.js", operation = "bootstrap", timeoutMs = 10_000L)
        runtime.evaluate(script, filename = "$pluginId.js", operation = "load_script", timeoutMs = 15_000L)

        val enableCall = buildString {
            append("(function() {\n")
            append("  if (typeof source !== 'undefined' && typeof source.enable === 'function') {\n")
            append("    const __cfg = __spatialfinParseJson(").append(json.encodeToString(configJson)).append(");\n")
            append("    const __settings = __spatialfinParseJson(").append(json.encodeToString(settingsJson)).append(");\n")
            append("    const __state = ").append(json.encodeToString(savedState)).append(";\n")
            append("    source.enable(__cfg, __settings, __state);\n")
            append("  }\n")
            append("})();\n")
        }
        runtime.evaluate(enableCall, filename = "enable.js", operation = "enable", timeoutMs = 15_000L)
    }

    private fun loadShimAssets(): List<Pair<String, String>> {
        val names = listOf("01_web_polyfills.js", "02_bridge_wrappers.js", "03_grayjay_models.js")
        return names.mapNotNull { name ->
            val assetPath = "plugins/shims/$name"
            val text = runCatching {
                context.assets.open(assetPath).bufferedReader().use { it.readText() }
            }.getOrElse {
                PluginRuntimeManager::class.java.classLoader
                    ?.getResourceAsStream("assets/$assetPath")
                    ?.bufferedReader()
                    ?.use { it.readText() }
            }
            text?.let { name to it }
        }
    }

    private fun rescheduleIdleEviction(entry: ManagedRuntime) {
        entry.idleJob?.cancel()
        entry.idleJob = scope.launch {
            delay(IDLE_EVICTION_MS)
            val shouldEvict = poolMutex.withLock {
                if (pool[entry.key] === entry && entry.pinCount.get() == 0 &&
                    System.currentTimeMillis() - entry.lastUsedAtMs >= IDLE_EVICTION_MS
                ) {
                    pool.remove(entry.key)
                    true
                } else {
                    false
                }
            }
            if (shouldEvict) {
                disposeGracefully(entry)
            }
        }
    }

    private suspend fun saveStateLocked(entry: ManagedRuntime) {
        if (entry.runtime.isClosed) return
        if (appLockObserver.lockState.value == AppLockManager.LockState.LOCKED) return
        val raw = runCatching {
            entry.runtime.evaluate(
                code = "(function(){ return (typeof source !== 'undefined' && typeof source.saveState === 'function') ? String(source.saveState() ?? '') : null; })()",
                filename = "saveState.js",
                operation = "saveState",
                timeoutMs = SAVE_STATE_TIMEOUT_MS,
            ) as? String
        }.getOrNull() ?: return
        if (raw.isNotEmpty() && raw.toByteArray(Charsets.UTF_8).size <= PluginAuthVault.MAX_STATE_BYTES) {
            runCatching { authVault.saveState(entry.userScope, entry.pluginId, raw) }
                .onFailure { Timber.d(it, "saveState skipped for %s", entry.pluginId) }
        }
    }

    private suspend fun disposeGracefully(entry: ManagedRuntime) {
        entry.idleJob?.cancel()
        runCatching {
            entry.actorMutex.withLock {
                saveStateLocked(entry)
                if (!entry.runtime.isClosed) {
                    runCatching {
                        entry.runtime.evaluate(
                            code = "(function(){ if (typeof source !== 'undefined' && typeof source.disable === 'function') source.disable(); })()",
                            filename = "disable.js",
                            operation = "disable",
                            timeoutMs = SAVE_STATE_TIMEOUT_MS,
                        )
                    }
                }
            }
        }
        disposeImmediate(entry, "Graceful eviction")
    }

    private fun disposeImmediate(entry: ManagedRuntime, reason: String) {
        entry.idleJob?.cancel()
        entry.activeCallTracker.cancelAll(reason)
        runCatching { entry.bridgeCleanup?.close() }
        entry.runtime.close()
    }

    private fun isUntrustedPluginFault(code: PluginErrorCode): Boolean =
        when (code) {
            PluginErrorCode.JS_TIMEOUT,
            PluginErrorCode.JS_EXCEPTION -> true
            else -> false
        }

    companion object {
        const val BROWSE_TIMEOUT_MS = 15_000L
        const val RESOLVE_TIMEOUT_MS = 30_000L
        const val SAVE_STATE_TIMEOUT_MS = 500L
        const val IDLE_EVICTION_MS = 120_000L
        const val CIRCUIT_BREAKER_THRESHOLD = 3
    }
}
