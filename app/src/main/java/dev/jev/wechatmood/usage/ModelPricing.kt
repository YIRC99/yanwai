package dev.jev.wechatmood.usage

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

internal enum class PriceCurrency(val code: String, val symbol: String, val label: String) {
    CNY("CNY", "¥", "人民币 (¥)"),
    USD("USD", "$", "美元 ($)");

    companion object {
        fun read(code: String?): PriceCurrency = entries.firstOrNull { it.code == code } ?: CNY
    }
}

/**
 * Optional time-of-day billing multiplier rule (e.g. 00:30–08:30 at 50%, or 09:00–12:00 at 150%).
 * Multiple rules can be configured per model; the first matching rule applies, otherwise 100%.
 */
internal data class TimePriceRule(
    val startMinute: Int = 30,
    val endMinute: Int = 510,
    val percent: Int = 50,
    val useBeijingTime: Boolean = true,
) {
    fun matches(atMs: Long, deviceZone: ZoneId): Boolean {
        val start = startMinute.coerceIn(0, 1439)
        val end = endMinute.coerceIn(0, 1439)
        if (start == end || percent !in MIN_PERCENT..MAX_PERCENT) return false
        val zone = if (useBeijingTime) BEIJING_ZONE else deviceZone
        val time = Instant.ofEpochMilli(atMs).atZone(zone).toLocalTime()
        val minute = time.hour * 60 + time.minute
        return if (start < end) {
            minute in start until end
        } else {
            minute >= start || minute < end
        }
    }

    fun windowLabel(): String = "${formatMinute(startMinute)}–${formatMinute(endMinute)}"

    fun percentLabel(): String = "$percent%"

    fun summaryLabel(): String = "${windowLabel()} · ${percent}%计费"

    fun toJson(): JSONObject = JSONObject()
        .put("startMinute", startMinute)
        .put("endMinute", endMinute)
        .put("percent", percent)
        .put("useBeijingTime", useBeijingTime)

    companion object {
        const val MIN_PERCENT = 1
        const val MAX_PERCENT = 500
        val BEIJING_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

        fun formatMinute(minute: Int): String {
            val clamped = minute.coerceIn(0, 1439)
            return String.format(Locale.US, "%02d:%02d", clamped / 60, clamped % 60)
        }

        fun fromJson(obj: JSONObject?): TimePriceRule? {
            if (obj == null) return null
            val start = obj.optInt("startMinute", 30).coerceIn(0, 1439)
            val end = obj.optInt("endMinute", 510).coerceIn(0, 1439)
            val pct = obj.optInt("percent", 100)
            if (start == end || pct !in MIN_PERCENT..MAX_PERCENT) return null
            return TimePriceRule(
                startMinute = start,
                endMinute = end,
                percent = pct,
                useBeijingTime = obj.optBoolean("useBeijingTime", true),
            )
        }
    }
}

