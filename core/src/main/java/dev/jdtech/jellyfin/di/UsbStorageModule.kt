package dev.jdtech.jellyfin.di

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.downloads.ActiveDownloadRegistry
import dev.jdtech.jellyfin.downloads.DownloadStorageManager
import dev.jdtech.jellyfin.security.ContentKeyManager
import dev.jdtech.jellyfin.session.SessionActivationCoordinator
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.usb.IpcUsbObjectReader
import dev.jdtech.jellyfin.usb.UsbObjectReader
import dev.jdtech.jellyfin.usb.UsbVolumeLifecycleCoordinator
import dev.jdtech.jellyfin.usb.UsbVolumeManager
import dev.jdtech.jellyfin.usb.crypto.UsbDeviceKeyStore
import dev.spatialfin.unified.applock.AppLockObserver
import dev.spatialfin.unified.applock.SystemModalGraceState
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object UsbStorageModule {

    @Singleton
    @Provides
    fun provideUsbDeviceKeyStore(
        @ApplicationContext context: Context,
        contentKeyManager: ContentKeyManager,
    ): UsbDeviceKeyStore = UsbDeviceKeyStore(context, contentKeyManager)

    @Singleton
    @Provides
    fun provideUsbVolumeManager(
        database: ServerDatabaseDao,
        keyStore: UsbDeviceKeyStore,
    ): UsbVolumeManager = UsbVolumeManager(database, keyStore)

    @Singleton
    @Provides
    fun provideIpcUsbObjectReader(): IpcUsbObjectReader = IpcUsbObjectReader()

    @Singleton
    @Provides
    fun provideUsbObjectReader(
        appPreferences: AppPreferences,
        usbVolumeManager: UsbVolumeManager,
        ipcUsbObjectReader: IpcUsbObjectReader,
    ): UsbObjectReader =
        if (appPreferences.isMainProcess) usbVolumeManager else ipcUsbObjectReader

    @Singleton
    @Provides
    fun provideUsbVolumeLifecycleCoordinator(
        @ApplicationContext context: Context,
        usbVolumeManager: UsbVolumeManager,
        downloadStorageManager: dagger.Lazy<DownloadStorageManager>,
        sessionActivationCoordinator: dagger.Lazy<SessionActivationCoordinator>,
        activeDownloadRegistry: ActiveDownloadRegistry,
        appLockObserver: AppLockObserver,
        systemModalGraceState: SystemModalGraceState,
        appPreferences: AppPreferences,
    ): UsbVolumeLifecycleCoordinator =
        UsbVolumeLifecycleCoordinator(
            appContext = context,
            usbVolumeManager = usbVolumeManager,
            downloadStorageManager = downloadStorageManager,
            sessionActivationCoordinator = sessionActivationCoordinator,
            activeDownloadRegistry = activeDownloadRegistry,
            appLockObserver = appLockObserver,
            systemModalGraceState = systemModalGraceState,
            appPreferences = appPreferences,
        )
}
