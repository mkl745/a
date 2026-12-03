package com.mobilenative.buildengine.core.util

/**
 * A small YAML reader covering the subset used by `pubspec.yaml` and `pubspec.lock`:
 * block mappings and sequences, plain / single / double quoted scalars, simple flow
 * collections (`[a, b]`, `{a: b}`), block scalars (`|`, `>`), comments and document markers.
 *
 * Scalars are returned as strings (no implicit typing) except `~` / `null` / empty, which
 * become `null`. Mappings become [LinkedHashMap]s and sequences [List]s.
 */
object Yaml {
    class YamlException(msg: String) : RuntimeException(msg)

    private class Line(val indent: Int, val text: String, val number: Int)

    fun parse(text: String): Any? {
        val lines = ArrayList<Line>()
        for ((i, raw) in text.replace("\r\n", "\n").split('\n').withIndex()) {
            if (raw.trimStart().startsWith("%") || raw.trim() == "---" || raw.trim() == "...") continue
            val noTabs = raw.trimEnd()
            val content = stripComment(noTabs)
            if (content.isBlank()) {
                // keep blank lines only for block scalars; they're re-read from the raw text there
                lines += Line(-1, "", i + 1)
                continue
            }
            val indent = content.length - content.trimStart().length
            lines += Line(indent, content.trim(), i + 1)
        }
        val p = Parser(lines)
        p.skipBlank()
        if (p.eof()) return null
        return p.parseNode(p.peek().indent)
    }

    @Suppress("UNCHECKED_CAST")
    fun parseMap(text: String): Map<String, Any?> = (parse(text) as? Map<String, Any?>) ?: emptyMap()

