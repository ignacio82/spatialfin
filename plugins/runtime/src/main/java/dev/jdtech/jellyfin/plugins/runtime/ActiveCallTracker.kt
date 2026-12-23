package dev.jdtech.jellyfin.plugins.runtime

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import okhttp3.Call

/**
 * Lock-free out-of-band registry of active HTTP calls and pending broker deferreds for a plugin
 * runtime, enabling immediate cancellation on watchdog timeout, `AppLock.LOCKED`, or teardown
 * without waiting on the plugin's JS actor thread.
 */
class ActiveCallTracker {
    private val calls = Collections.newSetFromMap(ConcurrentHashMap<Call, Boolean>())
    private val deferreds = Collections.newSetFromMap(ConcurrentHashMap<CompletableDeferred<*>, Boolean>())

    fun register(call: Call) {
        calls.add(call)
    }

    fun unregister(call: Call) {
        calls.remove(call)
    }

    fun register(deferred: CompletableDeferred<*>) {
        deferreds.add(deferred)
    }

    fun unregister(deferred: CompletableDeferred<*>) {
        deferreds.remove(deferred)
    }

    fun cancelAll(reason: String = "Cancelled") {
        val snapshotCalls = calls.toList()
        calls.clear()
        snapshotCalls.forEach { call -> runCatching { call.cancel() } }

        val snapshotDeferreds = deferreds.toList()
        deferreds.clear()
        snapshotDeferreds.forEach { deferred ->
            runCatching { deferred.cancel() }
        }
    }
}
