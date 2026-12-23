package dev.jdtech.jellyfin.plugins.runtime

import dev.jdtech.jellyfin.plugins.contract.PluginInteractionBroker
import dev.jdtech.jellyfin.plugins.contract.PluginLifecycleCleanup
import dev.jdtech.jellyfin.plugins.contract.XrPluginSessionDelegate
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PluginLifecycleCleanupImpl @Inject constructor(
    private val runtimeManager: PluginRuntimeManager,
    private val authVault: PluginAuthVault,
    private val interactionBroker: PluginInteractionBroker,
    private val xrPluginSessionDelegate: dagger.Lazy<XrPluginSessionDelegate>,
) : PluginLifecycleCleanup {
    override suspend fun onAppLocked() {
        interactionBroker.cancelPending("App locked")
        runCatching { xrPluginSessionDelegate.get().revokeAllSessions() }
        runtimeManager.evictAllImmediate("AppLock.LOCKED")
        authVault.onAppLocked()
    }

    override suspend fun onDekPurged() {
        interactionBroker.cancelPending("Content key reset")
        runCatching { xrPluginSessionDelegate.get().revokeAllSessions() }
        runtimeManager.evictAllImmediate("DEK purged")
        authVault.purgeAllEncryptedVaultFiles()
    }

    override fun wipeAllPluginDataSync() {
        interactionBroker.cancelPending("App data wiped")
        runCatching { xrPluginSessionDelegate.get().revokeAllSessions() }
        runtimeManager.evictAllImmediate("App data wipe")
        authVault.wipeAllSync()
    }
}
