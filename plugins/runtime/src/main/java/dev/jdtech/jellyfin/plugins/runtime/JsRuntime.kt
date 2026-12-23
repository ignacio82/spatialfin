package dev.jdtech.jellyfin.plugins.runtime

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import dev.jdtech.jellyfin.core.diagnostics.CrashContextSnapshot
import dev.jdtech.jellyfin.plugins.contract.PluginErrorCode
import dev.jdtech.jellyfin.plugins.contract.PluginRuntimeException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import timber.log.Timber

/**
 * Thin internal JS runtime boundary inside `:plugins:runtime`.
 * Keeps QuickJS confined to a single dedicated thread without leaking engine types
 * into `:plugins:contract`, `:player:*`, or `:plugins:ui`.
 */
internal interface JsRuntime {
    val isClosed: Boolean

    fun bindObject(name: String, functions: Map<String, (Array<Any?>) -> Any?>)

    suspend fun evaluate(
        code: String,
        filename: String = "plugin.js",
        operation: String = "eval",
        timeoutMs: Long = 15_000L,
    ): Any?

    fun cancelActive(reason: String = "Aborted")

    fun close()
}

internal class QuickJsRuntime(
    private val pluginId: String,
    private val pluginVersion: Int,
    memoryLimitBytes: Long,
    maxStackBytes: Long,
    private val activeCallTracker: ActiveCallTracker,
) : JsRuntime {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "PluginJs-$pluginId").apply { isDaemon = true }
    }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val closed = AtomicBoolean(false)

    private val quickJs: QuickJs = runBlocking(dispatcher) {
        QuickJs.create(dispatcher).apply {
            memoryLimit = memoryLimitBytes
            maxStackSize = maxStackBytes
        }
    }

    override val isClosed: Boolean
        get() = closed.get() || quickJs.isClosed

    override fun bindObject(name: String, functions: Map<String, (Array<Any?>) -> Any?>) {
        if (closed.get()) return
        runBlocking(dispatcher) {
            quickJs.define(name) {
                for ((fnName, handler) in functions) {
                    function(fnName) { args -> handler(args) }
                }
            }
        }
    }

    override suspend fun evaluate(
        code: String,
        filename: String,
        operation: String,
        timeoutMs: Long,
    ): Any? {
        if (closed.get()) {
            throw PluginRuntimeException(
                code = PluginErrorCode.JS_EXCEPTION,
                message = "Plugin runtime is disposed",
                pluginId = pluginId,
            )
        }
        return try {
            withTimeout(timeoutMs) {
                withContext(dispatcher) {
                    CrashContextSnapshot.setActivePluginExecution(pluginId, pluginVersion, operation)
                    try {
                        quickJs.evaluate<Any?>(code = code, filename = filename)
                    } finally {
                        CrashContextSnapshot.clearActivePluginExecution()
                    }
                }
            }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            activeCallTracker.cancelAll("Watchdog timeout ($operation)")
            throw PluginRuntimeException(
                code = PluginErrorCode.JS_TIMEOUT,
                message = "Plugin '$pluginId' timed out during $operation (${timeoutMs}ms)",
                pluginId = pluginId,
                cause = e,
            )
        } catch (e: CancellationException) {
            activeCallTracker.cancelAll("Coroutine cancelled")
            throw e
        } catch (e: PluginRuntimeException) {
            throw e
        } catch (e: Throwable) {
            throw mapJsThrowable(e)
        }
    }

    override fun cancelActive(reason: String) {
        activeCallTracker.cancelAll(reason)
    }

    /**
     * Confines `QuickJs.close()` strictly to the actor's own thread after any active call unwinds.
     * If an uninterruptible native/Jsoup call refuses to unwind within 2 s, detaches the thread
     * instead of invoking `close()` cross-thread (preventing JNI UAF).
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        activeCallTracker.cancelAll("Runtime disposed")
        val future = runCatching {
            executor.submit {
                runCatching {
                    if (!quickJs.isClosed) {
                        quickJs.close()
                    }
                }.onFailure { Timber.d(it, "QuickJs close error for %s", pluginId) }
            }
        }.getOrNull()

        if (future != null) {
            runCatching { future.get(CLOSE_GRACE_MS, TimeUnit.MILLISECONDS) }
                .onFailure {
                    Timber.w("QuickJsRuntime(%s): close timed out; detaching tainted actor thread", pluginId)
                    future.cancel(true)
                }
        }
        runCatching { executor.shutdownNow() }
    }

    private fun mapJsThrowable(t: Throwable): PluginRuntimeException {
        val msg = t.message.orEmpty()
        return when {
            msg.contains("EVAL_DENIED") -> PluginRuntimeException(PluginErrorCode.EVAL_DENIED, msg, pluginId, cause = t)
            msg.contains("CaptchaRequiredException") -> PluginRuntimeException(PluginErrorCode.CAPTCHA_REQUIRED, msg, pluginId, cause = t)
            msg.contains("ScriptLoginRequiredException") -> PluginRuntimeException(PluginErrorCode.LOGIN_REQUIRED, msg, pluginId, cause = t)
            msg.contains("BROWSER_UNSUPPORTED_ON_TV") -> PluginRuntimeException(PluginErrorCode.BROWSER_UNSUPPORTED_ON_TV, msg, pluginId, cause = t)
            msg.contains("ALLOW_URL_DENIED") -> PluginRuntimeException(PluginErrorCode.ALLOW_URL_DENIED, msg, pluginId, cause = t)
            msg.contains("SSRF_BLOCKED") -> PluginRuntimeException(PluginErrorCode.SSRF_BLOCKED, msg, pluginId, cause = t)
            else -> PluginRuntimeException(PluginErrorCode.JS_EXCEPTION, msg.ifBlank { t.javaClass.simpleName }, pluginId, cause = t)
        }
    }

    companion object {
        const val CLOSE_GRACE_MS = 2_000L
        const val TV_HEAP_LIMIT_BYTES = 24L * 1024L * 1024L
        const val PHONE_XR_HEAP_LIMIT_BYTES = 48L * 1024L * 1024L
        const val TV_STACK_LIMIT_BYTES = 512L * 1024L
        const val PHONE_XR_STACK_LIMIT_BYTES = 1024L * 1024L
    }
}
