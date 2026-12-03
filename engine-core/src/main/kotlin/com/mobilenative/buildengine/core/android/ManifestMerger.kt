package com.mobilenative.buildengine.core.android

import com.mobilenative.buildengine.core.model.BuildException
import com.mobilenative.buildengine.core.util.Xml
import org.w3c.dom.Attr
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File

/**
 * Android manifest merger implementing the rules apps rely on in practice:
 * priority (variant overlay > main > libraries), element identity by android:name
 * (and friends), attribute merging, tools:node (merge / replace / remove / removeAll),
 * tools:remove, placeholder substitution and relative class-name expansion.
 */
class ManifestMerger(
    private val applicationId: String,
    private val namespace: String,
    private val placeholders: Map<String, String>,
    private val log: (String) -> Unit = {},
) {
    companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        const val TOOLS_NS = "http://schemas.android.com/tools"
        private val classNameAttrs = setOf("name", "backupAgent", "targetActivity", "parentActivityName", "manageSpaceActivity",
            "appComponentFactory", "zygotePreloadName")
        private val classNameElements = setOf("application", "activity", "activity-alias", "service", "receiver", "provider", "instrumentation")
        private val appChildKeyed = setOf("activity", "activity-alias", "service", "receiver", "provider", "meta-data", "uses-library",
            "uses-native-library", "property", "profileable", "uses-split")
        private val manifestChildKeyed = setOf("uses-permission", "uses-permission-sdk-23", "permission", "permission-group", "permission-tree",
            "uses-feature", "instrumentation", "supports-gl-texture", "compatible-screens", "supports-screens", "uses-configuration")
    }

    data class Result(val document: Document, val warnings: List<String>)

    private val warnings = ArrayList<String>()

    fun merge(main: File, overlays: List<File>, libraries: List<AndroidLibrary>): Result {
        val doc = Xml.parse(main, namespaceAware = true)
        val root = doc.documentElement
        val mainPackage = root.getAttribute("package").ifBlank { namespace }
        qualifyNames(root, mainPackage)
        for (overlay in overlays) {
            val od = Xml.parse(overlay, namespaceAware = true)
            qualifyNames(od.documentElement, od.documentElement.getAttribute("package").ifBlank { namespace })
            mergeElement(doc, root, od.documentElement, higherPriority = true)
        }
        for (lib in libraries) {
            val mf = lib.manifest ?: continue
            val ld = runCatching { Xml.parse(mf, namespaceAware = true) }.getOrElse {
                warnings += "Skipping unreadable manifest of ${lib.name}: ${it.message}"; null
            } ?: continue
            val libRoot = ld.documentElement
            val libPkg = libRoot.getAttribute("package").ifBlank { lib.packageName ?: "" }
            qualifyNames(libRoot, libPkg)
            // Libraries' <uses-sdk> must not leak into the app; aapt2 injects the app's values.
            Xml.children(libRoot, "uses-sdk").forEach { libRoot.removeChild(it) }
            mergeElement(doc, root, libRoot, higherPriority = false, source = lib.name)
        }
        root.setAttribute("package", applicationId)
        applyRemovals(root)
        substitutePlaceholders(root)
        stripTools(root)
        Xml.children(root, "uses-sdk").forEach { root.removeChild(it) }
        return Result(doc, warnings.toList())
    }

    /** Fails like AGP does when targetSdk >= 31 and a component with an intent-filter lacks android:exported. */
    fun validateExported(doc: Document, targetSdk: Int) {
        if (targetSdk < 31) return
        val app = Xml.child(doc.documentElement, "application") ?: return
        val offenders = Xml.children(app).filter { it.tagName in setOf("activity", "activity-alias", "service", "receiver") }
            .filter { Xml.children(it, "intent-filter").isNotEmpty() && !it.hasAttributeNS(ANDROID_NS, "exported") }
            .map { it.getAttributeNS(ANDROID_NS, "name") }
        if (offenders.isNotEmpty()) {
            throw BuildException("manifest", "android:exported must be set explicitly for components with intent filters " +
                "when targeting Android 12+ (targetSdk $targetSdk): ${offenders.joinToString()}")
        }
    }

    private fun key(e: Element): String? {
        val tag = e.tagName
        val name = e.getAttributeNS(ANDROID_NS, "name")
        return when {
            tag == "uses-feature" && name.isEmpty() -> "uses-feature:gl:" + e.getAttributeNS(ANDROID_NS, "glEsVersion")
            tag == "intent-filter" -> "intent-filter:" + canonical(e)
            tag == "queries" || tag == "application" || tag == "profileable" || tag == "supports-screens" -> tag
            tag == "provider" && name.isEmpty() -> "provider:" + e.getAttributeNS(ANDROID_NS, "authorities")
            tag == "package" -> "package:$name"
            tag == "intent" -> "intent:" + canonical(e)
            name.isNotEmpty() -> "$tag:$name"
            else -> null
        }
    }

    private fun canonical(e: Element): String {
        val sb = StringBuilder(e.tagName)
        val attrs = e.attributes
        (0 until attrs.length).map { attrs.item(it) }.filter { it.namespaceURI != TOOLS_NS }.sortedBy { it.nodeName }
            .forEach { sb.append('|').append(it.localName ?: it.nodeName).append('=').append(it.nodeValue) }
        Xml.children(e).map { canonical(it) }.sorted().forEach { sb.append('[').append(it).append(']') }
        return sb.toString()
    }

    private fun toolsNode(e: Element): String = e.getAttributeNS(TOOLS_NS, "node")

    /**
     * Merges [src] into [dst]. If [higherPriority], src values win (variant overlays);
     * otherwise dst (the app) wins and src is a library.
     */
    private fun mergeElement(doc: Document, dst: Element, src: Element, higherPriority: Boolean, source: String = "overlay") {
        // Attributes
        val attrs = src.attributes
        for (i in 0 until attrs.length) {
            val a = attrs.item(i) as Attr
            if (a.namespaceURI == "http://www.w3.org/2000/xmlns/" || a.nodeName.startsWith("xmlns")) continue
            if (a.namespaceURI == TOOLS_NS && !higherPriority) continue
            if (dst.tagName == "manifest" && (a.localName == "package" || a.nodeName == "package")) continue
            val existing = if (a.namespaceURI != null) dst.getAttributeNodeNS(a.namespaceURI, a.localName) else dst.getAttributeNode(a.nodeName)
            val replaceList = dst.getAttributeNS(TOOLS_NS, "replace").split(',').map { it.trim().substringAfter(':') }
            val removeList = dst.getAttributeNS(TOOLS_NS, "remove").split(',').map { it.trim().substringAfter(':') }
            if (!higherPriority && (a.localName in removeList)) continue
            if (existing == null || higherPriority) {
                if (a.namespaceURI != null) dst.setAttributeNS(a.namespaceURI, a.nodeName, a.nodeValue) else dst.setAttribute(a.nodeName, a.nodeValue)
            } else if (existing.nodeValue != a.nodeValue && a.localName !in replaceList && dst.tagName in setOf("application", "activity", "provider", "service", "receiver")) {
                log("manifest: ${dst.tagName}@${a.localName} from $source ('${a.nodeValue}') overridden by app ('${existing.nodeValue}')")
            }
        }
        // Children
        val dstByKey = HashMap<String, Element>()
        Xml.children(dst).forEach { c -> key(c)?.let { dstByKey[it] = c } }
        val removeAllTags = Xml.children(dst).filter { toolsNode(it) == "removeAll" }.map { it.tagName }.toSet()
        for (child in Xml.children(src)) {
            if (child.tagName in removeAllTags && !higherPriority) continue
            val k = key(child)
            val existing = k?.let { dstByKey[it] }
            if (existing != null) {
                when (toolsNode(if (higherPriority) child else existing)) {
                    "remove" -> if (higherPriority) existing.setAttributeNS(TOOLS_NS, "tools:node", "remove") // keep marker; removed later
                    "replace" -> if (higherPriority) { dst.replaceChild(doc.importNode(child, true), existing) }
                    "strict", "merge", "", "merge-only-attributes" -> mergeElement(doc, existing, child, higherPriority, source)
                    else -> mergeElement(doc, existing, child, higherPriority, source)
                }
            } else {
                val canMerge = when (dst.tagName) {
                    "manifest" -> child.tagName in manifestChildKeyed || child.tagName == "queries" || child.tagName == "application" || higherPriority
                    "application" -> child.tagName in appChildKeyed || higherPriority
                    else -> true
                }
                if (!canMerge) continue
                if (dst.tagName == "manifest" && child.tagName == "application" && Xml.child(dst, "application") != null) {
                    mergeElement(doc, Xml.child(dst, "application")!!, child, higherPriority, source)
                    continue
                }
                val imported = doc.importNode(child, true) as Element
                // Keep <application> as the last element of <manifest> for readability.
                val appEl = if (dst.tagName == "manifest" && child.tagName != "application") Xml.child(dst, "application") else null
                if (appEl != null) dst.insertBefore(imported, appEl) else dst.appendChild(imported)
                k?.let { dstByKey[it] = imported }
            }
        }
    }

    private fun applyRemovals(e: Element) {
        for (c in Xml.children(e)) {
            val node = toolsNode(c)
            if (node == "remove" || node == "removeAll") { e.removeChild(c); continue }
            val remove = c.getAttributeNS(TOOLS_NS, "remove")
            if (remove.isNotBlank()) {
                remove.split(',').map { it.trim() }.forEach { attr ->
                    if (attr.startsWith("android:")) c.removeAttributeNS(ANDROID_NS, attr.removePrefix("android:")) else c.removeAttribute(attr)
                }
            }
            applyRemovals(c)
        }
    }

    private fun qualifyNames(e: Element, pkg: String) {
        if (e.tagName in classNameElements && pkg.isNotEmpty()) {
            for (attr in classNameAttrs) {
                val v = e.getAttributeNS(ANDROID_NS, attr)
                if (v.isNotEmpty()) {
                    val q = when {
                        v.startsWith(".") -> pkg + v
                        !v.contains('.') && !v.startsWith("\${") -> "$pkg.$v"
                        else -> v
                    }
                    if (q != v) e.setAttributeNS(ANDROID_NS, "android:$attr", q)
                }
            }
        }
        Xml.children(e).forEach { qualifyNames(it, pkg) }
    }

    private fun substitutePlaceholders(e: Element) {
        val all = HashMap(placeholders).apply {
            put("applicationId", applicationId)
            put("packageName", applicationId)
        }
        val attrs = e.attributes
        for (i in 0 until attrs.length) {
            val a = attrs.item(i)
            val v = a.nodeValue
            if (v.contains("\${")) {
                val nv = Regex("""\$\{([^}]+)\}""").replace(v) { m ->
                    all[m.groupValues[1]] ?: run { warnings += "Unresolved manifest placeholder ${m.value}"; m.value }
                }
                a.nodeValue = nv
            }
        }
        Xml.children(e).forEach { substitutePlaceholders(it) }
    }

    private fun stripTools(e: Element) {
        val attrs = e.attributes
        val toRemove = (0 until attrs.length).map { attrs.item(it) as Attr }
            .filter { it.namespaceURI == TOOLS_NS || (it.nodeName == "xmlns:tools") }
        toRemove.forEach { e.removeAttributeNode(it) }
        var n: Node? = e.firstChild
        while (n != null) {
            val next = n.nextSibling
            if (n.nodeType == Node.COMMENT_NODE) e.removeChild(n)
            if (n is Element) stripTools(n)
            n = next
        }
    }
}
