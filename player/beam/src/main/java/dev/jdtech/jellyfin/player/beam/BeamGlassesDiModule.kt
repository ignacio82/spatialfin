package dev.jdtech.jellyfin.player.beam

import android.content.Context
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.jdtech.jellyfin.player.beam.glasses.GlassesDisplayStateMachine
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.spatialfin.glasses.GlassesBridgeManager
import dev.spatialfin.glasses.GlassesHardwareBridge
import dev.spatialfin.glasses.usb.GlassesUsbPermissionCoordinator
import dev.spatialfin.unified.applock.AppLockManager
import dev.spatialfin.unified.applock.AppLockObserver
import dev.spatialfin.unified.applock.SystemModalGraceState
import dev.spatialfin.unified.deviceCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Singleton

/**
 * Hilt DI module bridging `:glasses` (which has zero Hilt/`:core`/`:settings` dependencies)
 * with SpatialFin's [AppPreferences], [SystemModalGraceState], and [AppLockObserver].
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class BeamGlassesDiModule {

    @Binds
    abstract fun bindGlassesHardwareBridge(manager: GlassesBridgeManager): GlassesHardwareBridge

    companion object {
        @Provides
        @Singleton
        fun provideGlassesUsbPermissionCoordinator(
            @ApplicationContext appContext: Context,
            systemModalGraceState: SystemModalGraceState,
        ): GlassesUsbPermissionCoordinator = GlassesUsbPermissionCoordinator(
            appContext = appContext,
            setSystemModalGraceActive = { active ->
                systemModalGraceState.setSystemModalActive(active)
            },
        )

        @Provides
        @Singleton
        fun provideGlassesDisplayStateMachine(
            @ApplicationContext appContext: Context,
            appPreferences: AppPreferences,
        ): GlassesDisplayStateMachine = GlassesDisplayStateMachine(
            appContext = appContext,
            appPreferences = appPreferences,
        )

        @Provides
        @Singleton
        fun provideGlassesBridgeManager(
            @ApplicationContext appContext: Context,
            appPreferences: AppPreferences,
            permissionCoordinator: GlassesUsbPermissionCoordinator,
            appLockObserver: AppLockObserver,
        ): GlassesBridgeManager {
            val isEligibleHost: () -> Boolean = {
                val caps = appContext.deviceCapabilities()
                appPreferences.isMainProcess && caps.isPhone && !caps.isNativeGlassesDevice
            }
            val manager = GlassesBridgeManager(
                appContext = appContext,
                permissionCoordinator = permissionCoordinator,
                isEligibleHost = isEligibleHost,
                isHidOptInEnabled = { appPreferences.getValue(appPreferences.glassesHidEnabled) },
            )
            // Subscribe to App Lock state on eligible phone hosts only (zero eager work on TV/XR/Beam Pro).
            if (isEligibleHost()) {
                val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                observerScope.launch {
                    var wasLocked = false
                    appLockObserver.lockState.collect { lockState ->
                        if (lockState == AppLockManager.LockState.LOCKED) {
                            wasLocked = true
                            manager.onAppLocked()
                        } else if (wasLocked) {
                            wasLocked = false
                            manager.onAppUnlocked()
                        }
                    }
                }
            }
            return manager
        }
    }
}

/**
 * Entry point for `:shell:beam` (`BeamSettingsScreen`) to reach singleton glasses hardware
 * controls without adding `:settings` or Hilt dependencies to `:glasses`.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface BeamGlassesEntryPoint {
    fun glassesBridgeManager(): GlassesBridgeManager
    fun glassesUsbPermissionCoordinator(): GlassesUsbPermissionCoordinator
    fun glassesDisplayStateMachine(): GlassesDisplayStateMachine
    fun appLockObserver(): AppLockObserver
}
