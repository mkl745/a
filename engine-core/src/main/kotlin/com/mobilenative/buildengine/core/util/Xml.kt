package com.mobilenative.buildengine.core.util

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import java.io.InputStream
import javax.xml.parsers.DocumentBuilderFactory

object Xml {
    fun parse(file: File, namespaceAware: Boolean = false): Document = file.inputStream().use { parse(it, namespaceAware) }

    fun parse(input: InputStream, namespaceAware: Boolean = false): Document {
        val f = DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = namespaceAware
        runCatching { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { f.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { f.isExpandEntityReferences = false }
        return f.newDocumentBuilder().parse(input)
    }

    fun parseString(s: String, namespaceAware: Boolean = false): Document = parse(s.byteInputStream(), namespaceAware)

    /** Direct child elements (optionally filtered by local/tag name). */
    fun children(e: Element, name: String? = null): List<Element> {
        val out = ArrayList<Element>()
        var n: Node? = e.firstChild
        while (n != null) {
            if (n is Element && (name == null || n.tagName == name || n.localName == name)) out += n
            n = n.nextSibling
        }
        return out
    }

    fun child(e: Element, name: String): Element? = children(e, name).firstOrNull()

    fun childText(e: Element, name: String): String? = child(e, name)?.textContent?.trim()

    /** Serializes a DOM tree (portable: avoids javax.xml.transform differences between JVM and Android). */
    fun serialize(doc: Document, prefixes: Map<String, String> = mapOf("http://schemas.android.com/apk/res/android" to "android")): String {
        val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        write(doc.documentElement, sb, 0, prefixes)
        return sb.toString()
    }

    private fun attrName(a: Node, prefixes: Map<String, String>): String {
        val ns = a.namespaceURI
        val p = if (ns != null) prefixes[ns] else null
        return if (p != null && a.localName != null) "$p:${a.localName}" else a.nodeName
    }

    private fun write(e: Element, sb: StringBuilder, level: Int, prefixes: Map<String, String>) {
        val ind = "    ".repeat(level)
        sb.append(ind).append('<').append(e.tagName)
        val attrs = e.attributes
        val list = (0 until attrs.length).map { attrs.item(it) }.sortedWith(compareBy({ !it.nodeName.startsWith("xmlns") }, { it.nodeName != "android:name" }))
        if (level == 0) {
            for ((uri, p) in prefixes) if (list.none { it.nodeName == "xmlns:$p" }) sb.append("\n").append(ind).append("    xmlns:").append(p).append("=\"").append(uri).append('"')
        }
        for (a in list) {
            if (a.nodeName.startsWith("xmlns:") && level > 0) continue
            sb.append("\n").append(ind).append("    ").append(attrName(a, prefixes)).append("=\"").append(escape(a.nodeValue)).append('"')
        }
        val kids = (0 until e.childNodes.length).map { e.childNodes.item(it) }
            .filter { it is Element || (it.nodeType == Node.TEXT_NODE && it.nodeValue.isNotBlank()) || it.nodeType == Node.CDATA_SECTION_NODE }
        if (kids.isEmpty()) { sb.append(" />\n"); return }
        sb.append(">")
        if (kids.all { it !is Element }) {
            kids.forEach { sb.append(escape(it.nodeValue)) }
            sb.append("</").append(e.tagName).append(">\n")
            return
        }
        sb.append('\n')
        for (k in kids) {
            if (k is Element) write(k, sb, level + 1, prefixes) else sb.append(ind).append("    ").append(escape(k.nodeValue.trim())).append('\n')
        }
        sb.append(ind).append("</").append(e.tagName).append(">\n")
    }

    fun escape(s: String): String = buildString(s.length) {
        for (c in s) when (c) {
            '&' -> append("&amp;"); '<' -> append("&lt;"); '>' -> append("&gt;"); '"' -> append("&quot;")
            '\n' -> append("&#10;")
            else -> append(c)
        }
    }
}
