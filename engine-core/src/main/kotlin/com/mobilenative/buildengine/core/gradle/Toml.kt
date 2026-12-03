package com.mobilenative.buildengine.core.gradle

/**
 * Small TOML parser covering what Gradle version catalogs use: tables, dotted keys,
 * strings, integers, booleans, inline tables and (multi-line) arrays.
 */
object Toml {
    fun parse(text: String): Map<String, Any?> {
        val root = LinkedHashMap<String, Any?>()
        var current: MutableMap<String, Any?> = root
        val p = P(text)
        while (true) {
            p.skipWsAndComments(newlines = true)
            if (p.eof()) break
            if (p.peek() == '[') {
                val isArrayTable = p.text.startsWith("[[", p.pos)
                p.pos += if (isArrayTable) 2 else 1
                val keys = p.readKeyPath()
                p.skipInline()
                p.expect(']')
                if (isArrayTable) p.expect(']')
                var t: MutableMap<String, Any?> = root
                for ((i, k) in keys.withIndex()) {
                    if (isArrayTable && i == keys.lastIndex) {
                        @Suppress("UNCHECKED_CAST")
                        val list = t.getOrPut(k) { ArrayList<Any?>() } as MutableList<Any?>
                        val m = LinkedHashMap<String, Any?>()
                        list.add(m)
                        t = m
                    } else {
                        @Suppress("UNCHECKED_CAST")
                        t = t.getOrPut(k) { LinkedHashMap<String, Any?>() } as MutableMap<String, Any?>
                    }
                }
                current = t
                continue
            }
            val keys = p.readKeyPath()
            p.skipInline()
            p.expect('=')
            p.skipInline()
            val v = p.readValue()
            put(current, keys, v)
        }
        return root
    }

    private fun put(target: MutableMap<String, Any?>, keys: List<String>, v: Any?) {
        var t = target
        for (k in keys.dropLast(1)) {
            @Suppress("UNCHECKED_CAST")
            t = t.getOrPut(k) { LinkedHashMap<String, Any?>() } as MutableMap<String, Any?>
        }
        t[keys.last()] = v
    }

    private class P(val text: String) {
        var pos = 0
        fun eof() = pos >= text.length
        fun peek() = text[pos]
        fun expect(c: Char) {
            if (eof() || text[pos] != c) throw IllegalArgumentException("TOML: expected '$c' at $pos")
            pos++
        }

        fun skipInline() {
            while (!eof() && (text[pos] == ' ' || text[pos] == '\t')) pos++
        }

        fun skipWsAndComments(newlines: Boolean) {
            while (!eof()) {
                val c = text[pos]
                if (c == ' ' || c == '\t' || c == '\r' || (newlines && c == '\n')) pos++
                else if (c == '#') { while (!eof() && text[pos] != '\n') pos++ }
                else break
            }
        }

        fun readKeyPath(): List<String> {
            val keys = ArrayList<String>()
            while (true) {
                skipInline()
                keys += when (peek()) {
                    '"', '\'' -> readString()
                    else -> {
                        val s = pos
                        while (!eof() && (text[pos].isLetterOrDigit() || text[pos] == '-' || text[pos] == '_')) pos++
                        if (s == pos) throw IllegalArgumentException("TOML: bad key at $pos")
                        text.substring(s, pos)
                    }
                }
                skipInline()
                if (!eof() && peek() == '.') { pos++; continue }
                return keys
            }
        }

        fun readString(): String {
            val q = text[pos]
            if (text.startsWith("$q$q$q", pos)) {
                pos += 3
                if (!eof() && text[pos] == '\n') pos++
                val end = text.indexOf("$q$q$q", pos)
                val s = text.substring(pos, end)
                pos = end + 3
                return s
            }
            pos++
            val sb = StringBuilder()
            while (true) {
                val c = text[pos++]
                if (c == q) return sb.toString()
                if (c == '\\' && q == '"') {
                    when (val e = text[pos++]) {
                        'n' -> sb.append('\n'); 't' -> sb.append('\t'); '"' -> sb.append('"'); '\\' -> sb.append('\\')
                        'u' -> { sb.append(text.substring(pos, pos + 4).toInt(16).toChar()); pos += 4 }
                        else -> sb.append(e)
                    }
                } else sb.append(c)
            }
        }

