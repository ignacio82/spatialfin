package dev.jdtech.jellyfin.models

import android.net.Uri
import dev.jdtech.jellyfin.repository.JellyfinRepository
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.UUID
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpatialFinImagesTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private fun fakeRepo(baseUrl: String = "https://jellyfin.example.com/jf"): JellyfinRepository =
        mockk(relaxed = true) {
            every { getBaseUrl() } returns baseUrl
        }

    @Test
    fun `showLogo and showBackdrop require dedicated parent tags and never use seriesPrimaryImageTag`() {
        val repo = fakeRepo()
        val episodeId = UUID.randomUUID()
        val seriesId = UUID.randomUUID()
        val dto =
            BaseItemDto(
                id = episodeId,
                type = BaseItemKind.EPISODE,
                seriesId = seriesId,
                seriesPrimaryImageTag = "series-primary-tag",
                parentLogoImageTag = null,
                parentBackdropImageTags = null,
                backdropImageTags = listOf("episode-own-backdrop"),
            )

        val images = dto.toSpatialFinImages(repo)

        assertEquals(
            "https://jellyfin.example.com/jf/items/$seriesId/Images/Primary?tag=series-primary-tag",
            images.showPrimary.toString(),
        )
        assertNull("showLogo must be null without parentLogoImageTag", images.showLogo)
        assertNull("showBackdrop must be null without parentBackdropImageTags", images.showBackdrop)
        assertEquals(
            "https://jellyfin.example.com/jf/items/$episodeId/Images/Backdrop/0?tag=episode-own-backdrop",
            images.backdrop.toString(),
        )
    }

    @Test
    fun `showLogo and showBackdrop resolve parentLogoItemId and parentBackdropItemId with seriesId fallback`() {
        val repo = fakeRepo()
        val episodeId = UUID.randomUUID()
        val seriesId = UUID.randomUUID()
        val parentLogoOwner = UUID.randomUUID()
        val dto =
            BaseItemDto(
                id = episodeId,
                type = BaseItemKind.EPISODE,
                seriesId = seriesId,
                parentLogoItemId = parentLogoOwner,
                parentLogoImageTag = "logo-tag-123",
                parentBackdropItemId = null,
                parentBackdropImageTags = listOf("backdrop-tag-456"),
            )

        val images = dto.toSpatialFinImages(repo)

        assertEquals(
            "https://jellyfin.example.com/jf/items/$parentLogoOwner/Images/Logo?tag=logo-tag-123",
            images.showLogo.toString(),
        )
        assertEquals(
            "https://jellyfin.example.com/jf/items/$seriesId/Images/Backdrop/0?tag=backdrop-tag-456",
            images.showBackdrop.toString(),
        )
    }

    @Test
    fun `showPrimary is null when seriesId is null even if seriesPrimaryImageTag is present`() {
        val repo = fakeRepo()
        val dto =
            BaseItemDto(
                id = UUID.randomUUID(),
                type = BaseItemKind.MOVIE,
                seriesId = null,
                seriesPrimaryImageTag = "stale-tag",
            )

        val images = dto.toSpatialFinImages(repo)

        assertNull(images.showPrimary)
        assertNull(images.showBackdrop)
        assertNull(images.showLogo)
    }

    @Test
    fun `withRemoteFallback does not synthesize untagged remote URLs when local files are absent`() {
        val filesDir = tempFolder.newFolder("files")
        val itemId = UUID.randomUUID()
        val seriesId = UUID.randomUUID()
        val localImages =
            SpatialFinImages(
                primary = Uri.Builder().appendEncodedPath("images/$itemId/primary").build(),
                backdrop = Uri.Builder().appendEncodedPath("images/$itemId/backdrop").build(),
                showPrimary = Uri.Builder().appendEncodedPath("images/$seriesId/primary").build(),
                showBackdrop = Uri.Builder().appendEncodedPath("images/$seriesId/backdrop").build(),
            )

        val resolved =
            localImages.withRemoteFallback(
                filesDir = filesDir,
                baseUrlString = "https://jellyfin.example.com",
                itemId = itemId,
                seriesId = seriesId,
            )

        assertNull(resolved.primary)
        assertNull(resolved.backdrop)
        assertNull(resolved.showPrimary)
        assertNull(resolved.showBackdrop)
        assertNull(resolved.logo)
        assertNull(resolved.showLogo)
    }

    @Test
    fun `withRemoteFallback preserves existing local files and tagged remote logos`() {
        val filesDir = tempFolder.newFolder("files_present")
        val itemId = UUID.randomUUID()
        val localPrimary = File(filesDir, "images/$itemId/primary").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
        }
        assertTrue(localPrimary.exists())

        val taggedLogo = Uri.parse("https://jellyfin.example.com/items/$itemId/Images/Logo?tag=abc")
        val untaggedBackdrop = Uri.parse("https://jellyfin.example.com/items/$itemId/Images/Backdrop/0")
        val images =
            SpatialFinImages(
                primary = Uri.Builder().appendEncodedPath("images/$itemId/primary").build(),
                backdrop = untaggedBackdrop,
                logo = taggedLogo,
            )

        val resolved =
            images.withRemoteFallback(
                filesDir = filesDir,
                baseUrlString = "https://jellyfin.example.com",
                itemId = itemId,
            )

        assertEquals(images.primary, resolved.primary)
        assertNull("Untagged remote backdrop must not survive fallback", resolved.backdrop)
        assertEquals(taggedLogo, resolved.logo)
    }

    @Test
    fun `withJellyfinImageSize scopes strictly to HTTP(S) Images paths and preserves existing params`() {
        val jfUri = Uri.parse("https://jf.local:8096/Items/123/Images/Primary?tag=abc")
        val sized = jfUri.withJellyfinImageSize(maxWidth = 960, maxHeight = 540, quality = 85)
        assertEquals("960", sized.getQueryParameter("maxWidth"))
        assertEquals("540", sized.getQueryParameter("maxHeight"))
        assertEquals("85", sized.getQueryParameter("quality"))
        assertEquals("abc", sized.getQueryParameter("tag"))

        // Existing parameters must not be overwritten.
        val alreadySized = Uri.parse("https://jf.local/Items/123/Images/Primary?maxWidth=320&quality=90")
        val preserved = alreadySized.withJellyfinImageSize(maxWidth = 960, maxHeight = 540, quality = 85)
        assertEquals("320", preserved.getQueryParameter("maxWidth"))
        assertEquals("540", preserved.getQueryParameter("maxHeight"))
        assertEquals("90", preserved.getQueryParameter("quality"))

        // Non-Images HTTP URLs (Music Assistant / plugins), file://, and schemeless paths are untouched.
        val pluginUri = Uri.parse("https://image.tmdb.org/t/p/w500/poster.jpg")
        assertEquals(pluginUri, pluginUri.withJellyfinImageSize(480, 270))

        val fileUri = Uri.parse("file:///data/user/0/dev.spatialfin/files/images/1/primary")
        assertEquals(fileUri, fileUri.withJellyfinImageSize(480, 270))

        val schemelessUri = Uri.Builder().appendEncodedPath("images/1/primary").build()
        assertEquals(schemelessUri, schemelessUri.withJellyfinImageSize(480, 270))
    }

    @Test
    fun `resolveLocalOrRemote turns schemeless paths into file URIs and leaves remote URIs unchanged`() {
        val filesDir = tempFolder.newFolder("resolve_files")
        val schemeless = Uri.Builder().appendEncodedPath("images/abc/primary").build()
        val resolved = schemeless.resolveLocalOrRemote(filesDir)
        assertEquals("file", resolved.scheme)
        assertEquals(File(filesDir, "images/abc/primary").path, resolved.path)

        val remote = Uri.parse("https://jf.local/items/1/Images/Primary?tag=1")
        assertEquals(remote, remote.resolveLocalOrRemote(filesDir))
    }
}
