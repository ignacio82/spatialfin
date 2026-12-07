package dev.jdtech.jellyfin.usb

import android.content.Context
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.session.SessionActivationCoordinator

@EntryPoint
@InstallIn(SingletonComponent::class)
interface UsbStorageUiEntryPoint {
    fun usbVolumeManager(): UsbVolumeManager
    fun usbVolumeLifecycleCoordinator(): UsbVolumeLifecycleCoordinator
    fun serverDatabaseDao(): ServerDatabaseDao
    fun sessionActivationCoordinator(): SessionActivationCoordinator
}

fun getUsbStorageEntryPoint(context: Context): UsbStorageUiEntryPoint =
    EntryPointAccessors.fromApplication(
        context.applicationContext,
        UsbStorageUiEntryPoint::class.java,
    )
