package dev.jev.wechatmood.usage

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class ModelPricingTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val newYork = ZoneId.of("America/New_York")

    private fun ms(year: Int, month: Int, day: Int, hour: Int, minute: Int, zone: ZoneId = shanghai): Long =
        LocalDateTime.of(year, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    @Test fun `calculates uncached input, cached hit, output, and cache savings without double counting`() {
        val price = ModelPrice(
            model = "deepseek-chat",
            currency = PriceCurrency.CNY,
            inputPerMillion = 2.0,
            cachedPerMillion = 0.2,
            outputPerMillion = 3.0,
        )
        val result = price.calculate(ms(2026, 12, 5, 14, 0), TokenUsage(1_000_000, 500_000, 600_000), shanghai)
        assertNotNull(result)
        assertEquals(PriceCurrency.CNY, result!!.currency)
        assertEquals(2.42, result.cost, 1e-9)
        assertEquals(1.08, result.cacheSaved, 1e-9)
        assertEquals(0.0, result.timeSavedDelta, 1e-9)
        assertNull(result.appliedTimePercent)
    }

    @Test fun `null cached price defaults to input price and produces zero cache savings`() {
        val price = ModelPrice(
            model = "gpt-4o-mini",
            currency = PriceCurrency.USD,
            inputPerMillion = 0.15,
            cachedPerMillion = null,
            outputPerMillion = 0.60,
        )
        val result = price.calculate(ms(2026, 12, 5, 14, 0), TokenUsage(1_000_000, 1_000_000, 500_000), shanghai)!!
        assertEquals(0.75, result.cost, 1e-9)
        assertEquals(0.0, result.cacheSaved, 1e-9)
    }

    @Test fun `multiple time rules support both off-peak discounts and peak surcharges plus midnight crossing`() {
        val nightDiscount = TimePriceRule(
            startMinute = 30,   // 00:30
            endMinute = 510,    // 08:30
            percent = 50,
            useBeijingTime = true,
        )
        val peakSurge = TimePriceRule(
            startMinute = 19 * 60, // 19:00
            endMinute = 22 * 60,   // 22:00
            percent = 150,
            useBeijingTime = true,
        )
        val crossMidnight = TimePriceRule(
            startMinute = 23 * 60, // 23:00
            endMinute = 30,        // 00:30
            percent = 80,
            useBeijingTime = true,
        )
        val price = ModelPrice(
            model = "relay-model",
            currency = PriceCurrency.CNY,
            inputPerMillion = 2.0,
            cachedPerMillion = 0.2,
            outputPerMillion = 3.0,
            timeRules = listOf(nightDiscount, peakSurge, crossMidnight),
        )
        // Even if device is in New York, Beijing-time rule matches 02:00 Beijing
        val nightCall = price.calculate(ms(2026, 12, 5, 2, 0, shanghai), TokenUsage(1_000_000, 0, 0), newYork)!!
        assertEquals(50, nightCall.appliedTimePercent)
        assertEquals(1.0, nightCall.cost, 1e-9)
        assertEquals(1.0, nightCall.timeSavedDelta, 1e-9) // saved ¥1.0

        // Peak surge at 20:00 Beijing => 150% => ¥3.0, delta = -¥1.0
        val peakCall = price.calculate(ms(2026, 12, 5, 20, 0, shanghai), TokenUsage(1_000_000, 0, 0), shanghai)!!
        assertEquals(150, peakCall.appliedTimePercent)
        assertEquals(3.0, peakCall.cost, 1e-9)
        assertEquals(-1.0, peakCall.timeSavedDelta, 1e-9) // extra ¥1.0

        // Midnight crossing at 23:30 and 00:15 => 80%
        val lateCall = price.calculate(ms(2026, 12, 5, 23, 30, shanghai), TokenUsage(1_000_000, 0, 0), shanghai)!!
        assertEquals(80, lateCall.appliedTimePercent)
        assertEquals(1.6, lateCall.cost, 1e-9)
        val earlyCall = price.calculate(ms(2026, 12, 6, 0, 15, shanghai), TokenUsage(1_000_000, 0, 0), shanghai)!!
        assertEquals(80, earlyCall.appliedTimePercent)

        // Regular hour at 14:00 => 100%
        val regularCall = price.calculate(ms(2026, 12, 5, 14, 0, shanghai), TokenUsage(1_000_000, 0, 0), shanghai)!!
        assertNull(regularCall.appliedTimePercent)
        assertEquals(2.0, regularCall.cost, 1e-9)
        assertEquals(0.0, regularCall.timeSavedDelta, 1e-9)
    }

    @Test fun `accumulator separates currencies and tracks unpriced and missing split calls honestly`() {
        val cny = ModelPrice("deepseek-chat", PriceCurrency.CNY, 2.0, 0.2, 3.0)
        val usd = ModelPrice("gpt-4o-mini", PriceCurrency.USD, 0.15, 0.075, 0.6)
        val acc = CostAccumulator()
        val t = ms(2026, 12, 5, 14, 0)
        acc.add(cny, t, TokenUsage(500_000, 100_000, 0), shanghai) // 1.0 + 0.3 = ¥1.30
        acc.add(usd, t, TokenUsage(1_000_000, 0, 0), shanghai)     // $0.15
        acc.add(null, t, TokenUsage(1000, 100, 0), shanghai)       // unpriced model
        acc.add(cny, t, TokenUsage(null, null, null, 500), shanghai) // missing input/output split

        val totals = acc.build()
        assertTrue(totals.hasPriced)
        assertEquals(2L, totals.pricedCalls)
        assertEquals(1L, totals.unpricedModelCalls)
        assertEquals(1L, totals.missingSplitCalls)
        assertEquals("¥1.30 + \$0.150", PriceFormatter.formatMap(totals.byCurrency))
    }

    @Test fun `budget meters, multi-rule JSON round-trip, and legacy offPeak migration work cleanly`() {
        assertEquals(BudgetLevel.OK, BudgetMeter("今日预算", PriceCurrency.CNY, 0.5, 2.0).level)
        assertEquals(BudgetLevel.WARNING, BudgetMeter("今日预算", PriceCurrency.CNY, 1.6, 2.0).level)
        assertEquals(BudgetLevel.EXCEEDED, BudgetMeter("今日预算", PriceCurrency.CNY, 2.0, 2.0).level)

        val original = ModelPrice(
            model = "deepseek-reasoner",
            currency = PriceCurrency.CNY,
            inputPerMillion = 4.0,
            cachedPerMillion = 1.0,
            outputPerMillion = 16.0,
            timeRules = listOf(
                TimePriceRule(30, 510, 25, true),
                TimePriceRule(19 * 60, 22 * 60, 120, false),
            ),
        )
        assertEquals(original, ModelPrice.fromJson(original.toJson()))

        // Legacy v2.32.0 single offPeak object migrates cleanly into timeRules
        val legacyJson = JSONObject()
            .put("model", "deepseek-chat")
            .put("currency", "CNY")
            .put("input", 2.0)
            .put("cached", 0.2)
            .put("output", 3.0)
            .put("offPeak", JSONObject()
                .put("enabled", true)
                .put("startMinute", 30)
                .put("endMinute", 510)
                .put("percent", 50)
                .put("useBeijingTime", true))
        val migrated = ModelPrice.fromJson(legacyJson)!!
        assertEquals(listOf(TimePriceRule(30, 510, 50, true)), migrated.timeRules)

        val budget = BudgetConfig(PriceCurrency.CNY, dailyLimit = 2.5, monthlyLimit = 50.0, notifyOnExceed = true)
        assertEquals(budget, BudgetConfig.fromJson(budget.toJson()))
    }
}
