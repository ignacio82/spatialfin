package dev.spatialfin.localsync.hosting

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import dev.jdtech.jellyfin.downloads.DownloadFileAccess
import dev.jdtech.jellyfin.usb.UsbObjectReader
import dev.jdtech.jellyfin.usb.UsbVolumeUri
import dev.spatialfin.localsync.protocol.HostedChapterRef
import dev.spatialfin.localsync.protocol.HostedItemManifest
import dev.spatialfin.localsync.protocol.HostedStreamLabel
import dev.spatialfin.localsync.protocol.HostedSubtitleRef
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import timber.log.Timber

/**
 * Injected factory abstraction so `:localsync` never depends on `:player:core`.
 * Bound in `:app:unified`'s `LocalSyncModule` to `EncryptedLocalDataSourceFactory`.
 */
fun interface HostMediaDataSourceProvider {
    @OptIn(UnstableApi::class)
    fun createDataSourceFactory(): DataSource.Factory
}

/**
 * Injected memory-only Matroska font attachment extractor abstraction.
 * Bound in `:app:unified`'s `LocalSyncModule` to `MatroskaAttachmentExtractor`.
 */
fun interface MkvFontExtractor {
    fun extractFonts(uriString: String): List<Pair<String, ByteArray>>
}

data class HostedExternalSubtitleInput(
    val uri: Uri,
    val mimeType: String,
    val fileExtension: String,
    val language: String? = null,
    val title: String? = null,
    val isForced: Boolean = false,
)

data class HostedAssetEntry(
    val opaqueId: String,
    val mediaUri: Uri,
    val byteLength: Long,
    val mimeType: String,
    val fileExtension: String,
    val mediaRevision: Long,
    val encryptedAtRest: Boolean,
    val manifest: HostedItemManifest,
    val subtitleUris: Map<Int, HostedExternalSubtitleInput>,
    val fontBundleBytes: ByteArray?,
)

/**
 * In-memory per-session registry mapping opaque random IDs (`/v1/media/{opaqueId}/...`) to
 * validated locally readable Host media, local sidecar subtitles, and a single shared in-memory
 * MKV font bundle (never leaking raw paths, SAF URIs, or Jellyfin tokens over the wire).
 */
