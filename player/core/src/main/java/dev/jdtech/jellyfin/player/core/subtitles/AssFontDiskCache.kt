package dev.jdtech.jellyfin.player.core.subtitles

import android.os.Process
import java.io.File
import java.security.MessageDigest
import timber.log.Timber

/**
 * Flat, crash-safe, multi-process-safe LRU disk cache for unencrypted remote Jellyfin ASS fonts.
 *
 * Layout: `<cacheDir>/ass_fonts/<sha256(serverId|mediaSourceId|index)>.font`
 *
 * Safety invariants:
 * - Zero SQLite/Room lock contention across `:main` and `:xrplayer` processes.
 * - Atomic writes via `<hash>.<pid>.<tid>.tmp` followed by POSIX `renameTo`, sweeping stale
 *   `.tmp` files older than [STALE_TMP_AGE_MS] (`5 minutes`).
 * - Eviction uses filesystem `lastModified()` timestamps updated on read hits.
 * - NEVER stores local/USB/SMB/encrypted downloads — remote unencrypted Jellyfin attachments only.
 */
class AssFontDiskCache(
    cacheDir: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES_STANDARD,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val dir = File(cacheDir, CACHE_DIR_NAME)

    fun cacheKey(serverId: String, mediaSourceId: String, attachmentIndex: Int): String {
        val raw = "$serverId|$mediaSourceId|$attachmentIndex"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
    }

    fun get(key: String): ByteArray? {
        val file = File(dir, "$key$FONT_SUFFIX")
        if (!file.isFile) return null
        return runCatching {
            val bytes = file.readBytes()
            if (!AssFontFilter.isValidFontMagic(bytes)) {
                file.delete()
                return null
            }
            file.setLastModified(clockMs())
            bytes
        }.onFailure { Timber.w(it, "subtitle: AssFontDiskCache read failed for key=%s", key.take(12)) }
            .getOrNull()
    }

    fun put(key: String, bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size.toLong() > maxBytes) return false
        if (!AssFontFilter.isValidFontMagic(bytes)) return false
        return runCatching {
            if (!dir.exists()) dir.mkdirs()
            val pid = runCatching { Process.myPid() }.getOrDefault(0)
            val tid = runCatching { Process.myTid() }.getOrDefault(0)
            val tmp = File(dir, "$key.$pid.$tid$TMP_SUFFIX")
            val target = File(dir, "$key$FONT_SUFFIX")
            try {
                tmp.writeBytes(bytes)
                tmp.setLastModified(clockMs())
                if (!tmp.renameTo(target)) {
                    // Fallback if destination exists on non-atomic filesystem
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) {
                        tmp.delete()
                        return false
                    }
                }
                target.setLastModified(clockMs())
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            }
            evictIfNeeded()
            true
        }.onFailure { Timber.w(it, "subtitle: AssFontDiskCache write failed for key=%s", key.take(12)) }
            .getOrDefault(false)
    }

    fun evictIfNeeded() {
        val files = dir.listFiles() ?: return
        val now = clockMs()
        val fontFiles = mutableListOf<File>()
        var totalBytes = 0L

        for (file in files) {
            if (!file.isFile) continue
            when {
                file.name.endsWith(TMP_SUFFIX) -> {
                    if (now - file.lastModified() >= STALE_TMP_AGE_MS) {
                        file.delete()
                    }
                }
                file.name.endsWith(FONT_SUFFIX) -> {
                    fontFiles.add(file)
                    totalBytes += file.length()
                }
            }
        }

        if (totalBytes <= maxBytes) return
        fontFiles.sortBy { it.lastModified() }
        for (file in fontFiles) {
            if (totalBytes <= maxBytes) break
            val len = file.length()
            if (file.delete()) {
                totalBytes -= len
            }
        }
    }

    fun currentSizeBytes(): Long {
        val files = dir.listFiles() ?: return 0L
        return files.filter { it.isFile && it.name.endsWith(FONT_SUFFIX) }.sumOf { it.length() }
    }

    companion object {
        const val CACHE_DIR_NAME = "ass_fonts"
        const val DEFAULT_MAX_BYTES_STANDARD = 128L * 1024L * 1024L // 128 MB (XR / Phone)
        const val DEFAULT_MAX_BYTES_TV = 32L * 1024L * 1024L        // 32 MB (Android TV)
        const val STALE_TMP_AGE_MS = 5L * 60L * 1000L               // 5 minutes

        private const val FONT_SUFFIX = ".font"
        private const val TMP_SUFFIX = ".tmp"
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        /**
         * Wipes the entire cached font directory. Invoked on logout, server/user switch,
         * App Lock, and PreWipeHook (sequenced after `:xrplayer` force-close).
         */
        fun clearAll(cacheDir: File) {
            runCatching {
                val target = File(cacheDir, CACHE_DIR_NAME)
                if (target.exists()) {
                    target.deleteRecursively()
                }
            }.onFailure { Timber.w(it, "subtitle: AssFontDiskCache.clearAll failed") }
        }
    }
}
