package dev.spatialfin.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.jdtech.jellyfin.core.util.XrBinderPluginPlaybackSessionGateway
import dev.jdtech.jellyfin.plugins.contract.PluginPlaybackSessionGateway
import dev.jdtech.jellyfin.plugins.runtime.PluginPlaybackSessionGatewayImpl
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import javax.inject.Singleton

/**
 * Process-aware Hilt provider for [PluginPlaybackSessionGateway].
 *
 * Uses [dagger.Lazy] so `:xrplayer` never instantiates [PluginPlaybackSessionGatewayImpl]
 * (or any QuickJS runtime / auth vault) and `:main` never binds the XR Binder client proxy.
 */
@Module
@InstallIn(SingletonComponent::class)
object PluginProcessBindingModule {
    @Provides
    @Singleton
    fun providePluginPlaybackSessionGateway(
        appPreferences: AppPreferences,
        mainGateway: dagger.Lazy<PluginPlaybackSessionGatewayImpl>,
        xrBinderGateway: dagger.Lazy<XrBinderPluginPlaybackSessionGateway>,
    ): PluginPlaybackSessionGateway {
        return if (appPreferences.isMainProcess) {
            mainGateway.get()
        } else {
            xrBinderGateway.get()
        }
    }
}
