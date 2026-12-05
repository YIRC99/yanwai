package dev.jev.wechatmood.usage

import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

internal enum class UsagePeriod { TODAY, WEEK, ALL, DATE }
internal data class UsageFilter(val kind: ChatKind? = null, val chat: String? = null, val action: String? = null)
internal data class UsageQuery(val period: UsagePeriod, val day: LocalDate, val month: YearMonth,
    val today: LocalDate, val zone: ZoneId, val filter: UsageFilter) {
    val start: Long get() = when (period) {
        UsagePeriod.ALL -> 0L
        UsagePeriod.WEEK -> midnight(today.minusDays(6))
        UsagePeriod.TODAY -> midnight(today)
        UsagePeriod.DATE -> midnight(day)
    }
    val end: Long get() = midnight((if (period == UsagePeriod.DATE) day else today).plusDays(1))
    private fun midnight(date: LocalDate) = date.atStartOfDay(zone).toInstant().toEpochMilli()

    fun monthBins(): List<UsageBin> = (1..month.lengthOfMonth()).map { n ->
        val date = month.atDay(n)
        UsageBin(midnight(date), midnight(date.plusDays(1)), n.toString(), date.toString())
    }

    fun trendBins(first: Long?): List<UsageBin> {
        if (period == UsagePeriod.TODAY || period == UsagePeriod.DATE) {
            val date = if (period == UsagePeriod.DATE) day else today
            return (0 until 24 step 4).map { hour ->
                val start = date.atTime(hour, 0).atZone(zone)
                val finish = if (hour == 20) date.plusDays(1).atStartOfDay(zone) else date.atTime(hour + 4, 0).atZone(zone)
                UsageBin(start.toInstant().toEpochMilli(), finish.toInstant().toEpochMilli(),
                    "%02d".format(hour), "$date  %02d:00–%02d:00".format(hour, hour + 4))
            }
        }
        val oldest = if (period == UsagePeriod.WEEK) today.minusDays(6)
            else first?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() } ?: today
        val days = ChronoUnit.DAYS.between(oldest, today) + 1
        val step = ((days + 6) / 7).coerceAtLeast(1)
        val short = DateTimeFormatter.ofPattern("M/d")
        return buildList {
            var date = oldest
            while (date <= today) {
                val next = minOf(date.plusDays(step), today.plusDays(1))
                val last = next.minusDays(1)
                add(UsageBin(midnight(date), midnight(next), short.format(date),
                    if (date == last) date.toString() else "$date 至 $last"))
                date = next
            }
        }
    }
}

internal data class UsageBin(val start: Long, val end: Long, val label: String, val title: String)
internal data class UsagePoint(val bin: UsageBin, val calls: Long = 0, val total: Long? = null,
    val input: Long? = null, val output: Long? = null, val cached: Long? = null)
internal data class UsageChat(val kind: ChatKind, val key: String, val label: String, val calls: Long, val total: Long?)
internal data class UsageAction(val action: String, val calls: Long, val total: Long?, val cached: Long?)
internal data class UsageModel(val model: String, val calls: Long, val total: Long?)
