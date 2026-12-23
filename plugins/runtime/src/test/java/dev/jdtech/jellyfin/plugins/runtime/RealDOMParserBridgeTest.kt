package dev.jdtech.jellyfin.plugins.runtime

import dev.jdtech.jellyfin.plugins.runtime.bridge.RealDOMParserBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RealDOMParserBridgeTest {

    @Test
    fun `supports full DOM traversal and bounds 1000 parses to MAX_HANDLES`() {
        val bridge = RealDOMParserBridge()
        bridge.beginInvocation()
        val doc = bridge.parse("""<html><body><div id="root" class="a b" data-video-id="v99"><span class="t">Hello</span><p>World</p></div></body></html>""")
        val root = bridge.getElementById(doc, "root")
        assertNotNull(root)
        assertEquals("DIV", bridge.getTagName(root!!))
        assertEquals("v99", bridge.getAttribute(root, "data-video-id"))
        val span = bridge.querySelector(root, "span.t")!!
        assertEquals("Hello", bridge.getTextContent(span))
        val next = bridge.getNextElementSibling(span)!!
        assertEquals("World", bridge.getTextContent(next))
        val parent = bridge.getParent(span)!!
        assertEquals("root", bridge.getAttribute(parent, "id"))
        bridge.endInvocation()
        assertEquals(0, bridge.activeHandleCount())

        // 1,000 parses without endInvocation must stay capped at MAX_HANDLES (512)
        val firstHandle = bridge.parse("<p>0</p>")
        repeat(1_000) { i ->
            bridge.parse("<p>$i</p>")
        }
        assertTrue(bridge.activeHandleCount() <= RealDOMParserBridge.MAX_HANDLES)

        // Evicted handle throws typed DOM_HANDLE_EVICTED error
        var evicted = false
        try {
            bridge.getTextContent(firstHandle)
        } catch (e: IllegalStateException) {
            evicted = e.message?.contains("DOM_HANDLE_EVICTED") == true
        }
        assertTrue("Expected DOM_HANDLE_EVICTED for oldest evicted handle", evicted)
        bridge.close()
    }
}
