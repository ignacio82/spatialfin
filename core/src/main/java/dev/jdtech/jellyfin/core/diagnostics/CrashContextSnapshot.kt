package dev.jdtech.jellyfin.core.diagnostics

/**
 * Thread-safe, direct-call in-memory diagnostic snapshot appended to crash reports.
 *
 * Intentionally stores ONLY allowlisted metadata (`deviceClass`, `xrSpaceMode`, `sessionMode`,
 * and up to 20 simple route class names). Never intercepts Timber logs, performs no disk or
 * network I/O, and rejects URLs, query strings, usernames, hostnames, or route arguments.
 */
object CrashContextSnapshot {
    private const val MAX_RECENT_ROUTES = 20

    private val lock = Any()
    private var deviceClass: String? = null
    private var xrSpaceMode: String? = null
    private var sessionMode: String? = null
    private var glassesState: String? = null
    private var glassesRenderTier: String? = null
    private var glassesPidHex: String? = null
    private val recentRoutes = ArrayDeque<String>(MAX_RECENT_ROUTES)

    fun updateContext(
        deviceClass: String? = null,
        xrSpaceMode: String? = null,
        sessionMode: String? = null,
        glassesState: String? = null,
        glassesRenderTier: String? = null,
        glassesPidHex: String? = null,
    ) {
        synchronized(lock) {
            if (deviceClass != null) this.deviceClass = sanitizeToken(deviceClass)
            if (xrSpaceMode != null) this.xrSpaceMode = sanitizeToken(xrSpaceMode)
            if (sessionMode != null) this.sessionMode = sanitizeToken(sessionMode)
            if (glassesState != null) this.glassesState = sanitizeToken(glassesState)
            if (glassesRenderTier != null) this.glassesRenderTier = sanitizeToken(glassesRenderTier)
            if (glassesPidHex != null) this.glassesPidHex = sanitizePidHex(glassesPidHex)
        }
    }

    fun recordRoute(routeClassName: String) {
        val sanitized = sanitizeRouteClassName(routeClassName) ?: return
        synchronized(lock) {
            if (recentRoutes.size >= MAX_RECENT_ROUTES) {
                recentRoutes.removeFirst()
            }
            recentRoutes.addLast(sanitized)
        }
    }

    fun format(): String =
        synchronized(lock) {
            buildString {
                appendLine("Crash context:")
                appendLine("  DeviceClass: ${deviceClass ?: "unknown"}")
                appendLine("  XrSpaceMode: ${xrSpaceMode ?: "none"}")
                appendLine("  SessionMode: ${sessionMode ?: "unknown"}")
                if (glassesState != null || glassesRenderTier != null || glassesPidHex != null) {
                    appendLine("  GlassesState: ${glassesState ?: "none"}")
                    appendLine("  GlassesRenderTier: ${glassesRenderTier ?: "none"}")
                    appendLine("  GlassesPidHex: ${glassesPidHex ?: "none"}")
                }
                appendLine(
                    "  RecentRoutes (${recentRoutes.size}): ${
                        if (recentRoutes.isEmpty()) "none" else recentRoutes.joinToString(" -> ")
                    }"
                )
            }
        }

    fun snapshotRoutesForTesting(): List<String> =
        synchronized(lock) { recentRoutes.toList() }

    fun resetForTesting() {
        synchronized(lock) {
            deviceClass = null
            xrSpaceMode = null
            sessionMode = null
            glassesState = null
            glassesRenderTier = null
            glassesPidHex = null
            recentRoutes.clear()
        }
    }

    private fun sanitizeToken(raw: String): String {
        val trimmed = raw.trim()
        val safe = trimmed.takeWhile { it.isLetterOrDigit() || it == '_' || it == '-' }
        return safe.ifEmpty { "unknown" }
    }

    private fun sanitizePidHex(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.equals("none", ignoreCase = true)) return "none"
        return if (trimmed.length == 4 && trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            trimmed.lowercase()
        } else {
            "none"
        }
    }

    private fun sanitizeRouteClassName(raw: String): String? {
        val beforeQueryOrArgs =
            raw.substringBefore('?')
                .substringBefore('(')
                .substringBefore('/')
                .substringBefore('@')
                .trim()
        if (beforeQueryOrArgs.isEmpty()) return null
        val simpleName = beforeQueryOrArgs.substringAfterLast('.')
        if (simpleName.isEmpty()) return null
        if (!simpleName.all { it.isLetterOrDigit() || it == '_' || it == '$' }) return null
        return simpleName
    }
}
