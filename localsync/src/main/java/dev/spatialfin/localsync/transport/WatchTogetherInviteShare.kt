package dev.spatialfin.localsync.transport

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.IntentCompat
import java.io.File
import timber.log.Timber

/**
 * Offline Quick Share / Android Sharesheet invite helper for Local Watch Together.
 *
 * Shares a client-only HTTPS App Link (`https://spatialfin.martinez.fyi/watch-together#<payload>`)
 * via `Intent.ACTION_SEND` (`text/plain`). Quick Share classifies it as a Link, transfers it 100%
 * offline over Bluetooth / Wi-Fi Direct (including Pixel proximity Quick Share), and displays an
 * **Open** action on the receiver that launches SpatialFin directly without touching Google Wallet
 * or sending the `#fragment` secret to any web server.
 */
object WatchTogetherInviteShare {
    const val MIME_TYPE = "application/vnd.spatialfin.watch-together"
    const val FILE_EXTENSION = ".sfwt"
    const val FILE_PROVIDER_SUFFIX = ".watchtogether.fileprovider"
    const val INVITE_WEB_HOST = "spatialfin.martinez.fyi"
    const val INVITE_WEB_PATH = "/watch-together"
    private const val INVITE_DIR = "watch_together"
    private const val INVITE_FILENAME = "SpatialFin-WatchParty.sfwt"
    private const val DEEP_LINK_SCHEME = "spatialfin"
    private const val DEEP_LINK_HOST = "watch-together"
    private const val MAX_INVITE_BYTES = 4096

    /** Builds a client-only App Link whose `#fragment` never leaves the device in HTTP requests. */
    fun buildInviteUrl(qrPayloadText: String): String {
        val clean = qrPayloadText.trim()
        return Uri.Builder()
            .scheme("https")
            .authority(INVITE_WEB_HOST)
            .path(INVITE_WEB_PATH)
            .fragment(clean)
            .build()
            .toString()
    }

    fun writeInviteFile(context: Context, qrPayloadText: String): File {
        val dir = File(context.cacheDir, INVITE_DIR).apply { mkdirs() }
        val file = File(dir, INVITE_FILENAME)
        file.writeText(qrPayloadText.trim(), Charsets.UTF_8)
        return file
    }

    fun clearInviteFiles(context: Context) {
        runCatching {
            val dir = File(context.cacheDir, INVITE_DIR)
            if (dir.exists()) {
                dir.listFiles()?.forEach { it.delete() }
            }
        }
    }

    private const val SAMSUNG_QUICK_SHARE_PACKAGE = "com.samsung.android.app.sharelive"

    /**
     * Builds an Android Sharesheet chooser (`Intent.ACTION_SEND`, `text/plain`) carrying the
     * Watch Together App Link so Quick Share recognizes it as a Link (with a 1-tap **Open** button
     * on the receiving device, 100% offline).
     */
    fun createQuickShareIntent(
        context: Context,
        qrPayloadText: String,
        title: String? = null,
    ): Intent {
        val sendIntent = buildShareSendIntent(qrPayloadText, title)
        return Intent.createChooser(sendIntent, "Share Watch Party via Quick Share")
    }

