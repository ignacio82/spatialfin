package dev.jdtech.jellyfin.plugins.runtime

import dev.jdtech.jellyfin.plugins.contract.PluginErrorCode
import dev.jdtech.jellyfin.plugins.contract.PluginRuntimeException
import dev.jdtech.jellyfin.plugins.runtime.bridge.RealUtilitiesBridge
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickJsRuntimeSecurityTest {

    private fun loadShim(name: String): String {
        val path = File("src/main/assets/plugins/shims/$name")
        return path.readText()
    }

    private suspend fun createHardenedRuntime(allowEval: Boolean): QuickJsRuntime {
        val tracker = ActiveCallTracker()
        val rt = QuickJsRuntime(
            pluginId = "sec-test",
            pluginVersion = 1,
            memoryLimitBytes = QuickJsRuntime.PHONE_XR_HEAP_LIMIT_BYTES,
            maxStackBytes = QuickJsRuntime.PHONE_XR_STACK_LIMIT_BYTES,
            activeCallTracker = tracker,
        )
        val util = RealUtilitiesBridge("sec-test") {}
        rt.bindObject(
            "utilitiesBridge",
            mapOf(
                "uuid" to { _ -> util.uuid() },
                "randomBytes" to { args -> util.randomBytes((args.getOrNull(0) as? Number)?.toInt() ?: 0) },
                "toBase64" to { _ -> "" },
                "fromBase64" to { _ -> IntArray(0) },
                "btoa" to { args -> util.btoa(args[0].toString()) },
                "atob" to { args -> util.atob(args[0].toString()) },
                "stringToBytes" to { args -> util.stringToBytes(args[0].toString()) },
                "bytesToString" to { _ -> "" },
                "md5String" to { args -> util.md5String(args[0].toString()) },
                "sha1" to { args -> util.sha1(args[0].toString()) },
                "sha256" to { args -> util.sha256(args[0].toString()) },
                "hmacSha256" to { args -> util.hmacSha256(args[0].toString(), args[1].toString()) },
                "log" to { _ -> null },
            ),
        )
        rt.evaluate(loadShim("01_web_polyfills.js"), filename = "01_web_polyfills.js")
        rt.evaluate(
            """__spatialfinInitPlugin({ id: "sec-test", allowUrls: ["example.com"], allowEval: $allowEval }, {}, $allowEval);""",
            filename = "init.js",
        )
        return rt
    }

    @Test
    fun `allowEval false blocks all 5 dynamic code paths while preserving instanceof Function`() = runBlocking {
        val rt = createHardenedRuntime(allowEval = false)
        try {
            val instanceofOk = rt.evaluate("(function(){}) instanceof Function") as Boolean
            assertTrue("fn instanceof Function must keep working", instanceofOk)

            val vectors = listOf(
                "eval('1+1')",
                "new Function('return 1')()",
                "Function('return 1')()",
                "(function(){}).constructor('return 1')()",
                "(async function(){}).constructor('return 1')()",
                "(function*(){}).constructor('return 1')()",
                "(async function*(){}).constructor('return 1')()",
                "setTimeout('1+1', 100)",
            )
            for (expr in vectors) {
                var denied = false
                try {
                    rt.evaluate(expr)
                } catch (e: PluginRuntimeException) {
                    denied = e.code == PluginErrorCode.EVAL_DENIED
                }
                assertTrue("Expected EVAL_DENIED for: $expr", denied)
            }
        } finally {
            rt.close()
        }
    }

    @Test
    fun `plugin config is deep frozen and primordial JSON parse resists poisoning`() = runBlocking {
        val rt = createHardenedRuntime(allowEval = false)
        try {
            val result = rt.evaluate(
                """
                (function() {
                    try { plugin.config.allowUrls.push("evil.com"); } catch (_) {}
                    globalThis.JSON.parse = function() { return { poisoned: true }; };
                    const parsed = __spatialfinParseJson('{"safe":42}');
                    return plugin.config.allowUrls.length === 1 && parsed.safe === 42 && !parsed.poisoned;
                })()
                """.trimIndent(),
            ) as Boolean
            assertTrue("Expected deep-frozen config and primordial JSON.parse immunity", result)
        } finally {
            rt.close()
        }
    }

    @Test
    fun `utilities log redacts query strings bearer tokens and auth headers`() {
        val raw = "GET https://cdn.example.com/seg.ts?token=supersecret&sig=123 Authorization: Bearer abc.def.ghi cookie=sess_999"
        val redacted = RealUtilitiesBridge.redactLogLine(raw)
        assertFalse(redacted.contains("supersecret"))
        assertFalse(redacted.contains("abc.def.ghi"))
        assertFalse(redacted.contains("sess_999"))
        assertTrue(redacted.contains("?<redacted>"))
        assertTrue(redacted.contains("Authorization:<redacted>"))
        assertTrue(RealUtilitiesBridge.redactLogLine("using Bearer tok_9876").contains("Bearer <redacted>"))
    }

    @Test
    fun `URL and URLSearchParams polyfills parse and mutate URLs cleanly`() = runBlocking {
        val rt = createHardenedRuntime(allowEval = false)
        try {
            val href = rt.evaluate(
                """
                (function() {
                    const u = new URL('/watch?v=abc&list=1', 'https://video.example.org:8443/base');
                    u.searchParams.set('t', '42');
                    return u.origin + '|' + u.hostname + '|' + u.port + '|' + u.searchParams.get('v') + '|' + u.searchParams.get('t');
                })()
                """.trimIndent(),
            ) as String
            assertEquals("https://video.example.org:8443|video.example.org|8443|abc|42", href)
        } finally {
            rt.close()
        }
    }
}
