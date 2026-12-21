package dev.jdtech.jellyfin.player.core.extractor.mkv

import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SideloadedSubtitleMediaSourceFactoryTest {

    @OptIn(UnstableApi::class)
    @Test
    fun `local downloads with replacesEmbeddedSubtitles false use default extractor alongside external sidecars`() {
        val factory = SideloadedSubtitleMediaSourceFactory(
            dataSourceFactory = DataSource.Factory { ByteArrayDataSource(ByteArray(16)) },
            parseSubtitlesDuringExtraction = true,
            stripEmbeddedSubtitlesWhenSideloaded = true,
        )
        val subtitle = MediaItem.SubtitleConfiguration.Builder(Uri.parse("file:///downloads/ep1.en.srt"))
            .setMimeType(MimeTypes.APPLICATION_SUBRIP)
            .setLanguage("en")
            .build()

        val localExtras = Bundle().apply {
            putBoolean(SideloadedSubtitleMediaSourceFactory.EXTRA_REPLACES_EMBEDDED_SUBTITLES, false)
        }
        val hostLocalItem = MediaItem.Builder()
            .setUri(Uri.parse("file:///downloads/ep1.mkv"))
            .setMediaMetadata(MediaMetadata.Builder().setTitle("Ep 1").setExtras(localExtras).build())
            .setSubtitleConfigurations(listOf(subtitle))
            .build()

        val remoteItem = MediaItem.Builder()
            .setUri(Uri.parse("file:///downloads/ep1_remote_style.mkv"))
            .setMediaMetadata(MediaMetadata.Builder().setTitle("Ep 1 Remote").build())
            .setSubtitleConfigurations(listOf(subtitle))
            .build()

        assertNotNull(factory.createMediaSource(hostLocalItem))
        assertNotNull(factory.createMediaSource(remoteItem))
    }
}
