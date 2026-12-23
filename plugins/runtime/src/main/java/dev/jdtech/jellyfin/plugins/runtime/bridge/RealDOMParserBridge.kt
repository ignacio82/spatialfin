package dev.jdtech.jellyfin.plugins.runtime.bridge

import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser

/**
 * Bounded Jsoup DOM bridge with invocation-scoped handle cleanup, `512`-handle LRU eviction,
 * `8 MiB` HTML input cap, and bounded CSS selector query length.
 *
 * Accessing an evicted or closed handle throws `IllegalStateException("DOM_HANDLE_EVICTED: ...")`.
 */
class RealDOMParserBridge : AutoCloseable {
    private val json = Json { encodeDefaults = true }
    private val lock = Any()
    private val idCounter = AtomicLong(1L)

    // Access-ordered LRU arena bounded to MAX_HANDLES
    private val handles = object : LinkedHashMap<String, Node>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Node>?): Boolean =
            size > MAX_HANDLES
    }
    private val invocationHandles = ArrayDeque<MutableList<String>>()

    @Serializable
    internal data class DomAttribute(val name: String, val value: String)

    fun beginInvocation() {
        synchronized(lock) {
            invocationHandles.addLast(mutableListOf())
        }
    }

    fun endInvocation() {
        synchronized(lock) {
            val frame = invocationHandles.removeLastOrNull() ?: return
            for (h in frame) {
                handles.remove(h)
            }
        }
    }

    fun activeHandleCount(): Int = synchronized(lock) { handles.size }

    fun parse(html: String, type: String = "text/html"): String {
        val bytes = html.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_HTML_BYTES) {
            "HTML input exceeds $MAX_HTML_BYTES byte limit"
        }
        val doc: Document = if (type.contains("xml", ignoreCase = true) && !type.contains("html", ignoreCase = true)) {
            Jsoup.parse(html, "", Parser.xmlParser())
        } else {
            Jsoup.parse(html)
        }
        return register(doc)
    }

    fun querySelector(handle: String, selector: String): String? {
        validateSelector(selector)
        val el = requireElement(handle) ?: return null
        val found = runCatching { el.selectFirst(selector) }.getOrNull() ?: return null
        return register(found)
    }

    fun querySelectorAllJson(handle: String, selector: String): String {
        validateSelector(selector)
        val el = requireElement(handle) ?: return "[]"
        val list = runCatching { el.select(selector) }.getOrNull()?.take(MAX_QUERY_RESULTS).orEmpty()
        return json.encodeToString(list.map { register(it) })
    }

    fun getElementsByTagNameJson(handle: String, tag: String): String {
        val el = requireElement(handle) ?: return "[]"
        val list = el.getElementsByTag(tag).take(MAX_QUERY_RESULTS)
        return json.encodeToString(list.map { register(it) })
    }

    fun getElementsByClassNameJson(handle: String, cls: String): String {
        val el = requireElement(handle) ?: return "[]"
        val list = el.getElementsByClass(cls).take(MAX_QUERY_RESULTS)
        return json.encodeToString(list.map { register(it) })
    }

    fun getElementById(handle: String, id: String): String? {
        val el = requireElement(handle) ?: return null
        val found = el.getElementById(id) ?: return null
        return register(found)
    }

    fun getAttribute(handle: String, name: String): String? {
        val node = requireNode(handle)
        return if (node.hasAttr(name)) node.attr(name) else null
    }

    fun getAttributesJson(handle: String): String {
        val node = requireNode(handle)
        val attrs = node.attributes().map { DomAttribute(it.key, it.value) }
        return json.encodeToString(attrs)
    }

    fun getChildrenJson(handle: String): String {
        val el = requireElement(handle) ?: return "[]"
        return json.encodeToString(el.children().take(MAX_QUERY_RESULTS).map { register(it) })
    }

    fun getChildNodesJson(handle: String): String {
        val node = requireNode(handle)
        return json.encodeToString(node.childNodes().take(MAX_QUERY_RESULTS).map { register(it) })
    }

    fun getParent(handle: String): String? =
        requireNode(handle).parent()?.let { register(it) }

    fun getNextSibling(handle: String): String? =
        requireNode(handle).nextSibling()?.let { register(it) }

    fun getPreviousSibling(handle: String): String? =
        requireNode(handle).previousSibling()?.let { register(it) }

    fun getNextElementSibling(handle: String): String? =
        requireElement(handle)?.nextElementSibling()?.let { register(it) }

    fun getPreviousElementSibling(handle: String): String? =
        requireElement(handle)?.previousElementSibling()?.let { register(it) }

    fun getTagName(handle: String): String =
        (requireNode(handle) as? Element)?.tagName()?.uppercase() ?: ""

    fun getNodeName(handle: String): String =
        when (val node = requireNode(handle)) {
            is Document -> "#document"
            is TextNode -> "#text"
            is Element -> node.tagName().uppercase()
            else -> node.nodeName()
        }

    fun getNodeType(handle: String): Int =
        when (requireNode(handle)) {
            is Element -> 1
            is TextNode -> 3
            is Document -> 9
            else -> 0
        }

    fun getTextContent(handle: String): String =
        when (val node = requireNode(handle)) {
            is Element -> node.text()
            is TextNode -> node.wholeText
            else -> node.outerHtml()
        }

    fun getInnerHtml(handle: String): String =
        (requireNode(handle) as? Element)?.html() ?: ""

    fun getOuterHtml(handle: String): String =
        requireNode(handle).outerHtml()

    fun closeHandle(handle: String) {
        synchronized(lock) {
            handles.remove(handle)
        }
    }

    override fun close() {
        synchronized(lock) {
            handles.clear()
            invocationHandles.clear()
        }
    }

    private fun register(node: Node): String = synchronized(lock) {
        val id = "dom_${idCounter.getAndIncrement()}"
        handles[id] = node
        invocationHandles.lastOrNull()?.add(id)
        id
    }

    private fun requireNode(handle: String): Node = synchronized(lock) {
        handles[handle] ?: throw IllegalStateException("DOM_HANDLE_EVICTED: handle '$handle' was evicted or disposed")
    }

    private fun requireElement(handle: String): Element? =
        requireNode(handle) as? Element

    private fun validateSelector(selector: String) {
        require(selector.length <= MAX_SELECTOR_LENGTH) {
            "CSS selector exceeds $MAX_SELECTOR_LENGTH character limit"
        }
    }

    companion object {
        const val MAX_HANDLES = 512
        const val MAX_HTML_BYTES = 8 * 1024 * 1024
        const val MAX_QUERY_RESULTS = 256
        const val MAX_SELECTOR_LENGTH = 512
    }
}
