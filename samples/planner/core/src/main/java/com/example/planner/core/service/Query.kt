package com.example.planner.core.service

import com.example.planner.core.model.Priority

/**
 * Parsed search query. Syntax (any order, case-insensitive):
 *   #tag            task has the tag
 *   p:high  p:u     priority (low / normal / high / urgent, or l n h u)
 *   in:work         project name starts with "work"
 *   due:today | due:week | due:overdue | due:none
 *   is:done | is:open
 *   "exact phrase"  and plain words: match title or notes
 */
data class Query(
    val words: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val priority: Priority? = null,
    val project: String? = null,
    val due: Due? = null,
    val done: Boolean? = null,
    /** Tokens that looked like filters but could not be understood. */
    val unknown: List<String> = emptyList(),
) {
    enum class Due { TODAY, WEEK, OVERDUE, NONE }

    val isEmpty: Boolean
        get() = words.isEmpty() && tags.isEmpty() && priority == null && project == null && due == null && done == null

    companion object {
        fun parse(text: String): Query {
            val words = ArrayList<String>()
            val tags = ArrayList<String>()
            val unknown = ArrayList<String>()
            var priority: Priority? = null
            var project: String? = null
            var due: Due? = null
            var done: Boolean? = null
            for (token in tokenize(text)) {
                val lower = token.lowercase()
                val colon = lower.indexOf(':')
                when {
                    token.startsWith("\"") -> token.trim('"').takeIf { it.isNotBlank() }?.let { words += it }
                    lower.startsWith("#") && lower.length > 1 -> tags += lower.substring(1)
                    colon > 0 && colon < lower.length - 1 -> {
                        val key = lower.substring(0, colon)
                        val value = lower.substring(colon + 1)
                        when (key) {
                            "p", "prio", "priority" -> priority = Priority.parse(value) ?: run { unknown += token; priority }
                            "in", "project" -> project = token.substring(colon + 1)
                            "due" -> due = when (value) {
                                "today", "now" -> Due.TODAY
                                "week", "7d" -> Due.WEEK
                                "overdue", "late" -> Due.OVERDUE
                                "none", "never" -> Due.NONE
                                else -> { unknown += token; due }
                            }
                            "is" -> done = when (value) {
                                "done", "completed", "closed" -> true
                                "open", "todo", "active" -> false
                                else -> { unknown += token; done }
                            }
                            else -> words += token
                        }
                    }
                    else -> words += token
                }
            }
            return Query(words, tags, priority, project, due, done, unknown)
        }

        /** Splits on whitespace but keeps "quoted phrases" together (quotes retained). */
        internal fun tokenize(text: String): List<String> {
            val out = ArrayList<String>()
            val cur = StringBuilder()
            var quoted = false
            for (ch in text) {
                when {
                    ch == '"' -> { cur.append(ch); quoted = !quoted; if (!quoted) { out += cur.toString(); cur.setLength(0) } }
                    ch.isWhitespace() && !quoted -> if (cur.isNotEmpty()) { out += cur.toString(); cur.setLength(0) }
                    else -> cur.append(ch)
                }
            }
            if (cur.isNotEmpty()) out += cur.toString()
            return out
        }
    }
}
