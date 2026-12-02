package dev.jdtech.jellyfin.downloads

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID

/**
 * Scoped-Storage-safe file access checks and collision-free path resolution for
 * downloads stored in the shared `Download/SpatialFin` directory.
 *
 * Under Android 11+ Scoped Storage (FUSE / MediaProvider), `File.exists()` and
 * `File.length()` can return `true` / non-zero for files created by a previous
 * installation (`owner_package_name = NULL`) or a sibling build variant
 * (`dev.spatialfin` vs `dev.spatialfin.debug`), even though `open(O_RDONLY)`
 * fails with `EACCES` (Media3 `ERROR_CODE_IO_NO_PERMISSION`) and `rename()` /
 * `Files.move(..., REPLACE_EXISTING)` fails with `EPERM` (`Operation not
 * permitted`).
 */
object DownloadFileAccess {
    private val MODE_SUFFIX_REGEX =
        Regex("""^(.*?)_(original|transcoded|subtitle_[^.]+)(\.[A-Za-z0-9]+)$""")
    private val TRAILING_DISAMBIGUATOR_REGEX = Regex("""^(.*)_(\d+)$""")
    private const val MAX_COLLISION_ATTEMPTS = 999

    /**
     * Returns `true` only if [file] exists as a regular file and this process can
     * actually open it for reading (`open(O_RDONLY)`).
     */
    fun isReadableFile(file: File): Boolean {
        if (!file.exists() || !file.isFile) return false
        return try {
            FileInputStream(file).use { true }
        } catch (_: SecurityException) {
            false
        } catch (_: IOException) {
            false
        }
    }

    /**
     * Returns `true` if [file] does not exist yet (slot is free) OR exists as a
     * regular file that this process can open read-write without truncating it.
     *
     * Using `RandomAccessFile(file, "rw")` verifies both read and write ownership
     * under Android Scoped Storage (even when `READ_MEDIA_VIDEO` is granted,
     * another package's file rejects `O_RDWR`).
     */
    fun isWritableOrAvailable(file: File): Boolean {
        if (!file.exists()) return true
        if (!file.isFile) return false
        return try {
            RandomAccessFile(file, "rw").use { true }
        } catch (_: SecurityException) {
            false
        } catch (_: IOException) {
            false
        }
    }

    /**
     * Returns [preferredFinalFile] when both it and its sibling `.download` temp
     * file are available/writable by this process; otherwise returns a sibling
     * file with a numeric disambiguator (`_2`, `_3`, ...) inserted before the
     * `_original`/`_transcoded`/`_subtitle_*` mode suffix so naming invariants
     * (`TARGET_FILE_REGEX`, `endsWith("_transcoded.mp4")`, `_<itemId>_`) hold.
     */
    fun resolveAvailableFinalFile(
        preferredFinalFile: File,
        tempSuffix: String = DownloadStorageManager.DOWNLOAD_TEMP_SUFFIX,
        isPathAvailable: (File) -> Boolean = ::isWritableOrAvailable,
    ): File {
        if (isSlotAvailable(preferredFinalFile, tempSuffix, isPathAvailable)) {
            return preferredFinalFile
        }
        val parent = preferredFinalFile.parentFile
        val name = preferredFinalFile.name
        for (attempt in 2..MAX_COLLISION_ATTEMPTS) {
            val candidateName = disambiguateFileName(name, attempt.toString())
            val candidate = if (parent != null) File(parent, candidateName) else File(candidateName)
            if (isSlotAvailable(candidate, tempSuffix, isPathAvailable)) {
                return candidate
            }
        }
        val fallbackTag = UUID.randomUUID().toString().substringBefore('-')
        val fallbackName = disambiguateFileName(name, fallbackTag)
        return if (parent != null) File(parent, fallbackName) else File(fallbackName)
    }

    private fun isSlotAvailable(
        finalFile: File,
        tempSuffix: String,
        isPathAvailable: (File) -> Boolean,
    ): Boolean {
        val tempFile = File("${finalFile.path}$tempSuffix")
        return isPathAvailable(finalFile) && isPathAvailable(tempFile)
    }

    internal fun disambiguateFileName(fileName: String, suffix: String): String {
        val modeMatch = MODE_SUFFIX_REGEX.matchEntire(fileName)
        if (modeMatch != null) {
            val rawPrefix = modeMatch.groupValues[1]
            val basePrefix = stripNumericDisambiguator(rawPrefix)
            val mode = modeMatch.groupValues[2]
            val ext = modeMatch.groupValues[3]
            return "${basePrefix}_${suffix}_${mode}$ext"
        }
        val dotIndex = fileName.lastIndexOf('.')
        return if (dotIndex > 0) {
            val stem = stripNumericDisambiguator(fileName.substring(0, dotIndex))
            val ext = fileName.substring(dotIndex)
            "${stem}_${suffix}$ext"
        } else {
            val stem = stripNumericDisambiguator(fileName)
            "${stem}_${suffix}"
        }
    }

    private fun stripNumericDisambiguator(prefix: String): String {
        val match = TRAILING_DISAMBIGUATOR_REGEX.matchEntire(prefix) ?: return prefix
        val candidateBase = match.groupValues[1]
        // Only strip a trailing `_<small int>` that we previously appended as a disambiguator,
        // leaving meaningful suffixes intact when the prefix would become blank.
        return if (candidateBase.isNotBlank() && match.groupValues[2].toIntOrNull()?.let { it in 2..MAX_COLLISION_ATTEMPTS } == true) {
            candidateBase
        } else {
            prefix
        }
    }
}
