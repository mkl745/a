package com.mobilenative.buildengine.core.gradle

/**
 * Lexical helpers for Gradle build scripts (Groovy or Kotlin DSL). The engine does not
 * execute Gradle scripts (Gradle cannot run inside an Android app targeting API 29+,
 * see docs/ARCHITECTURE.md); instead it reads the declarative parts every Android
 * project uses: plugins, android { } configuration and dependencies { }.
 */
class ScriptText(raw: String) {
    /** Script text with comments removed (string literals preserved). */
    val text: String = stripComments(raw)

    data class Block(val name: String, val body: String, val start: Int)

    /** All `name { ... }` blocks, at any nesting depth. */
    fun blocks(name: String, source: String = text): List<Block> {
        val out = ArrayList<Block>()
        val re = Regex("""(?<![\w.])${Regex.escape(name)}\s*(\([^)]*\))?\s*\{""")
        var from = 0
        while (true) {
            val m = re.find(source, from) ?: break
            if (inString(source, m.range.first)) { from = m.range.last + 1; continue }
            val open = m.range.last
            val close = matchBrace(source, open)
            if (close < 0) break
            out += Block(name, source.substring(open + 1, close), open + 1)
            from = open + 1
        }
        return out
    }

    /** Blocks named [name] that are not nested inside another block of the given [excludedParents]. */
    fun topLevelBlocks(name: String, excludedParents: Set<String> = setOf("buildscript", "subprojects", "allprojects")): List<Block> {
        val excludedRanges = excludedParents.flatMap { p -> blocks(p).map { it.start until it.start + it.body.length } }
        return blocks(name).filter { b -> excludedRanges.none { b.start in it } }
    }

    companion object {
        fun stripComments(s: String): String {
            val sb = StringBuilder(s.length)
            var i = 0
            var quote: Char? = null
            var triple = false
            while (i < s.length) {
                val c = s[i]
                if (quote != null) {
                    sb.append(c)
                    if (triple) {
                        if (s.startsWith("$quote$quote$quote", i)) { sb.append(quote).append(quote); i += 3; quote = null; triple = false; continue }
                    } else if (c == '\\' && i + 1 < s.length) { sb.append(s[i + 1]); i += 2; continue }
                    else if (c == quote || c == '\n') quote = null
                    i++
                    continue
                }
                when {
                    c == '/' && i + 1 < s.length && s[i + 1] == '/' -> { while (i < s.length && s[i] != '\n') i++ }
                    c == '/' && i + 1 < s.length && s[i + 1] == '*' -> {
                        val end = s.indexOf("*/", i + 2)
                        val stop = if (end < 0) s.length else end + 2
                        for (k in i until stop) if (s[k] == '\n') sb.append('\n')
                        i = stop
                    }
                    c == '"' || c == '\'' -> {
                        quote = c
                        triple = s.startsWith("$c$c$c", i)
                        if (triple) { sb.append(c).append(c).append(c); i += 3 } else { sb.append(c); i++ }
                    }
                    else -> { sb.append(c); i++ }
                }
            }
            return sb.toString()
        }

        fun inString(s: String, index: Int): Boolean {
            var quote: Char? = null
            var i = 0
            while (i < index) {
                val c = s[i]
                if (quote != null) {
                    if (c == '\\') i++ else if (c == quote || c == '\n') quote = null
                } else if (c == '"' || c == '\'') quote = c
                i++
            }
            return quote != null
        }

        /** Index of the brace matching the one at [open], honoring strings. */
        fun matchBrace(s: String, open: Int, openCh: Char = s[open], closeCh: Char = if (openCh == '(') ')' else if (openCh == '[') ']' else '}'): Int {
            var depth = 0
            var i = open
            var quote: Char? = null
            while (i < s.length) {
                val c = s[i]
                if (quote != null) {
                    if (c == '\\') i++ else if (c == quote) quote = null
                } else when (c) {
                    '"', '\'' -> quote = c
                    openCh -> depth++
                    closeCh -> { depth--; if (depth == 0) return i }
                }
                i++
            }
            return -1
        }

        /** Splits a comma separated argument list at top level (ignores commas in nested parens/strings). */
        fun splitArgs(s: String): List<String> {
            val out = ArrayList<String>()
            var depth = 0
            var quote: Char? = null
            val cur = StringBuilder()
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (quote != null) {
                    cur.append(c)
                    if (c == '\\' && i + 1 < s.length) { cur.append(s[i + 1]); i += 2; continue }
                    if (c == quote) quote = null
                } else when (c) {
                    '"', '\'' -> { quote = c; cur.append(c) }
                    '(', '[', '{' -> { depth++; cur.append(c) }
                    ')', ']', '}' -> { depth--; cur.append(c) }
                    ',' -> if (depth == 0) { out += cur.toString().trim(); cur.clear() } else cur.append(c)
                    else -> cur.append(c)
                }
                i++
            }
            if (cur.isNotBlank()) out += cur.toString().trim()
            return out
        }

        private val stringLit = Regex("""^(?:"((?:[^"\\]|\\.)*)"|'((?:[^'\\]|\\.)*)')$""")

        /** Returns the content of a single string literal, or null. */
        fun stringLiteral(expr: String): String? {
            val m = stringLit.matchEntire(expr.trim()) ?: return null
            return (m.groups[1]?.value ?: m.groups[2]?.value)?.replace("\\\"", "\"")?.replace("\\'", "'")?.replace("\\\\", "\\")
        }
    }
}