/** Per-model unit pricing in currency per 1,000,000 tokens. */
internal data class ModelPrice(
    val model: String,
    val currency: PriceCurrency = PriceCurrency.CNY,
    val inputPerMillion: Double,
    val cachedPerMillion: Double? = null,
    val outputPerMillion: Double,
    val timeRules: List<TimePriceRule> = emptyList(),
) {
    val effectiveCachedPerMillion: Double get() = cachedPerMillion ?: inputPerMillion

    fun calculate(atMs: Long, usage: TokenUsage, deviceZone: ZoneId): CallCost? {
        if (usage.input == null && usage.output == null) return null
        val input = (usage.input ?: 0L).coerceAtLeast(0L)
        val output = (usage.output ?: 0L).coerceAtLeast(0L)
        val cached = usage.cached?.takeIf { it in 0L..input } ?: 0L
        val uncached = (input - cached).coerceAtLeast(0L)

        val matched = timeRules.firstOrNull { it.matches(atMs, deviceZone) }
        val multiplier = matched?.let { it.percent / 100.0 } ?: 1.0

        val baseInput = (uncached * inputPerMillion + cached * effectiveCachedPerMillion) / 1_000_000.0
        val baseOutput = (output * outputPerMillion) / 1_000_000.0
        val baseTotal = baseInput + baseOutput
        val cost = baseTotal * multiplier
        val cacheSaved = if (cached > 0L && effectiveCachedPerMillion < inputPerMillion) {
            (cached * (inputPerMillion - effectiveCachedPerMillion) / 1_000_000.0) * multiplier
        } else 0.0
        // Positive = saved by discount; negative = extra cost from surge pricing.
        val timeDelta = baseTotal - cost
        val appliedPercent = matched?.percent?.takeIf { it != 100 }
        return CallCost(currency, cost, cacheSaved, timeDelta, appliedPercent)
    }

    fun summaryText(): String = buildString {
        append(currency.symbol)
        append(formatUnit(inputPerMillion))
        append(" / ")
        if (cachedPerMillion != null) {
            append(currency.symbol).append(formatUnit(cachedPerMillion))
        } else {
            append("同输入")
        }
        append(" / ")
        append(currency.symbol).append(formatUnit(outputPerMillion))
        when (timeRules.size) {
            0 -> Unit
            1 -> append(" · ").append(timeRules.first().summaryLabel())
            else -> append(" · ").append(timeRules.size).append(" 个计费时段")
        }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("model", model)
        .put("currency", currency.code)
        .put("input", inputPerMillion)
        .apply { if (cachedPerMillion != null) put("cached", cachedPerMillion) }
        .put("output", outputPerMillion)
        .put("timeRules", JSONArray().apply { timeRules.forEach { put(it.toJson()) } })

    companion object {
        fun normalizeKey(model: String): String = model.trim().lowercase(Locale.ROOT)

        fun formatUnit(value: Double): String {
            val s = String.format(Locale.US, "%.4f", value).trimEnd('0').trimEnd('.')
            return s.ifEmpty { "0" }
        }

        fun fromJson(obj: JSONObject): ModelPrice? {
            val model = obj.optString("model", "").trim()
            if (model.isEmpty()) return null
            val input = obj.optDouble("input", Double.NaN)
            val output = obj.optDouble("output", Double.NaN)
            if (input.isNaN() || output.isNaN() || input < 0.0 || output < 0.0) return null
            val cached = if (obj.has("cached") && !obj.isNull("cached")) {
                obj.optDouble("cached", Double.NaN).takeIf { !it.isNaN() && it >= 0.0 }
            } else null

            val rules = buildList {
                val arr = obj.optJSONArray("timeRules")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        TimePriceRule.fromJson(arr.optJSONObject(i))?.let(::add)
                    }
                } else {
                    // Migrate legacy single offPeak object seamlessly.
                    val legacy = obj.optJSONObject("offPeak")
                    if (legacy != null && legacy.optBoolean("enabled", false)) {
                        TimePriceRule.fromJson(legacy)?.let(::add)
                    }
                }
            }
            return ModelPrice(
                model = model,
                currency = PriceCurrency.read(obj.optString("currency", PriceCurrency.CNY.code)),
                inputPerMillion = input,
                cachedPerMillion = cached,
                outputPerMillion = output,
                timeRules = rules,
            )
        }
    }
}

internal data class CallCost(
    val currency: PriceCurrency,
    val cost: Double,
    val cacheSaved: Double,
    /** Positive = saved (discount < 100%), negative = extra cost (surge > 100%). */
    val timeSavedDelta: Double,
    val appliedTimePercent: Int?,
)

internal data class CostTotals(
    val byCurrency: Map<PriceCurrency, Double> = emptyMap(),
    val cacheSavedByCurrency: Map<PriceCurrency, Double> = emptyMap(),
    /** Net time-rule delta per currency: > 0 means net saved, < 0 means net extra cost. */
    val timeDeltaByCurrency: Map<PriceCurrency, Double> = emptyMap(),
    val pricedCalls: Long = 0L,
    val unpricedModelCalls: Long = 0L,
    val missingSplitCalls: Long = 0L,
) {
    val hasPriced: Boolean get() = pricedCalls > 0L && byCurrency.isNotEmpty()
    val hasCacheSavings: Boolean get() = cacheSavedByCurrency.values.any { it > 0.0 }
    val hasTimeAdjustment: Boolean get() = timeDeltaByCurrency.values.any { kotlin.math.abs(it) > 1e-9 }
    val unpricedCalls: Long get() = unpricedModelCalls + missingSplitCalls

    fun amountIn(currency: PriceCurrency): Double = byCurrency[currency] ?: 0.0
}

