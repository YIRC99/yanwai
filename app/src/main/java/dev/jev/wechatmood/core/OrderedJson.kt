package dev.jev.wechatmood.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Deterministic insertion-ordered JSON builder.
 *
 * Guarantees identical byte prefixes across Android and JVM org.json implementations so
 * provider KV prefix caches match reliably when only trailing fields change.
 */
internal class OrderedJson {
    private val entries = LinkedHashMap<String, Any?>()

    fun put(key: String, value: Any?): OrderedJson {
        entries[key] = value
        return this
    }

    fun putIfNotBlank(key: String, value: String?): OrderedJson {
        if (!value.isNullOrBlank()) entries[key] = value
        return this
    }

    fun has(key: String): Boolean = key in entries

    fun isEmpty(): Boolean = entries.isEmpty()

    /** Inserts [extra] entries immediately after [afterKey] (or at the front if absent). */
    fun insertAfter(afterKey: String?, extra: OrderedJson): OrderedJson {
        if (extra.isEmpty()) return this
        val merged = LinkedHashMap<String, Any?>(entries.size + extra.entries.size)
        var inserted = false
        if (afterKey == null || afterKey !in entries) {
            merged.putAll(extra.entries)
            inserted = true
        }
        for ((k, v) in entries) {
            if (k !in extra.entries) merged[k] = v
            if (!inserted && k == afterKey) {
                merged.putAll(extra.entries)
                inserted = true
            }
        }
        entries.clear()
        entries.putAll(merged)
        return this
    }

    override fun toString(): String = buildString { appendObject(entries) }

    companion object {
        private fun StringBuilder.appendObject(map: Map<String, Any?>) {
            append('{')
            var first = true
            for ((k, v) in map) {
                if (!first) append(',')
                first = false
                append(JSONObject.quote(k)).append(':')
                appendValue(v)
            }
            append('}')
        }

        private fun StringBuilder.appendValue(value: Any?) {
            when (value) {
                null, JSONObject.NULL -> append("null")
                is OrderedJson -> appendObject(value.entries)
                is String -> append(JSONObject.quote(value))
                is Boolean, is Number -> append(value.toString())
                is List<*> -> {
                    append('[')
                    value.forEachIndexed { index, item ->
                        if (index > 0) append(',')
                        appendValue(item)
                    }
                    append(']')
                }
                is JSONArray -> {
                    append('[')
                    for (i in 0 until value.length()) {
                        if (i > 0) append(',')
                        appendValue(value.opt(i))
                    }
                    append(']')
                }
                is JSONObject -> {
                    val keys = value.keys().asSequence().toList()
                    append('{')
                    keys.forEachIndexed { index, k ->
                        if (index > 0) append(',')
                        append(JSONObject.quote(k)).append(':')
                        appendValue(value.opt(k))
                    }
                    append('}')
                }
                else -> append(JSONObject.quote(value.toString()))
            }
        }

        /** Inserts top-level JSON fields into an already serialized JSON object string right after [afterKey] (or at front). */
        fun spliceIntoJsonObject(rawJson: String, afterKey: String?, extra: OrderedJson): String {
            if (extra.isEmpty()) return rawJson
            val trimmed = rawJson.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return rawJson
            val extraBody = extra.toString().removePrefix("{").removeSuffix("}")
            if (extraBody.isEmpty()) return rawJson
            val inner = trimmed.substring(1, trimmed.length - 1)
            if (inner.isBlank()) return "{$extraBody}"
            if (afterKey != null) {
                val anchorEnd = findTopLevelEntryEnd(trimmed, afterKey)
                if (anchorEnd > 0) {
                    val before = trimmed.substring(0, anchorEnd)
                    val after = trimmed.substring(anchorEnd)
                    return "$before,$extraBody$after"
                }
            }
            return "{$extraBody,$inner}"
        }

        /** Finds the index right after a top-level `"key":value` pair inside a JSON object string, or -1. */
        private fun findTopLevelEntryEnd(json: String, targetKey: String): Int {
            var i = 1
            val n = json.length - 1
            while (i < n) {
                while (i < n && (json[i].isWhitespace() || json[i] == ',')) i++
                if (i >= n || json[i] != '"') return -1
                val keyEnd = skipString(json, i)
                val key = runCatching { JSONArray("[${json.substring(i, keyEnd)}]").getString(0) }.getOrNull()
                i = keyEnd
                while (i < n && json[i].isWhitespace()) i++
                if (i >= n || json[i] != ':') return -1
                i++
                while (i < n && json[i].isWhitespace()) i++
                val valueEnd = skipValue(json, i)
                if (valueEnd < 0) return -1
                if (key == targetKey) return valueEnd
                i = valueEnd
            }
            return -1
        }

        private fun skipString(s: String, start: Int): Int {
            var i = start + 1
            while (i < s.length) {
                when (s[i]) {
                    '\\' -> i += 2
                    '"' -> return i + 1
                    else -> i++
                }
            }
            return s.length
        }

        private fun skipValue(s: String, start: Int): Int {
            if (start >= s.length) return -1
            return when (s[start]) {
                '"' -> skipString(s, start)
                '{', '[' -> {
                    var depth = 0
                    var i = start
                    while (i < s.length) {
                        when (s[i]) {
                            '"' -> i = skipString(s, i)
                            '{', '[' -> { depth++; i++ }
                            '}', ']' -> {
                                depth--; i++
                                if (depth == 0) return i
                            }
                            else -> i++
                        }
                    }
                    -1
                }
                else -> {
                    var i = start
                    while (i < s.length && s[i] != ',' && s[i] != '}' && s[i] != ']' && !s[i].isWhitespace()) i++
                    i
                }
            }
        }
    }
}