        fun readValue(): Any? {
            skipInline()
            return when (val c = peek()) {
                '"', '\'' -> readString()
                '{' -> {
                    pos++
                    val m = LinkedHashMap<String, Any?>()
                    while (true) {
                        skipWsAndComments(newlines = true)
                        if (peek() == '}') { pos++; return m }
                        val keys = readKeyPath()
                        skipInline(); expect('='); skipInline()
                        put(m, keys, readValue())
                        skipWsAndComments(newlines = true)
                        if (peek() == ',') pos++
                    }
                    @Suppress("UNREACHABLE_CODE") m
                }
                '[' -> {
                    pos++
                    val l = ArrayList<Any?>()
                    while (true) {
                        skipWsAndComments(newlines = true)
                        if (peek() == ']') { pos++; return l }
                        l += readValue()
                        skipWsAndComments(newlines = true)
                        if (peek() == ',') pos++
                    }
                    @Suppress("UNREACHABLE_CODE") l
                }
                else -> {
                    val s = pos
                    while (!eof() && text[pos] !in ",]}\n#" ) pos++
                    val raw = text.substring(s, pos).trim()
                    when {
                        raw == "true" -> true
                        raw == "false" -> false
                        raw.toLongOrNull() != null -> raw.toLong()
                        raw.toDoubleOrNull() != null -> raw.toDouble()
                        else -> if (raw.isEmpty()) throw IllegalArgumentException("TOML: unexpected '$c' at $pos") else raw
                    }
                }
            }
        }
    }
}

/** Gradle version catalog (gradle/libs.versions.toml). */
class VersionCatalog(private val data: Map<String, Any?>) {
    data class Library(val group: String, val name: String, val version: String?)

    private fun norm(alias: String) = alias.replace('-', '.').replace('_', '.').lowercase()

    @Suppress("UNCHECKED_CAST")
    private fun table(name: String) = (data[name] as? Map<String, Any?>).orEmpty()

    private val versions: Map<String, String> = table("versions").entries.associate { (k, v) -> norm(k) to versionOf(v) }.filterValues { it != null }.mapValues { it.value!! }
    private val libraries: Map<String, Library> = table("libraries").entries.mapNotNull { (k, v) -> parseLib(v)?.let { norm(k) to it } }.toMap()
    private val bundles: Map<String, List<String>> = table("bundles").entries.associate { (k, v) -> norm(k) to (v as? List<*>).orEmpty().map { norm(it.toString()) } }
    private val plugins: Map<String, String> = table("plugins").entries.mapNotNull { (k, v) ->
        val id = when (v) {
            is String -> v.substringBefore(':')
            is Map<*, *> -> v["id"] as? String
            else -> null
        }
        id?.let { norm(k) to it }
    }.toMap()

    private fun versionOf(v: Any?): String? = when (v) {
        is String -> v
        is Number -> v.toString()
        is Map<*, *> -> (v["strictly"] ?: v["require"] ?: v["prefer"])?.toString()?.let { stripRichVersion(it) }
            ?: (v["ref"] as? String)?.let { versions[norm(it)] }
        else -> null
    }

    private fun stripRichVersion(v: String) = v.removeSuffix("!!").substringBefore("!!")

    private fun parseLib(v: Any?): Library? {
        return when (v) {
            is String -> {
                val p = v.split(':')
                if (p.size >= 2) Library(p[0], p[1], p.getOrNull(2)) else null
            }
            is Map<*, *> -> {
                val module = v["module"] as? String
                val group = (v["group"] as? String) ?: module?.substringBefore(':') ?: return null
                val name = (v["name"] as? String) ?: module?.substringAfter(':') ?: return null
                val ver = when (val vv = v["version"]) {
                    is String -> vv
                    is Map<*, *> -> (vv["ref"] as? String)?.let { versions[norm(it)] } ?: versionOf(vv)
                    else -> null
                }
                Library(group, name, ver)
            }
            else -> null
        }
    }

    fun version(alias: String): String? = versions[norm(alias)]
    fun library(alias: String): Library? = libraries[norm(alias)]
    fun bundle(alias: String): List<Library> = bundles[norm(alias)].orEmpty().mapNotNull { libraries[it] }
    fun plugin(alias: String): String? = plugins[norm(alias)]

    companion object {
        val EMPTY = VersionCatalog(emptyMap())
        fun parse(text: String) = VersionCatalog(Toml.parse(text))
    }
}
