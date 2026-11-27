package dev.jev.wechatmood.ui

/**
 * Lightweight fuzzy matcher supporting multi-token queries, exact/prefix/substring matches,
 * and ordered subsequence matching (e.g. "大料" -> "大胡的项目资料", "xl" -> "XiaoLin").
 */
object FuzzyMatcher {
    fun score(query: String, vararg fields: String): Int = score(query, fields.toList())

    fun score(query: String, fields: List<String>): Int {
        val tokens = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return 0
        val normalizedFields = fields.map { it.trim().lowercase() }
        var total = 0
        for (token in tokens) {
            var best = -1
            for ((index, field) in normalizedFields.withIndex()) {
                if (field.isEmpty()) continue
                val fieldScore = tokenScore(token, field)
                if (fieldScore >= 0) {
                    val weight = (normalizedFields.size - index).coerceAtLeast(1) * 10
                    val weighted = fieldScore + weight
                    if (weighted > best) best = weighted
                }
            }
            if (best < 0) return -1
            total += best
        }
        return total
    }

    fun <T> filter(items: List<T>, query: String, fields: (T) -> List<String>): List<T> {
        if (query.trim().isEmpty()) return items
        return items.mapIndexedNotNull { index, item ->
            val matchScore = score(query, fields(item))
            if (matchScore >= 0) Triple(item, matchScore, index) else null
        }.sortedWith(compareByDescending<Triple<T, Int, Int>> { it.second }.thenBy { it.third })
            .map { it.first }
    }

    private fun tokenScore(token: String, field: String): Int {
        if (field == token) return 400
        if (field.startsWith(token)) return 300 - (field.length - token.length).coerceAtMost(50)
        val subIndex = field.indexOf(token)
        if (subIndex >= 0) return 200 - subIndex.coerceAtMost(80)
        val compactToken = token.filter { !it.isWhitespace() && !isPunctuation(it) }
        val compactField = field.filter { !it.isWhitespace() && !isPunctuation(it) }
        if (compactToken.isEmpty() || compactField.length < compactToken.length) return -1
        var ti = 0
        var first = -1
        var last = -1
        var gaps = 0
        for (fi in compactField.indices) {
            if (compactField[fi] == compactToken[ti]) {
                if (first < 0) first = fi
                else if (fi > last + 1) gaps += fi - last - 1
                last = fi
                ti++
                if (ti == compactToken.length) {
                    return (100 - gaps.coerceAtMost(70) - first.coerceAtMost(20)).coerceAtLeast(1)
                }
            }
        }
        return -1
    }

    private fun isPunctuation(c: Char): Boolean = when (Character.getType(c)) {
        Character.CONNECTOR_PUNCTUATION.toInt(),
        Character.DASH_PUNCTUATION.toInt(),
        Character.START_PUNCTUATION.toInt(),
        Character.END_PUNCTUATION.toInt(),
        Character.OTHER_PUNCTUATION.toInt(),
        Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
        Character.FINAL_QUOTE_PUNCTUATION.toInt() -> true
        else -> false
    }
}
