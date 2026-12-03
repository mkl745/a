package com.mobilenative.buildengine.core.maven

/** Version ordering compatible with Gradle's default comparator for the common cases. */
object Versions {
    private val qualifierRank = mapOf(
        "dev" to 0, "alpha" to 1, "a" to 1, "beta" to 2, "b" to 2, "milestone" to 3, "m" to 3,
        "rc" to 4, "cr" to 4, "snapshot" to 5, "" to 7, "final" to 7, "ga" to 7, "release" to 7, "sp" to 8,
    )

    private fun tokens(v: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        fun flush() { if (cur.isNotEmpty()) { out += cur.toString(); cur.clear() } }
        for (c in v) {
            if (c == '.' || c == '-' || c == '_' || c == '+') { flush(); continue }
            if (cur.isNotEmpty() && cur.last().isDigit() != c.isDigit()) flush()
            cur.append(c)
        }
        flush()
        return out
    }

    fun compare(a: String, b: String): Int {
        if (a == b) return 0
        val ta = tokens(a)
        val tb = tokens(b)
        val n = maxOf(ta.size, tb.size)
        for (i in 0 until n) {
            val x = ta.getOrNull(i)
            val y = tb.getOrNull(i)
            if (x == null || y == null) {
                val other = (x ?: y)!!
                val sign = if (x == null) -1 else 1
                // "1.0" vs "1.0.1" -> longer wins; "1.0" vs "1.0-rc1" -> shorter (release) wins
                return if (other.first().isDigit()) sign else {
                    val r = qualifierRank[other.lowercase()] ?: 6
                    if (r >= 7) sign else -sign
                }
            }
            val xn = x.first().isDigit()
            val yn = y.first().isDigit()
            val c = when {
                xn && yn -> x.toBigInteger().compareTo(y.toBigInteger())
                xn -> 1
                yn -> -1
                else -> {
                    val rx = qualifierRank[x.lowercase()] ?: 6
                    val ry = qualifierRank[y.lowercase()] ?: 6
                    if (rx != ry) rx.compareTo(ry) else x.compareTo(y, ignoreCase = true)
                }
            }
            if (c != 0) return c
        }
        return 0
    }

    val comparator = Comparator<String> { a, b -> compare(a, b) }

    fun isDynamic(v: String) = v.endsWith("+") || v.startsWith("[") || v.startsWith("(") || v.startsWith("latest.")

    /** True if [candidate] satisfies the version [spec] (exact, prefix+, Maven range, latest.*). */
    fun matches(spec: String, candidate: String): Boolean {
        val s = spec.trim()
        return when {
            s.startsWith("latest.") -> s != "latest.release" || !isPreRelease(candidate)
            s == "+" -> true
            s.endsWith("+") -> candidate.startsWith(s.removeSuffix("+"))
            s.startsWith("[") || s.startsWith("(") -> s.split(Regex("""(?<=[\])]),(?=[\[(])""")).any { rangeMatches(it, candidate) }
            else -> s == candidate
        }
    }

    private fun rangeMatches(r: String, c: String): Boolean {
        val lowerInclusive = r.startsWith("[")
        val upperInclusive = r.endsWith("]")
        val inner = r.substring(1, r.length - 1)
        if (!inner.contains(',')) return c == inner
        val lo = inner.substringBefore(',').trim()
        val hi = inner.substringAfter(',').trim()
        if (lo.isNotEmpty()) { val k = compare(c, lo); if (k < 0 || (k == 0 && !lowerInclusive)) return false }
        if (hi.isNotEmpty()) { val k = compare(c, hi); if (k > 0 || (k == 0 && !upperInclusive)) return false }
        return true
    }

    fun isPreRelease(v: String) = tokens(v).any { t -> !t.first().isDigit() && (qualifierRank[t.lowercase()] ?: 6) < 7 }

    /** Prefers the lower bound of a range for "requested" display purposes. */
    fun preferredFromRange(spec: String): String? {
        if (!(spec.startsWith("[") || spec.startsWith("("))) return null
        val inner = spec.substring(1, spec.length - 1)
        return if (!inner.contains(',')) inner else inner.substringBefore(',').trim().ifEmpty { null }
    }
}
