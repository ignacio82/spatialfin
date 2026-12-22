package dev.spatialfin.localsync.transport

import android.content.Intent
import android.net.Uri
import dev.spatialfin.localsync.protocol.LocalSyncUnderlay
import dev.spatialfin.localsync.protocol.QrPairingPayload
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class WatchTogetherInviteShareTest {

    private val samplePayload = PairingCodec.encodeQrPayload(
        QrPairingPayload(
            mode = LocalSyncUnderlay.LAN,
            sid = "AbCdEf1234567890",
            ip = "192.168.1.171",
            port = 36123,
            spki = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            sec = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB",
        ),
    )

    @Test
    fun `Quick Share HTTPS App Link round-trips cleanly via ACTION_VIEW and fragment stays client-only`() {
        val context = RuntimeEnvironment.getApplication()
        val url = WatchTogetherInviteShare.buildInviteUrl(samplePayload)
        assertTrue(url.startsWith("https://spatialfin.martinez.fyi/watch-together#"))

        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        val extracted = WatchTogetherInviteShare.extractInvitePayload(context, intent)
        assertEquals(samplePayload, extracted)
        assertEquals(samplePayload, WatchTogetherInviteShare.extractInviteFromText(url))
    }

    @Test
    fun `extractInvitePayload reads valid sfwt file from ACTION_VIEW`() {
        val context = RuntimeEnvironment.getApplication()
        val file = WatchTogetherInviteShare.writeInviteFile(context, samplePayload)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.fromFile(file), "application/octet-stream")
        }

        val extracted = WatchTogetherInviteShare.extractInvitePayload(context, intent)
        assertEquals(samplePayload, extracted)

        WatchTogetherInviteShare.clearInviteFiles(context)
        assertEquals(false, file.exists())
    }

    @Test
    fun `extractInvitePayload parses spatialfin watch-together deep link`() {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.Builder()
            .scheme("spatialfin")
            .authority("watch-together")
            .appendQueryParameter("p", samplePayload)
            .build()
        val intent = Intent(Intent.ACTION_VIEW, uri)

        val extracted = WatchTogetherInviteShare.extractInvitePayload(context, intent)
        assertEquals(samplePayload, extracted)
    }

    @Test
    fun `extractInvitePayload rejects non-invite sfwt file content`() {
        val context = RuntimeEnvironment.getApplication()
        val file = File(context.cacheDir, "invalid.sfwt").apply { writeText("not a valid payload") }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.fromFile(file), WatchTogetherInviteShare.MIME_TYPE)
        }

        assertNull(WatchTogetherInviteShare.extractInvitePayload(context, intent))
        file.delete()
    }

    @Test
    fun `createXrQuickShareIntent sets FLAG_ACTIVITY_NEW_TASK for visible XR window`() {
        val context = RuntimeEnvironment.getApplication()
        val intent = WatchTogetherInviteShare.createXrQuickShareIntent(
            context = context,
            qrPayloadText = samplePayload,
            title = "Dune",
        )
        assertTrue((intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        assertEquals(Intent.ACTION_CHOOSER, intent.action)
    }
}