    /** Removes a trailing comment that is not inside quotes. */
    private fun stripComment(s: String): String {
        var inS = false
        var inD = false
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                inD && c == '\\' -> i++
                c == '"' && !inS -> inD = !inD
                c == '\'' && !inD -> inS = !inS
                c == '#' && !inS && !inD && (i == 0 || s[i - 1] == ' ' || s[i - 1] == '\t') -> return s.substring(0, i).trimEnd()
            }
            i++
        }
        return s
    }

    private class Parser(val lines: List<Line>) {
        var pos = 0
        fun eof() = pos >= lines.size
        fun peek() = lines[pos]
        fun skipBlank() { while (!eof() && lines[pos].indent < 0) pos++ }

        fun isSeqItem(t: String) = t == "-" || t.startsWith("- ")

        fun parseNode(indent: Int): Any? {
            skipBlank()
            if (eof()) return null
            val l = peek()
            return if (isSeqItem(l.text)) parseSeq(l.indent) else parseMap(l.indent)
        }

        fun parseSeq(indent: Int): List<Any?> {
            val out = ArrayList<Any?>()
            while (true) {
                skipBlank()
                if (eof()) break
                val l = peek()
                if (l.indent != indent || !isSeqItem(l.text)) {
                    if (l.indent > indent) throw YamlException("line ${l.number}: bad indentation")
                    break
                }
                val rest = l.text.removePrefix("-").trimStart()
                if (rest.isEmpty()) {
                    pos++
                    skipBlank()
                    out += if (!eof() && peek().indent > indent) parseNode(peek().indent) else null
                } else if (isSeqItem(rest) || (keyOf(rest) != null && !rest.startsWith("[") && !rest.startsWith("{"))) {
                    // inline nested node: re-interpret this line at the item's content column
                    val col = indent + (l.text.length - rest.length)
                    (lines as MutableList<Line>)[pos] = Line(col, rest, l.number)
                    out += parseNode(col)
                } else {
                    pos++
                    out += scalarOrFlow(rest, indent)
                }
            }
            return out
        }

        fun parseMap(indent: Int): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>()
            while (true) {
                skipBlank()
                if (eof()) break
                val l = peek()
                if (l.indent != indent) {
                    if (l.indent > indent) throw YamlException("line ${l.number}: bad indentation")
                    break
                }
                if (isSeqItem(l.text)) break
                val kv = keyOf(l.text) ?: throw YamlException("line ${l.number}: expected 'key: value' but found '${l.text}'")
                val (key, value) = kv
                pos++
                out[key] = when {
                    value.isEmpty() -> {
                        skipBlank()
                        when {
                            eof() -> null
                            peek().indent > indent -> parseNode(peek().indent)
                            peek().indent == indent && isSeqItem(peek().text) -> parseSeq(indent)
                            else -> null
                        }
                    }
                    value.startsWith("|") || value.startsWith(">") -> blockScalar(value, indent)
                    else -> scalarOrFlow(value, indent)
                }
            }
            return out
        }

        fun blockScalar(header: String, indent: Int): String {
            val folded = header.startsWith(">")
            val parts = ArrayList<String>()
            var blockIndent = -1
            while (!eof()) {
                val l = peek()
                if (l.indent >= 0 && l.indent <= indent) break
                if (l.indent >= 0 && blockIndent < 0) blockIndent = l.indent
                parts += if (l.indent < 0) "" else " ".repeat(l.indent - blockIndent) + l.text
                pos++
            }
            while (parts.isNotEmpty() && parts.last().isEmpty()) parts.removeAt(parts.size - 1)
            val body = if (folded) parts.joinToString(" ") else parts.joinToString("\n")
            return if (header.contains("-")) body else "$body\n"
        }

        /** Plain multi-line continuation is rare in pubspecs; flow values may span lines. */
        fun scalarOrFlow(v: String, indent: Int): Any? {
            if (v.startsWith("[") || v.startsWith("{")) {
                var text = v
                while (!balanced(text) && !eof()) {
                    skipBlank()
                    if (eof()) break
                    text += " " + peek().text
                    pos++
                }
                return Flow(text).parse()
            }
            return scalar(v)
        }

        fun balanced(s: String): Boolean {
            var depth = 0
            var inS = false
            var inD = false
            for (c in s) {
                when {
                    c == '"' && !inS -> inD = !inD
                    c == '\'' && !inD -> inS = !inS
                    inS || inD -> {}
                    c == '[' || c == '{' -> depth++
                    c == ']' || c == '}' -> depth--
                }
            }
            return depth <= 0
        }
    }

    /** Splits `key: value` (key may be quoted). Returns null if the line is not a mapping entry. */
    private fun keyOf(t: String): Pair<String, String>? {
        if (t.startsWith("\"") || t.startsWith("'")) {
            val q = t[0]
            var i = 1
            while (i < t.length && t[i] != q) { if (q == '"' && t[i] == '\\') i++; i++ }
            if (i >= t.length) return null
            val after = t.substring(i + 1)
            if (!(after.startsWith(":") && (after.length == 1 || after[1] == ' '))) return null
            return (scalar(t.substring(0, i + 1)) ?: "") to after.substring(1).trim()
        }
        var i = 0
        while (i < t.length) {
            if (t[i] == ':' && (i + 1 == t.length || t[i + 1] == ' ')) {
                val k = t.substring(0, i).trim()
                if (k.isEmpty() || k.contains("[") || k.contains("{")) return null
                return k to t.substring(i + 1).trim()
            }
            i++
        }
        return null
    }

    internal fun scalar(v: String): String? {
        val s = v.trim()
        if (s.isEmpty() || s == "~" || s == "null" || s == "Null" || s == "NULL") return null
        if (s.length >= 2 && s.startsWith("'") && s.endsWith("'")) return s.substring(1, s.length - 1).replace("''", "'")
        if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            val b = StringBuilder()
            var i = 1
            while (i < s.length - 1) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length - 1) {
                    i++
                    when (val e = s[i]) {
                        'n' -> b.append('\n'); 't' -> b.append('\t'); 'r' -> b.append('\r'); '0' -> b.append('\u0000')
                        '"' -> b.append('"'); '\\' -> b.append('\\'); '/' -> b.append('/')
                        'u' -> { b.append(s.substring(i + 1, i + 5).toInt(16).toChar()); i += 4 }
                        else -> { b.append('\\'); b.append(e) }
                    }
                } else b.append(c)
                i++
            }
            return b.toString()
        }
        return s
    }

    private class Flow(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun parse(): Any? { ws(); return value() }
        fun value(): Any? {
            ws()
            if (i >= s.length) return null
            return when (s[i]) {
                '[' -> {
                    i++
                    val out = ArrayList<Any?>()
                    while (true) {
                        ws()
                        if (i < s.length && s[i] == ']') { i++; break }
                        out += value()
                        ws()
                        if (i < s.length && s[i] == ',') i++
                        else { ws(); if (i < s.length && s[i] == ']') { i++; break }; if (i >= s.length) break }
                    }
                    out
                }
                '{' -> {
                    i++
                    val out = LinkedHashMap<String, Any?>()
                    while (true) {
                        ws()
                        if (i < s.length && s[i] == '}') { i++; break }
                        if (i >= s.length) break
                        val k = atom(stopAtColon = true) ?: ""
                        ws()
                        var v: Any? = null
                        if (i < s.length && s[i] == ':') { i++; v = value() }
                        out[k] = v
                        ws()
                        if (i < s.length && s[i] == ',') i++
                    }
                    out
                }
                else -> atom(stopAtColon = false)
            }
        }
        fun atom(stopAtColon: Boolean): String? {
            ws()
            if (i < s.length && (s[i] == '"' || s[i] == '\'')) {
                val q = s[i]
                val start = i
                i++
                while (i < s.length && s[i] != q) { if (q == '"' && s[i] == '\\') i++; i++ }
                i++
                return scalar(s.substring(start, minOf(i, s.length)))
            }
            val start = i
            while (i < s.length && s[i] != ',' && s[i] != ']' && s[i] != '}' &&
                !(stopAtColon && s[i] == ':' && (i + 1 >= s.length || s[i + 1] == ' '))) i++
            return scalar(s.substring(start, i))
        }
    }
}

/** Convenience accessors for parsed YAML trees. */
@Suppress("UNCHECKED_CAST")
fun Any?.yMap(key: String): Map<String, Any?>? = (this as? Map<String, Any?>)?.get(key) as? Map<String, Any?>
fun Any?.yList(key: String): List<Any?>? = (this as? Map<*, *>)?.get(key) as? List<Any?>
fun Any?.yStr(key: String): String? = ((this as? Map<*, *>)?.get(key))?.let { if (it is String) it else null }
