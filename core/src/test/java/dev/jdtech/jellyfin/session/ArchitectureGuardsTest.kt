package dev.jdtech.jellyfin.session

import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.isSyncableCompanionPreferenceKey
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Compile-and-CI architectural guard tests:
 * - R84 M8: every `AppPreferences.setValue` / `writeXrPlayerPrefsBatch` reachable from `:xrplayer`
 *   writes only keys in `AppPreferences.XR_PLAYER_PREF_KEYS` (or goes through a main-process
 *   `XrProcessPreferenceBridge` guard).
 * - R84 M5: `SessionActivationCoordinator` is the sole mutator of `jellyfinApi.api.update(...)`
 *   and `jellyfinApi.userId = ...` across all main source modules.
 */
class ArchitectureGuardsTest {

    private fun findRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        error("Could not locate repository root (settings.gradle.kts) from ${System.getProperty("user.dir")}")
    }

    private fun loadAppPreferencePropertyMap(root: File): Map<String, String> {
        val file = File(root, "settings/src/main/java/dev/jdtech/jellyfin/settings/domain/AppPreferences.kt")
        assertTrue("Missing AppPreferences.kt at ${file.absolutePath}", file.isFile)
        val text = file.readText()
        val declRegex = Regex(
            """val\s+([A-Za-z0-9_]+)\b[^=]*?(?:=\s*|get\(\)\s*=\s*)Preference(?:<[^>]+>)?\(\s*"([^"]+)"""",
        )
        val map = LinkedHashMap<String, String>()
        for (match in declRegex.findAll(text)) {
            map[match.groupValues[1]] = match.groupValues[2]
        }
        assertTrue("Expected parsed AppPreferences properties to be non-empty", map.isNotEmpty())
        val missingXrKeys = AppPreferences.XR_PLAYER_PREF_KEYS - map.values.toSet()
        assertTrue(
            "AppPreferences.XR_PLAYER_PREF_KEYS contains unmapped keys: $missingXrKeys",
            missingXrKeys.isEmpty(),
        )
        return map
    }

    private fun extractBalancedCallArgs(text: String, openParenIndex: Int): String {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in openParenIndex until text.length) {
            val ch = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) {
                        return text.substring(openParenIndex + 1, i)
                    }
                }
            }
        }
        return text.substring(openParenIndex + 1)
    }

    @Test
    fun `xrplayer preference writes stay strictly inside AppPreferences 15-key XR allowlist`() {
        val root = findRepoRoot()
        val propMap = loadAppPreferencePropertyMap(root)
        val propRefRegex = Regex("""(?:appPreferences|prefs|preferences)\.(?!isMainProcess\b|isDebuggable\b)([A-Za-z0-9_]+)""")
        val writeCallRegex = Regex("""\b(?:setValue|writeXrPlayerPrefsBatch)\s*\(""")

        val violations = mutableListOf<String>()

        val xrDir = File(root, "player/xr/src/main/java")
        assertTrue("Missing ${xrDir.absolutePath}", xrDir.isDirectory)
        xrDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                val text = file.readText()
                val relPath = file.relativeTo(root).path
                for (match in writeCallRegex.findAll(text)) {
                    val openParen = text.indexOf('(', match.range.first)
                    val argsText = extractBalancedCallArgs(text, openParen)
                    val refs = propRefRegex.findAll(argsText).map { it.groupValues[1] }.toList()
                    val line = text.substring(0, match.range.first).count { it == '\n' } + 1
                    if (refs.isEmpty()) {
                        violations.add("$relPath:$line -> unresolved preference write in: ${argsText.trim()}")
                        continue
                    }
                    for (prop in refs) {
                        val key = propMap[prop]
                        if (key == null) {
                            violations.add("$relPath:$line -> unknown AppPreferences property '$prop'")
                        } else if (key !in AppPreferences.XR_PLAYER_PREF_KEYS) {
                            violations.add(
                                "$relPath:$line -> property '$prop' ('$key') is NOT in AppPreferences.XR_PLAYER_PREF_KEYS; route via XrProcessPreferenceBridge",
                            )
                        }
                    }
                }
            }

        // Shared player/local writes must also either target XR_PLAYER_PREF_KEYS or be gated by isMainProcess + XrProcessPreferenceBridge.NoOp
        val localDir = File(root, "player/local/src/main/java")
        assertTrue("Missing ${localDir.absolutePath}", localDir.isDirectory)
        localDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                val text = file.readText()
                val relPath = file.relativeTo(root).path
                for (match in writeCallRegex.findAll(text)) {
                    val openParen = text.indexOf('(', match.range.first)
                    val argsText = extractBalancedCallArgs(text, openParen)
                    val line = text.substring(0, match.range.first).count { it == '\n' } + 1
                    val refs = propRefRegex.findAll(argsText).map { it.groupValues[1] }.toList()
                    for (prop in refs) {
                        val key = propMap[prop] ?: continue
                        if (key !in AppPreferences.XR_PLAYER_PREF_KEYS) {
                            val precedingContext = text.substring((match.range.first - 250).coerceAtLeast(0), match.range.first)
                            val hasMainGuard =
                                precedingContext.contains("isMainProcess") &&
                                    precedingContext.contains("XrProcessPreferenceBridge.NoOp")
                            if (!hasMainGuard) {
                                violations.add(
                                    "$relPath:$line -> unguarded non-XR preference write '$prop' ('$key') reachable from :xrplayer",
                                )
                            }
                        }
                    }
                }
            }

        assertTrue(
            "Found disallowed AppPreferences writes from :xrplayer code paths:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `SessionActivationCoordinator is the sole mutator of jellyfinApi active session and userId`() {
        val root = findRepoRoot()
        val modules = listOf(
            "app/unified",
            "companion/host",
            "core",
            "data",
            "fcast",
            "fcast/session-ui",
            "glasses",
            "glasses/render",
            "localsync",
            "modes/audio",
            "modes/film",
            "modes/music",
            "player/beam",
            "player/core",
            "player/local",
            "player/session",
            "player/tv",
            "player/xr",
            "plugins",
            "plugins/contract",
            "plugins/runtime",
            "plugins/ui",
            "sendspin",
            "settings",
            "setup",
            "shell/beam",
            "shell/tv",
        )
        val allowedPaths = setOf(
            "core/src/main/java/dev/jdtech/jellyfin/session/SessionActivationCoordinator.kt",
            "data/src/main/java/dev/jdtech/jellyfin/api/JellyfinApi.kt",
        )
        val mutationRegex = Regex("""\.api\.update\s*\(|\bjellyfinApi\.userId\s*=(?!=)""")
        val violations = mutableListOf<String>()

        for (mod in modules) {
            val srcDir = File(root, "$mod/src/main/java")
            if (!srcDir.isDirectory) continue
            srcDir.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { file ->
                    val relPath = file.relativeTo(root).path
                    if (relPath in allowedPaths) return@forEach
                    file.readLines().forEachIndexed { idx, rawLine ->
                        val trimmed = rawLine.trim()
                        if (trimmed.startsWith("//") || trimmed.startsWith("*")) return@forEachIndexed
                        val codePart = trimmed.substringBefore("//")
                        if (mutationRegex.containsMatchIn(codePart)) {
                            violations.add("$relPath:${idx + 1} -> $trimmed")
                        }
                    }
                }
        }

        assertTrue(
            "Found unauthorized JellyfinApi active session mutations outside SessionActivationCoordinator:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `tv and xr library modules never import glasses modules`() {
        val root = findRepoRoot()
        val isolatedModules = listOf("player/tv", "shell/tv", "player/xr")
        val violations = mutableListOf<String>()
        val forbiddenImport = Regex("""^\s*import\s+dev\.spatialfin\.glasses\b""")

        for (mod in isolatedModules) {
            val srcDir = File(root, "$mod/src/main/java")
            if (!srcDir.isDirectory) continue
            srcDir.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { file ->
                    val relPath = file.relativeTo(root).path
                    file.readLines().forEachIndexed { idx, line ->
                        if (forbiddenImport.containsMatchIn(line)) {
                            violations.add("$relPath:${idx + 1} -> ${line.trim()}")
                        }
                    }
                }
        }

        assertTrue(
            "Found forbidden dev.spatialfin.glasses imports in TV/XR modules:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `localsync module stays free of Play Services, ML Kit, media3-database, and jmdns`() {
        val root = findRepoRoot()
        val buildGradle = File(root, "localsync/build.gradle.kts")
        assertTrue("Missing localsync/build.gradle.kts", buildGradle.isFile)
        val buildText = buildGradle.readText()
        val forbiddenDeps = listOf("play-services", "mlkit", "media3.database", "media3-database", "jmdns", "zxing")
        for (token in forbiddenDeps) {
            assertFalse("localsync/build.gradle.kts must not depend on '$token'", buildText.contains(token, ignoreCase = true))
        }
        val srcDir = File(root, "localsync/src/main/java")
        assertTrue("Missing localsync/src/main/java", srcDir.isDirectory)
        val violations = mutableListOf<String>()
        val forbiddenImport = Regex("""^\s*import\s+(com\.google\.android\.gms|com\.google\.mlkit|javax\.jmdns)\b""")
        srcDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                val relPath = file.relativeTo(root).path
                file.readLines().forEachIndexed { idx, line ->
                    if (forbiddenImport.containsMatchIn(line)) {
                        violations.add("$relPath:${idx + 1} -> ${line.trim()}")
                    }
                }
            }
        assertTrue(
            "Found forbidden imports in :localsync:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun `glasses and audio route preferences stay excluded from XR allowlist and Companion sync`() {
        val root = findRepoRoot()
        val propMap = loadAppPreferencePropertyMap(root)
        assertEquals(
            "AppPreferences.XR_PLAYER_PREF_KEYS must remain the exact 15-key allowlist",
            15,
            AppPreferences.XR_PLAYER_PREF_KEYS.size,
        )
        val deviceLocalGlassesKeys = propMap.values.filter { key ->
            key.startsWith("pref_glasses_") || key == "pref_audio_route_sync_profiles_json"
        }
        assertEquals(
            "Expected all 10 device-local glasses/route preference keys",
            10,
            deviceLocalGlassesKeys.size,
        )
        for (key in deviceLocalGlassesKeys) {
            assertFalse(
                "Device-local key '$key' must not be in XR_PLAYER_PREF_KEYS",
                key in AppPreferences.XR_PLAYER_PREF_KEYS,
            )
            assertFalse(
                "Device-local key '$key' must not be Companion-syncable",
                isSyncableCompanionPreferenceKey(key),
            )
        }
    }

    @Test
    fun `plugin module boundaries stay acyclic and isolate plugins-runtime and TV shell`() {
        val root = findRepoRoot()
        val projectRefRegex = Regex("""project\("(:[^"]+)"\)|projects\.([A-Za-z0-9_.]+)""")

        fun directDeps(modulePath: String): Set<String> {
            val gradleFile = File(root, "${modulePath.removePrefix(":").replace(':', '/')}/build.gradle.kts")
            if (!gradleFile.isFile) return emptySet()
            val text = gradleFile.readText()
            val deps = mutableSetOf<String>()
            for (m in projectRefRegex.findAll(text)) {
                val explicit = m.groupValues[1]
                if (explicit.isNotEmpty()) {
                    deps += explicit
                } else {
                    val accessor = m.groupValues[2]
                    if (accessor.isNotEmpty()) {
                        deps += ":" + accessor.replace('.', ':')
                    }
                }
            }
            return deps
        }

        fun transitiveDeps(start: String): Set<String> {
            val visited = mutableSetOf<String>()
            val queue = ArrayDeque<String>()
            queue.addAll(directDeps(start))
            while (queue.isNotEmpty()) {
                val next = queue.removeFirst()
                if (visited.add(next)) {
                    queue.addAll(directDeps(next))
                }
            }
            return visited
        }

        // (a) No module outside :app:unified may depend directly or transitively on :plugins:runtime
        val isolatedFromRuntime = listOf(
            ":player:xr",
            ":plugins:ui",
            ":shell:beam",
            ":shell:tv",
            ":modes:film",
            ":player:local",
            ":player:core",
            ":core",
            ":setup",
        )
        for (mod in isolatedFromRuntime) {
            assertFalse(
                "$mod must have zero direct or transitive dependency on :plugins:runtime",
                ":plugins:runtime" in transitiveDeps(mod),
            )
        }

        // (b) No CameraX or ML Kit in contract/runtime/ui/player:core/player:local
        val noCameraModules = listOf("plugins/contract", "plugins/runtime", "plugins/ui", "player/core", "player/local")
        for (mod in noCameraModules) {
            val buildText = File(root, "$mod/build.gradle.kts").readText()
            assertFalse("$mod must not depend on CameraX", buildText.contains("camera", ignoreCase = true))
            assertFalse("$mod must not depend on ML Kit", buildText.contains("mlkit", ignoreCase = true))
        }

        // (c) :shell:tv must not depend on :plugins:ui and must not import CameraX or WebView
        assertFalse(":shell:tv must not depend on :plugins:ui", ":plugins:ui" in transitiveDeps(":shell:tv"))
        val tvSrc = File(root, "shell/tv/src/main/java")
        val forbiddenTvImport = Regex("""^\s*import\s+(androidx\.camera|android\.webkit)\b""")
        val tvViolations = mutableListOf<String>()
        tvSrc.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                file.readLines().forEachIndexed { idx, line ->
                    if (forbiddenTvImport.containsMatchIn(line)) {
                        tvViolations += "${file.relativeTo(root).path}:${idx + 1} -> ${line.trim()}"
                    }
                }
            }
        assertTrue("Forbidden CameraX/WebView imports in :shell:tv:\n${tvViolations.joinToString("\n")}", tvViolations.isEmpty())
    }
}
