package dev.spatialfin.di

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.player.core.security.EncryptedLocalDataSourceFactory
import dev.jdtech.jellyfin.player.core.subtitles.MatroskaAttachmentExtractor
import dev.jdtech.jellyfin.security.ContentKeyManager
import dev.jdtech.jellyfin.usb.UsbObjectReader
import dev.spatialfin.localsync.hosting.HostMediaDataSourceProvider
import dev.spatialfin.localsync.hosting.MkvFontExtractor
import javax.inject.Singleton

/**
 * Provides `:player:core` media-source and MKV font extraction adapters to `:localsync` without
 * introducing a Gradle dependency from `:localsync` onto `:player:core`.
 */
@Module
@InstallIn(SingletonComponent::class)
object LocalSyncModule {

    @OptIn(UnstableApi::class)
    @Singleton
    @Provides
    fun provideHostMediaDataSourceProvider(
        @ApplicationContext context: Context,
        contentKeyManager: ContentKeyManager,
        database: ServerDatabaseDao,
        usbObjectReader: UsbObjectReader,
    ): HostMediaDataSourceProvider {
        val delegate = DefaultDataSource.Factory(context)
        val factory = EncryptedLocalDataSourceFactory(
            context = context,
            delegate = delegate,
            contentKeyManager = contentKeyManager,
            database = database,
            usbObjectReader = usbObjectReader,
        )
        return HostMediaDataSourceProvider { factory }
    }

    @OptIn(UnstableApi::class)
    @Singleton
    @Provides
    fun provideMkvFontExtractor(
        hostMediaDataSourceProvider: HostMediaDataSourceProvider,
    ): MkvFontExtractor {
        val extractor = MatroskaAttachmentExtractor(hostMediaDataSourceProvider.createDataSourceFactory())
        return MkvFontExtractor { uriString -> extractor.extractFonts(uriString) }
    }
}