    /**
     * Builds an XR-safe Quick Share launch intent.
     *
     * Inside an Android XR Full Space Activity (`XrPlayerActivity`), `Subspace` disables the task's
     * 2D `mainPanelEntity`, so launching a share target inside the same task renders on an
     * invisible surface. Adding [Intent.FLAG_ACTIVITY_NEW_TASK] launches Quick Share in its own
     * visible floating XR window; when Samsung Quick Share (`com.samsung.android.app.sharelive`) is
     * installed, we target it directly to skip the generic Android Sharesheet.
     */
    fun createXrQuickShareIntent(
        context: Context,
        qrPayloadText: String,
        title: String? = null,
    ): Intent {
        val directQuickShare = buildShareSendIntent(qrPayloadText, title).apply {
            setPackage(SAMSUNG_QUICK_SHARE_PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val resolved = runCatching {
            context.packageManager.resolveActivity(directQuickShare, 0)
        }.getOrNull()
        if (resolved != null) {
            return directQuickShare
        }
        return Intent.createChooser(
            buildShareSendIntent(qrPayloadText, title),
            "Share Watch Party via Quick Share",
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun buildShareSendIntent(
        qrPayloadText: String,
        title: String?,
    ): Intent {
        val inviteUrl = buildInviteUrl(qrPayloadText)
        val shareTitle = title?.takeIf { it.isNotBlank() }?.let { "Watch Together: $it" }
            ?: "SpatialFin Watch Party"

        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, inviteUrl)
            putExtra(Intent.EXTRA_TITLE, shareTitle)
            putExtra(Intent.EXTRA_SUBJECT, shareTitle)
        }
    }

    /**
     * Extracts and validates a Watch Together pairing payload from an incoming `ACTION_VIEW` or
     * `ACTION_SEND` Intent (Quick Share App Link, `spatialfin://watch-together`, or `.sfwt` file).
     */
    fun extractInvitePayload(context: Context, intent: Intent?): String? {
        if (intent == null) return null
        val action = intent.action ?: return null

        if (action == Intent.ACTION_VIEW) {
            val uri = intent.data ?: return null
            // 1. HTTPS App Link: https://spatialfin.martinez.fyi/watch-together#<payload>
            if ((uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("http", ignoreCase = true)) &&
                uri.host.equals(INVITE_WEB_HOST, ignoreCase = true) &&
                uri.path.orEmpty().startsWith(INVITE_WEB_PATH, ignoreCase = true)
            ) {
                val raw = uri.fragment ?: uri.getQueryParameter("p") ?: return null
                return validateRawPayload(raw)
            }
            // 2. Custom deep link: spatialfin://watch-together?p=<payload>
            if (uri.scheme.equals(DEEP_LINK_SCHEME, ignoreCase = true) &&
                uri.host.equals(DEEP_LINK_HOST, ignoreCase = true)
            ) {
                val raw = uri.getQueryParameter("p") ?: uri.fragment ?: return null
                return validateRawPayload(raw)
            }
            // 3. `.sfwt` file (or custom MIME type)
            if (!looksLikeInviteUri(context, uri, intent.type)) return null
            val raw = readCappedText(context, uri) ?: return null
            return validateRawPayload(raw)
        }

        if (action == Intent.ACTION_SEND) {
            val streamUri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            if (streamUri != null && looksLikeInviteUri(context, streamUri, intent.type)) {
                val raw = readCappedText(context, streamUri)
                if (raw != null) return validateRawPayload(raw)
            }
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!text.isNullOrBlank()) {
                return extractInviteFromText(text)
            }
        }

        return null
    }

    /**
     * Extracts a valid Watch Together pairing payload from pasted/shared text (either a raw `sfwt:`
     * / JSON payload or a `https://spatialfin.martinez.fyi/watch-together#...` / `spatialfin://` link).
     */
    fun extractInviteFromText(text: String?): String? {
        val trimmed = text?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > MAX_INVITE_BYTES) return null
        validateRawPayload(trimmed)?.let { return it }
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null
        val candidate = uri.fragment ?: uri.getQueryParameter("p") ?: return null
        return validateRawPayload(candidate)
    }

    internal fun validateRawPayload(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_INVITE_BYTES) return null
        if (PairingCodec.decodeQrPayload(trimmed) is QrDecodeResult.Valid) {
            return trimmed
        }
        // Handle percent-encoded payloads if a link handler re-encoded the fragment.
        val unescaped = runCatching { Uri.decode(trimmed) }.getOrNull()?.trim()
        if (!unescaped.isNullOrEmpty() && unescaped != trimmed &&
            PairingCodec.decodeQrPayload(unescaped) is QrDecodeResult.Valid
        ) {
            return unescaped
        }
        return null
    }

    private fun looksLikeInviteUri(context: Context, uri: Uri, intentMime: String?): Boolean {
        if (intentMime.equals(MIME_TYPE, ignoreCase = true)) return true
        val resolvedMime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        if (resolvedMime.equals(MIME_TYPE, ignoreCase = true)) return true
        val path = uri.lastPathSegment.orEmpty()
        if (path.endsWith(FILE_EXTENSION, ignoreCase = true)) return true
        val displayName = resolveDisplayName(context, uri)
        if (displayName?.endsWith(FILE_EXTENSION, ignoreCase = true) == true) return true
        return false
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? =
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()

    private fun readCappedText(context: Context, uri: Uri): String? =
        runCatching {
            val stream = when (uri.scheme?.lowercase()) {
                "file" -> uri.path?.let { File(it).inputStream() }
                else -> context.contentResolver.openInputStream(uri)
            } ?: return null
            stream.use { input ->
                val buffer = ByteArray(MAX_INVITE_BYTES + 1)
                var total = 0
                while (total < buffer.size) {
                    val read = input.read(buffer, total, buffer.size - total)
                    if (read <= 0) break
                    total += read
                }
                if (total <= 0 || total > MAX_INVITE_BYTES) return null
                String(buffer, 0, total, Charsets.UTF_8)
            }
        }.onFailure { err ->
            Timber.w(err, "LocalSyncPlay: failed to read Watch Together invite URI %s", uri)
        }.getOrNull()
}
