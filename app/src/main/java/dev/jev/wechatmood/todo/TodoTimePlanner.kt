package dev.jev.wechatmood.todo

import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

object TodoTimePlanner {
    private const val FIVE_MINUTES_MS = 5 * 60_000L
    private const val FIFTEEN_MINUTES_MS = 15 * 60_000L
    private const val ONE_YEAR_MS = 365L * 86_400_000L
    private val sensitive = Regex("""验证码|密码|手机号|微信号|(?<!\d)1[3-9]\d{9}(?!\d)""")

    fun parseExplicitDueAt(
        rawDueAt: String?,
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        val raw = rawDueAt?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) } ?: return null
        val parsed = runCatching { OffsetDateTime.parse(raw).toInstant().toEpochMilli() }.getOrNull()
            ?: runCatching { ZonedDateTime.parse(raw).toInstant().toEpochMilli() }.getOrNull()
            ?: runCatching { LocalDateTime.parse(raw.replace(' ', 'T')).atZone(zone).toInstant().toEpochMilli() }.getOrNull()
            ?: runCatching { LocalDate.parse(raw).atTime(9, 0).atZone(zone).toInstant().toEpochMilli() }.getOrNull()
            ?: return null
        if (parsed < nowMillis - FIVE_MINUTES_MS || parsed > nowMillis + ONE_YEAR_MS) return null
        return if (parsed < nowMillis) nowMillis + FIFTEEN_MINUTES_MS else parsed
    }

    fun resolveDueAt(
        rawDueAt: String?,
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Pair<Long, Boolean> {
        parseExplicitDueAt(rawDueAt, nowMillis, zone)?.let { return it to true }
        return defaultDueAt(nowMillis, zone) to false
    }

    fun defaultDueAt(nowMillis: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        var target = Instant.ofEpochMilli(nowMillis).atZone(zone).plusHours(2).withSecond(0).withNano(0)
        val remainder = target.minute % 5
        if (remainder != 0) target = target.plusMinutes((5 - remainder).toLong())
        target = when {
            target.hour >= 22 -> target.toLocalDate().plusDays(1).atTime(9, 0).atZone(zone)
            target.hour < 8 -> target.toLocalDate().atTime(9, 0).atZone(zone)
            else -> target
        }
        return target.toInstant().toEpochMilli()
    }

    fun parseDraft(
        obj: JSONObject?,
        defaultMessageId: Long = 0,
        defaultMessageTime: Long = 0,
        defaultQuote: String = "",
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): TodoDraft? {
        if (obj == null) return null
        val title = obj.optString("title").trim()
        if (title.length !in 2..80 || title.any(Char::isISOControl) || sensitive.containsMatchIn(title)) return null
        val rawDetail = obj.optString("detail").trim()
        if (rawDetail.any { it.isISOControl() && it != '\n' }) return null
        val detail = rawDetail.replace(Regex("\\s+"), " ").take(300)
        if (sensitive.containsMatchIn(detail)) return null
        val quote = obj.optString("quote").trim().ifEmpty { defaultQuote.trim() }.take(160)
        if (quote.any { it.isISOControl() && it != '\n' } || sensitive.containsMatchIn(quote)) return null
        val messageId = obj.optLong("id", defaultMessageId).let { if (it > 0) it else defaultMessageId }
        val messageTime = obj.optLong("time", defaultMessageTime).let { if (it > 0) it else defaultMessageTime }
        val rawDue = obj.optString("due_at").trim().ifEmpty { obj.optString("dueAt").trim() }
            .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        val explicitDue = parseExplicitDueAt(rawDue, nowMillis, zone)
        val dueHint = obj.optString("due_hint").trim().ifEmpty { obj.optString("dueHint").trim() }.take(40)
        val reminder = obj.optInt("reminder_minutes", obj.optInt("reminderMinutes", 15)).coerceIn(0, 1440)
        return TodoDraft(
            title = title,
            detail = detail,
            quote = quote,
            messageId = messageId,
            messageTime = messageTime,
            dueAt = explicitDue,
            dueHint = dueHint,
            reminderMinutes = reminder,
        )
    }
}