class LocalSyncAssetRegistry(
    private val context: Context?,
    val dataSourceProvider: HostMediaDataSourceProvider,
    private val fontExtractor: MkvFontExtractor,
    private val usbObjectReader: UsbObjectReader? = null,
) {
    private val assetsByOpaqueId = ConcurrentHashMap<String, HostedAssetEntry>()
    private val itemSeqCounter = AtomicInteger(0)
    private val revisionCounter = AtomicLong(1L)

    @Volatile
    var activeOpaqueId: String? = null
        private set

    fun activeAsset(): HostedAssetEntry? = activeOpaqueId?.let { assetsByOpaqueId[it] }

    fun getAsset(opaqueId: String): HostedAssetEntry? = assetsByOpaqueId[opaqueId]

    /**
     * Validates local readability & 64-bit byte length (including SAF `Os.lseek` seekability
     * check), extracts embedded MKV fonts once into RAM (capped at 64 files / 64 MiB), and
     * registers the item under a fresh opaque per-session ID.
     */
    fun publishMedia(
        mediaUri: Uri,
        title: String,
        durationMs: Long,
        mimeType: String,
        fileExtension: String = "mkv",
        encryptedAtRest: Boolean = false,
        seriesName: String? = null,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        mediaStreams: List<HostedStreamLabel> = emptyList(),
        externalSubtitles: List<HostedExternalSubtitleInput> = emptyList(),
        chapters: List<HostedChapterRef> = emptyList(),
        explicitByteLength: Long? = null,
    ): HostedAssetEntry {
        val byteLength = explicitByteLength ?: resolveAndValidateLength(mediaUri)
        require(byteLength >= 0L) { "Unable to resolve seekable byte length for $mediaUri" }

        val opaqueId = EphemeralTlsContext.generateRandomTokenBase64Url(16)
        val itemSeq = itemSeqCounter.incrementAndGet()
        val mediaRevision = revisionCounter.incrementAndGet()

        val localSubMap = LinkedHashMap<Int, HostedExternalSubtitleInput>()
        val subRefs = mutableListOf<HostedSubtitleRef>()
        externalSubtitles.forEachIndexed { idx, sub ->
            if (isLocallyHostableUri(sub.uri)) {
                localSubMap[idx] = sub
                val ext = sub.fileExtension.trimStart('.').ifBlank { "srt" }
                subRefs += HostedSubtitleRef(
                    index = idx,
                    path = "/v1/media/$opaqueId/sub/$idx.$ext",
                    mimeType = sub.mimeType,
                    language = sub.language,
                    title = sub.title,
                    isForced = sub.isForced,
                )
            }
        }

        val fontBundleBytes = extractBoundedFontBundle(mediaUri)
        val fontBundlePath = if (fontBundleBytes != null) "/v1/media/$opaqueId/fonts.bundle" else null

        val manifest = HostedItemManifest(
            itemSeq = itemSeq,
            mediaRevision = mediaRevision,
            opaqueId = opaqueId,
            title = title,
            seriesName = seriesName,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            durationMs = durationMs,
            byteLength = byteLength,
            mimeType = mimeType,
            fileExtension = fileExtension.trimStart('.').ifBlank { "mkv" },
            encryptedAtRest = encryptedAtRest,
            mediaStreams = mediaStreams,
            externalSubtitles = subRefs,
            fontBundlePath = fontBundlePath,
            chapters = chapters,
        )

        val entry = HostedAssetEntry(
            opaqueId = opaqueId,
            mediaUri = mediaUri,
            byteLength = byteLength,
            mimeType = mimeType,
            fileExtension = manifest.fileExtension,
            mediaRevision = mediaRevision,
            encryptedAtRest = encryptedAtRest,
            manifest = manifest,
            subtitleUris = localSubMap,
            fontBundleBytes = fontBundleBytes,
        )

        // Release prior font bundles to keep Host RAM bounded to <= 64 MiB per active item.
        assetsByOpaqueId.clear()
        assetsByOpaqueId[opaqueId] = entry
        activeOpaqueId = opaqueId
        return entry
    }

    fun clear() {
        assetsByOpaqueId.clear()
        activeOpaqueId = null
    }

    fun resolveAndValidateLength(uri: Uri): Long {
        val scheme = uri.scheme?.lowercase()
        return when (scheme) {
            null, "file" -> {
                val path = uri.path ?: throw IOException("Missing file path in $uri")
                val file = File(path)
                if (!DownloadFileAccess.isReadableFile(file)) {
                    throw IOException("File is not readable under Scoped Storage: ${file.name}")
                }
                file.length()
            }

            UsbVolumeUri.SCHEME -> {
                val ref = UsbVolumeUri.parse(uri)
                    ?: throw IOException("Malformed spatialfin-usb URI: $uri")
                val reader = usbObjectReader
                    ?: throw IOException("USB encrypted storage reader unavailable")
                reader.stat(ref.volumeId, ref.objectId)
            }

            ContentResolver.SCHEME_CONTENT -> {
                val resolver = context?.contentResolver
                    ?: throw IOException("ContentResolver unavailable for $uri")
                resolveSeekableContentLength(resolver, uri)
            }

            "http", "https" -> throw IllegalArgumentException(
                "Download this video first to host Nearby / Offline, or switch to the Jellyfin Server tab.",
            )

            else -> throw IllegalArgumentException("Unsupported host media URI scheme: $scheme")
        }
    }

    private fun resolveSeekableContentLength(resolver: ContentResolver, uri: Uri): Long {
        resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
            // Verify random-access seekability via Os.lseek before accepting SAF streams.
            try {
                Os.lseek(afd.fileDescriptor, 0L, OsConstants.SEEK_CUR)
            } catch (e: Exception) {
                throw IllegalArgumentException("SAF content URI is not seekable: $uri", e)
            }
            val afdLen = afd.length
            if (afdLen >= 0L) return afdLen
        } ?: throw IOException("Unable to open SAF content URI: $uri")

        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && !cursor.isNull(idx)) {
                    val size = cursor.getLong(idx)
                    if (size >= 0L) return size
                }
            }
        }
        throw IllegalArgumentException("SAF content URI reports unknown length and cannot be hosted")
    }

    private fun extractBoundedFontBundle(uri: Uri): ByteArray? {
        val fonts = runCatching { fontExtractor.extractFonts(uri.toString()) }
            .onFailure { Timber.w(it, "LocalSyncPlay: MKV font extraction failed for active item") }
            .getOrNull()
            .orEmpty()
        if (fonts.isEmpty()) return null
        return encodeFontBundle(fonts)
    }

    companion object {
        const val MAX_FONT_FILES: Int = 64
        const val MAX_TOTAL_FONT_BYTES: Int = 64 * 1024 * 1024
        private val FONT_BUNDLE_MAGIC = byteArrayOf('S'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(), 'B'.code.toByte())

        fun isLocallyHostableUri(uri: Uri): Boolean {
            val scheme = uri.scheme?.lowercase()
            return scheme == null ||
                scheme == "file" ||
                scheme == ContentResolver.SCHEME_CONTENT ||
                scheme == UsbVolumeUri.SCHEME
        }

        /**
         * Encodes validated `(fileName, bytes)` pairs into a single compact binary bundle
         * (`SFFB` magic + count + length-prefixed entries), enforcing 64 files / 64 MiB caps.
         */
        fun encodeFontBundle(fonts: List<Pair<String, ByteArray>>): ByteArray? {
            if (fonts.isEmpty()) return null
            val accepted = ArrayList<Pair<String, ByteArray>>(minOf(fonts.size, MAX_FONT_FILES))
            var totalBytes = 0
            for ((name, bytes) in fonts) {
                if (accepted.size >= MAX_FONT_FILES) break
                if (bytes.isEmpty() || totalBytes + bytes.size > MAX_TOTAL_FONT_BYTES) continue
                accepted += name to bytes
                totalBytes += bytes.size
            }
            if (accepted.isEmpty()) return null
            val baos = ByteArrayOutputStream(totalBytes + accepted.size * 64 + 16)
            DataOutputStream(baos).use { out ->
                out.write(FONT_BUNDLE_MAGIC)
                out.writeInt(accepted.size)
                for ((name, bytes) in accepted) {
                    val nameBytes = name.toByteArray(Charsets.UTF_8)
                    out.writeShort(nameBytes.size.coerceAtMost(0xFFFF))
                    out.write(nameBytes, 0, nameBytes.size.coerceAtMost(0xFFFF))
                    out.writeInt(bytes.size)
                    out.write(bytes)
                }
            }
            return baos.toByteArray()
        }

        /** Decodes a `/fonts.bundle` payload back into `(fileName, bytes)` pairs in RAM. */
        fun decodeFontBundle(bundleBytes: ByteArray): List<Pair<String, ByteArray>> {
            if (bundleBytes.size < 8) return emptyList()
            DataInputStream(ByteArrayInputStream(bundleBytes)).use { inp ->
                val magic = ByteArray(4)
                inp.readFully(magic)
                if (!magic.contentEquals(FONT_BUNDLE_MAGIC)) return emptyList()
                val count = inp.readInt()
                if (count <= 0 || count > MAX_FONT_FILES) return emptyList()
                val result = ArrayList<Pair<String, ByteArray>>(count)
                var totalBytes = 0
                repeat(count) {
                    val nameLen = inp.readUnsignedShort()
                    val nameBytes = ByteArray(nameLen)
                    inp.readFully(nameBytes)
                    val dataLen = inp.readInt()
                    if (dataLen < 0 || totalBytes + dataLen > MAX_TOTAL_FONT_BYTES) {
                        return result
                    }
                    val data = ByteArray(dataLen)
                    inp.readFully(data)
                    totalBytes += dataLen
                    result += String(nameBytes, Charsets.UTF_8) to data
                }
                return result
            }
        }
    }
}
