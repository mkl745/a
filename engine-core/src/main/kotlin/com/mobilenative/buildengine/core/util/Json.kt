package com.mobilenative.buildengine.core.util

/**
 * Minimal, dependency-free JSON reader/writer (the engine must run both on a desktop JVM
 * and on Android where org.json is only available on-device).
 * Values map to: Map<String, Any?>, List<Any?>, String, Long/Double, Boolean, null.
 */
object Json {
    fun parse(text: String): Any? = Parser(text).run {
        skipWs()
        val v = readValue()
        skipWs()
        if (pos != text.length) error("Trailing characters at $pos")
        v
    }

    @Suppress("UNCHECKED_CAST")
    fun parseObject(text: String): Map<String, Any?> =
        parse(text) as? Map<String, Any?> ?: throw IllegalArgumentException("JSON root is not an object")

    fun write(value: Any?, indent: Int = 0): String = StringBuilder().also { writeTo(it, value, indent, 0) }.toString()

    private fun writeTo(sb: StringBuilder, v: Any?, indent: Int, level: Int) {
        fun nl(l: Int) {
            if (indent > 0) {
                sb.append('\n')
                repeat(l * indent) { sb.append(' ') }
            }
        }
        when (v) {
            null -> sb.append("null")
            is String -> quote(sb, v)
            is Boolean -> sb.append(v)
            is Int, is Long, is Short, is Byte -> sb.append(v.toString())
            is Float, is Double -> {
                val d = (v as Number).toDouble()
                if (d == Math.floor(d) && !d.isInfinite() && Math.abs(d) < 1e15) sb.append(d.toLong()) else sb.append(d)
            }
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, value) in v) {
                    if (!first) sb.append(',')
                    first = false
                    nl(level + 1)
                    quote(sb, k.toString())
                    sb.append(if (indent > 0) ": " else ":")
                    writeTo(sb, value, indent, level + 1)
                }
                if (!first) nl(level)
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in v) {
                    if (!first) sb.append(',')
                    first = false
                    nl(level + 1)
                    writeTo(sb, item, indent, level + 1)
                }
                if (!first) nl(level)
                sb.append(']')
            }
            is Array<*> -> writeTo(sb, v.toList(), indent, level)
            else -> quote(sb, v.toString())
        }
    }

    fun quote(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }

    private class Parser(val text: String) {
        var pos = 0

        fun error(msg: String): Nothing = throw IllegalArgumentException("Invalid JSON: $msg")

        fun skipWs() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        fun readValue(): Any? {
            if (pos >= text.length) error("unexpected end")
            return when (val c = text[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c.isDigit()) readNumber() else error("unexpected '$c' at $pos")
            }
        }

        fun literal(word: String, v: Any?): Any? {
            if (!text.startsWith(word, pos)) error("expected $word at $pos")
            pos += word.length
            return v
        }

        fun readObject(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            pos++
            skipWs()
            if (pos < text.length && text[pos] == '}') { pos++; return m }
            while (true) {
                skipWs()
                if (pos >= text.length || text[pos] != '"') error("expected key at $pos")
                val k = readString()
                skipWs()
                if (pos >= text.length || text[pos] != ':') error("expected ':' at $pos")
                pos++
                skipWs()
                m[k] = readValue()
                skipWs()
                if (pos >= text.length) error("unterminated object")
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return m }
                    else -> error("expected ',' or '}' at $pos")
                }
            }
        }

        fun readArray(): List<Any?> {
            val l = ArrayList<Any?>()
            pos++
            skipWs()
            if (pos < text.length && text[pos] == ']') { pos++; return l }
            while (true) {
                skipWs()
                l.add(readValue())
                skipWs()
                if (pos >= text.length) error("unterminated array")
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return l }
                    else -> error("expected ',' or ']' at $pos")
                }
            }
        }

        fun readString(): String {
            val sb = StringBuilder()
            pos++
            while (true) {
                if (pos >= text.length) error("unterminated string")
                val c = text[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        val e = text[pos++]
                        when (e) {
                            '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/')
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000C'); 'n' -> sb.append('\n')
                            'r' -> sb.append('\r'); 't' -> sb.append('\t')
                            'u' -> {
                                sb.append(text.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                            else -> error("bad escape \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        fun readNumber(): Any {
            val start = pos
            if (text[pos] == '-') pos++
            while (pos < text.length && (text[pos].isDigit() || text[pos] in ".eE+-")) pos++
            val s = text.substring(start, pos)
            return if (s.any { it == '.' || it == 'e' || it == 'E' }) s.toDouble() else s.toLongOrNull() ?: s.toDouble()
        }
    }
}

@Suppress("UNCHECKED_CAST")
fun Map<String, Any?>.obj(key: String): Map<String, Any?>? = this[key] as? Map<String, Any?>

@Suppress("UNCHECKED_CAST")
fun Map<String, Any?>.arr(key: String): List<Any?>? = this[key] as? List<Any?>

fun Map<String, Any?>.str(key: String): String? = this[key] as? String

fun Map<String, Any?>.long(key: String): Long? = (this[key] as? Number)?.toLong()
