package dev.jev.wechatmood.usage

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
        // 1,000,000 input includes 600,000 cached => 400,000 uncached
        // uncached: 0.4 * 2.0 = 0.8; cached: 0.6 * 0.2 = 0.12; output: 0.5 * 3.0 = 1.5 => total 2.42
        // cache saved: 0.6 * (2.0 - 0.2) = 1.08
        val result = price.calculate(ms(2026, 12, 5, 14, 0), TokenUsage(1_000_000, 500_000, 600_000), shanghai)
        assertNotNull(result)
        assertEquals(PriceCurrency.CNY, result!!.currency)
        assertEquals(2.42, result.cost, 1e-9)
        assertEquals(1.08, result.cacheSaved, 1e-9)
        assertEquals(0.0, result.offPeakSaved, 1e-9)
        assertFalse(result.offPeakApplied)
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

    @Test fun `off-peak discount handles Beijing time window and midnight crossing accurately`() {
        val deepseekOffPeak = OffPeakDiscount(
            enabled = true,
            startMinute = 30,   // 00:30
            endMinute = 510,    // 08:30
            percent = 50,
            useBeijingTime = true,
        )
        val price = ModelPrice(
            model = "deepseek-chat",
            currency = PriceCurrency.CNY,
            inputPerMillion = 2.0,
            cachedPerMillion = 0.2,
            outputPerMillion = 3.0,
            offPeak = deepseekOffPeak,
        )
        assertFalse(deepseekOffPeak.matches(ms(2026, 12, 5, 0, 29, shanghai), newYork))
        assertTrue(deepseekOffPeak.matches(ms(2026, 12, 5, 0, 30, shanghai), newYork))
        assertTrue(deepseekOffPeak.matches(ms(2026, 12, 5, 8, 29, shanghai), newYork))
        assertFalse(deepseekOffPeak.matches(ms(2026, 12, 5, 8, 30, shanghai), newYork))

        val nightCall = price.calculate(ms(2026, 12, 5, 2, 0, shanghai), TokenUsage(1_000_000, 0, 0), newYork)!!
        assertTrue(nightCall.offPeakApplied)
        assertEquals(1.0, nightCall.cost, 1e-9)
        assertEquals(1.0, nightCall.offPeakSaved, 1e-9)

        val crossMidnight = OffPeakDiscount(
            enabled = true,
            startMinute = 23 * 60, // 23:00
            endMinute = 7 * 60,    // 07:00
            percent = 25,
            useBeijingTime = true,
        )
        assertTrue(crossMidnight.matches(ms(2026, 12, 5, 23, 30, shanghai), shanghai))
        assertTrue(crossMidnight.matches(ms(2026, 12, 5, 6, 59, shanghai), shanghai))
        assertFalse(crossMidnight.matches(ms(2026, 12, 5, 12, 0, shanghai), shanghai))
        assertEquals("2.5 折", crossMidnight.discountLabel())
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

    @Test fun `budget meters classify ok warning and exceeded states and JSON round-trips cleanly`() {
        assertEquals(BudgetLevel.OK, BudgetMeter("今日预算", PriceCurrency.CNY, 0.5, 2.0).level)
        assertEquals(BudgetLevel.WARNING, BudgetMeter("今日预算", PriceCurrency.CNY, 1.6, 2.0).level)
        assertEquals(BudgetLevel.EXCEEDED, BudgetMeter("今日预算", PriceCurrency.CNY, 2.0, 2.0).level)

        val original = ModelPrice(
            model = "deepseek-reasoner",
            currency = PriceCurrency.CNY,
            inputPerMillion = 4.0,
            cachedPerMillion = 1.0,
            outputPerMillion = 16.0,
            offPeak = OffPeakDiscount(true, 30, 510, 25, true),
        )
        assertEquals(original, ModelPrice.fromJson(original.toJson()))

        val budget = BudgetConfig(PriceCurrency.CNY, dailyLimit = 2.5, monthlyLimit = 50.0, notifyOnExceed = true)
        assertEquals(budget, BudgetConfig.fromJson(budget.toJson()))
    }
}
