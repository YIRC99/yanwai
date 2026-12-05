package dev.jev.wechatmood.usage

import org.json.JSONObject

/** A null counter was not reported. Cache reads are already part of the input. */
data class TokenUsage(
    val input: Long? = null,
    val output: Long? = null,
    val cached: Long? = null,
    val reportedTotal: Long? = null,
) {
    val total: Long? get() = reportedTotal ?: sumKnown(input, output)

    /** Stream frames contain cumulative snapshots, occasionally with only some fields. */
    fun update(usage: JSONObject?): TokenUsage {
        if (usage == null) return this
        val hit = usage.optJSONObject("prompt_tokens_details").count("cached_tokens")
            ?: usage.optJSONObject("input_tokens_details").count("cached_tokens")
            ?: usage.count("prompt_cache_hit_tokens") ?: usage.count("cached_tokens")
        val prompt = usage.count("prompt_tokens") ?: usage.count("input_tokens")
            ?: sumKnown(hit, usage.count("prompt_cache_miss_tokens"))
        return TokenUsage(prompt ?: input, usage.count("completion_tokens") ?: usage.count("output_tokens") ?: output,
            hit ?: cached, usage.count("total_tokens") ?: reportedTotal)
    }
}

private fun JSONObject?.count(key: String): Long? =
    this?.opt(key)?.toString()?.toLongOrNull()?.takeIf { it >= 0 }

private fun sumKnown(a: Long?, b: Long?): Long? =
    if (a != null && b != null && a <= Long.MAX_VALUE - b) a + b else null

internal data class UsageEvent(val id: String, val at: Long, val model: String, val usage: TokenUsage,
    val scope: UsageScope = UsageScope.unknown)
