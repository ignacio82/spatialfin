package dev.jdtech.jellyfin.plugins.runtime.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.jdtech.jellyfin.plugins.contract.LanPluginHandoffHandler
import dev.jdtech.jellyfin.plugins.contract.PluginAuthHandoffClient
import dev.jdtech.jellyfin.plugins.contract.PluginAuthHandoffServer
import dev.jdtech.jellyfin.plugins.contract.PluginContentRepository
import dev.jdtech.jellyfin.plugins.contract.PluginInteractionBroker
import dev.jdtech.jellyfin.plugins.contract.PluginLifecycleCleanup
import dev.jdtech.jellyfin.plugins.contract.PluginRepository
import dev.jdtech.jellyfin.plugins.contract.XrPluginSessionDelegate
import dev.jdtech.jellyfin.plugins.runtime.PluginContentRepositoryImpl
import dev.jdtech.jellyfin.plugins.runtime.PluginInteractionBrokerImpl
import dev.jdtech.jellyfin.plugins.runtime.PluginLifecycleCleanupImpl
import dev.jdtech.jellyfin.plugins.runtime.PluginPlaybackSessionGatewayImpl
import dev.jdtech.jellyfin.plugins.runtime.PluginRepositoryImpl
import dev.jdtech.jellyfin.plugins.runtime.handoff.LanPluginHandoffHandlerImpl
import dev.jdtech.jellyfin.plugins.runtime.handoff.PluginAuthTlsHandoffClientImpl
import dev.jdtech.jellyfin.plugins.runtime.handoff.PluginAuthTlsHandoffServerImpl
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class PluginRuntimeModule {
    @Binds
    @Singleton
    abstract fun bindPluginRepository(impl: PluginRepositoryImpl): PluginRepository

    @Binds
    @Singleton
    abstract fun bindPluginContentRepository(impl: PluginContentRepositoryImpl): PluginContentRepository

    @Binds
    @Singleton
    abstract fun bindPluginInteractionBroker(impl: PluginInteractionBrokerImpl): PluginInteractionBroker

    @Binds
    @Singleton
    abstract fun bindPluginLifecycleCleanup(impl: PluginLifecycleCleanupImpl): PluginLifecycleCleanup

    @Binds
    @Singleton
    abstract fun bindXrPluginSessionDelegate(impl: PluginPlaybackSessionGatewayImpl): XrPluginSessionDelegate

    @Binds
    @Singleton
    abstract fun bindPluginAuthHandoffServer(impl: PluginAuthTlsHandoffServerImpl): PluginAuthHandoffServer

    @Binds
    @Singleton
    abstract fun bindPluginAuthHandoffClient(impl: PluginAuthTlsHandoffClientImpl): PluginAuthHandoffClient

    @Binds
    @Singleton
    abstract fun bindLanPluginHandoffHandler(impl: LanPluginHandoffHandlerImpl): LanPluginHandoffHandler
}