internal class CostAccumulator {
    private val costs = mutableMapOf<PriceCurrency, Double>()
    private val cacheSaved = mutableMapOf<PriceCurrency, Double>()
    private val timeDelta = mutableMapOf<PriceCurrency, Double>()
    private var priced = 0L
    private var unpricedModel = 0L
    private var missingSplit = 0L

    fun add(price: ModelPrice?, atMs: Long, usage: TokenUsage, zone: ZoneId): CallCost? {
        if (price == null) {
            unpricedModel++
            return null
        }
        val calculated = price.calculate(atMs, usage, zone)
        if (calculated == null) {
            missingSplit++
            return null
        }
        priced++
        costs[calculated.currency] = (costs[calculated.currency] ?: 0.0) + calculated.cost
        if (calculated.cacheSaved > 0.0) {
            cacheSaved[calculated.currency] = (cacheSaved[calculated.currency] ?: 0.0) + calculated.cacheSaved
        }
        if (kotlin.math.abs(calculated.timeSavedDelta) > 1e-12) {
            timeDelta[calculated.currency] = (timeDelta[calculated.currency] ?: 0.0) + calculated.timeSavedDelta
        }
        return calculated
    }

    fun build(): CostTotals = CostTotals(
        byCurrency = costs.toMap(),
        cacheSavedByCurrency = cacheSaved.toMap(),
        timeDeltaByCurrency = timeDelta.filterValues { kotlin.math.abs(it) > 1e-9 },
        pricedCalls = priced,
        unpricedModelCalls = unpricedModel,
        missingSplitCalls = missingSplit,
    )
}

internal data class BudgetConfig(
    val currency: PriceCurrency = PriceCurrency.CNY,
    val dailyLimit: Double? = null,
    val monthlyLimit: Double? = null,
    val notifyOnExceed: Boolean = true,
) {
    val hasAnyLimit: Boolean get() = (dailyLimit != null && dailyLimit > 0.0) || (monthlyLimit != null && monthlyLimit > 0.0)

    fun toJson(): JSONObject = JSONObject()
        .put("currency", currency.code)
        .apply {
            if (dailyLimit != null && dailyLimit > 0.0) put("dailyLimit", dailyLimit)
            if (monthlyLimit != null && monthlyLimit > 0.0) put("monthlyLimit", monthlyLimit)
        }
        .put("notifyOnExceed", notifyOnExceed)

    companion object {
        fun fromJson(obj: JSONObject?): BudgetConfig {
            if (obj == null) return BudgetConfig()
            val daily = if (obj.has("dailyLimit") && !obj.isNull("dailyLimit")) {
                obj.optDouble("dailyLimit", Double.NaN).takeIf { !it.isNaN() && it > 0.0 }
            } else null
            val monthly = if (obj.has("monthlyLimit") && !obj.isNull("monthlyLimit")) {
                obj.optDouble("monthlyLimit", Double.NaN).takeIf { !it.isNaN() && it > 0.0 }
            } else null
            return BudgetConfig(
                currency = PriceCurrency.read(obj.optString("currency", PriceCurrency.CNY.code)),
                dailyLimit = daily,
                monthlyLimit = monthly,
                notifyOnExceed = obj.optBoolean("notifyOnExceed", true),
            )
        }
    }
}

internal enum class BudgetLevel { OK, WARNING, EXCEEDED }

internal data class BudgetMeter(
    val label: String,
    val currency: PriceCurrency,
    val spent: Double,
    val limit: Double,
) {
    val ratio: Double get() = if (limit <= 0.0) 0.0 else (spent / limit).coerceAtLeast(0.0)
    val level: BudgetLevel get() = when {
        spent >= limit -> BudgetLevel.EXCEEDED
        ratio >= 0.8 -> BudgetLevel.WARNING
        else -> BudgetLevel.OK
    }
}

internal object PriceFormatter {
    fun format(currency: PriceCurrency, amount: Double): String {
        val safe = amount.coerceAtLeast(0.0)
        val pattern = when {
            safe == 0.0 -> "%.2f"
            safe < 0.01 -> "%.4f"
            safe < 1.0 -> "%.3f"
            else -> "%.2f"
        }
        return currency.symbol + String.format(Locale.US, pattern, safe)
    }

    fun formatMap(values: Map<PriceCurrency, Double>): String {
        if (values.isEmpty()) return ""
        return PriceCurrency.entries
            .filter { values.containsKey(it) }
            .joinToString(" + ") { format(it, values.getValue(it)) }
    }
}
