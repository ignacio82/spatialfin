package dev.jdtech.jellyfin.plugins.runtime

import dev.jdtech.jellyfin.plugins.contract.AuthCaptureRequest
import dev.jdtech.jellyfin.plugins.contract.CapturedAuthBundle
import dev.jdtech.jellyfin.plugins.contract.InteractionMode
import dev.jdtech.jellyfin.plugins.contract.PluginErrorCode
import dev.jdtech.jellyfin.plugins.contract.PluginInteractionBroker
import dev.jdtech.jellyfin.plugins.contract.PluginRuntimeException
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates interactive `AuthCapture` (Login / CAPTCHA) requests between `:plugins:runtime`
 * and `:plugins:ui` without letting plugin coroutines reference Android Activities directly.
 *
 * Fails fast when no `:main` Activity is `RESUMED` (e.g., behind `:xrplayer`) so `:xrplayer`
 * prompts the user to switch to `:main` or trigger Phone handoff instead of hanging `180 s`.
 */
@Singleton
class PluginInteractionBrokerImpl @Inject constructor() : PluginInteractionBroker {
    private val mutex = Mutex()
    private val mainActivityResumed = AtomicBoolean(true)

    private val _pendingRequest = MutableStateFlow<AuthCaptureRequest?>(null)
    override val pendingRequest: StateFlow<AuthCaptureRequest?> = _pendingRequest.asStateFlow()

    @Volatile
    private var activeDeferred: CompletableDeferred<Result<CapturedAuthBundle>>? = null

    @Volatile
    private var activeRequestId: String? = null

    override fun setMainActivityResumed(resumed: Boolean) {
        mainActivityResumed.set(resumed)
    }

    override suspend fun requestAuthCapture(request: AuthCaptureRequest): Result<CapturedAuthBundle> {
        if (!mainActivityResumed.get()) {
            val code = if (request.mode == InteractionMode.CAPTCHA) {
                PluginErrorCode.CAPTCHA_REQUIRED
            } else {
                PluginErrorCode.LOGIN_REQUIRED
            }
            return Result.failure(
                PluginRuntimeException(
                    code = code,
                    message = "Interactive ${request.mode.name.lowercase()} requires foreground main activity",
                    pluginId = request.pluginId,
                ),
            )
        }

        return mutex.withLock {
            val deferred = CompletableDeferred<Result<CapturedAuthBundle>>()
            activeRequestId = request.requestId
            activeDeferred = deferred
            _pendingRequest.value = request
            try {
                val result = withTimeoutOrNull(INTERACTIVE_TIMEOUT_MS) { deferred.await() }
                result ?: Result.failure(
                    PluginRuntimeException(
                        code = PluginErrorCode.JS_TIMEOUT,
                        message = "Interactive authentication timed out",
                        pluginId = request.pluginId,
                    ),
                )
            } finally {
                if (activeRequestId == request.requestId) {
                    activeRequestId = null
                    activeDeferred = null
                    _pendingRequest.value = null
                }
            }
        }
    }

    override fun submitAuthResult(requestId: String, result: Result<CapturedAuthBundle>) {
        if (activeRequestId == requestId) {
            activeDeferred?.complete(result)
        }
    }

    override fun cancelPending(reason: String) {
        val current = _pendingRequest.value
        val code = if (current?.mode == InteractionMode.CAPTCHA) {
            PluginErrorCode.CAPTCHA_REQUIRED
        } else {
            PluginErrorCode.LOGIN_REQUIRED
        }
        activeDeferred?.complete(
            Result.failure(
                PluginRuntimeException(
                    code = code,
                    message = reason,
                    pluginId = current?.pluginId,
                ),
            ),
        )
        _pendingRequest.value = null
        activeDeferred = null
        activeRequestId = null
    }

    companion object {
        const val INTERACTIVE_TIMEOUT_MS = 180_000L
    }
}
