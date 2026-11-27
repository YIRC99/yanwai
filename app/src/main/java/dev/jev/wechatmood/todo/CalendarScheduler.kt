package dev.jev.wechatmood.todo

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import java.util.TimeZone

data class CalendarCandidate(
    val id: Long,
    val displayName: String,
    val accountType: String,
    val accessLevel: Int,
    val primary: Boolean,
    val visible: Boolean,
)

sealed class CalendarResult {
    data class Success(val eventId: Long, val calendarName: String) : CalendarResult()
    object PermissionDenied : CalendarResult()
    object NoCalendar : CalendarResult()
    data class Failed(val reason: String) : CalendarResult()
}

object CalendarScheduler {
    fun hasPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

    fun selectCalendar(candidates: List<CalendarCandidate>): CalendarCandidate? {
        val writable = candidates.filter { it.accessLevel >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR }
        return writable.firstOrNull { it.primary && it.visible }
            ?: writable.firstOrNull { it.visible && it.accountType == CalendarContract.ACCOUNT_TYPE_LOCAL }
            ?: writable.firstOrNull { it.visible }
            ?: writable.firstOrNull()
    }

    fun insertEvent(ctx: Context, item: TodoItem, durationMinutes: Int = 30): CalendarResult {
        if (!hasPermission(ctx)) return CalendarResult.PermissionDenied
        val target = queryCalendars(ctx).let(::selectCalendar) ?: return CalendarResult.NoCalendar
        return runCatching {
            val resolver = ctx.contentResolver
            val endAt = item.dueAt + durationMinutes.coerceAtLeast(15) * 60_000L
            val eventValues = ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, target.id)
                put(CalendarContract.Events.TITLE, item.title)
                put(CalendarContract.Events.DESCRIPTION, eventDescription(item))
                put(CalendarContract.Events.DTSTART, item.dueAt)
                put(CalendarContract.Events.DTEND, endAt)
                put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
                put(CalendarContract.Events.HAS_ALARM, 1)
            }
            val eventUri = resolver.insert(CalendarContract.Events.CONTENT_URI, eventValues)
                ?: return CalendarResult.Failed("日历未能创建日程")
            val eventId = ContentUris.parseId(eventUri)
            val reminderValues = ContentValues().apply {
                put(CalendarContract.Reminders.EVENT_ID, eventId)
                put(CalendarContract.Reminders.MINUTES, item.reminderMinutes.coerceIn(0, 1440))
                put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
            }
            resolver.insert(CalendarContract.Reminders.CONTENT_URI, reminderValues)
            CalendarResult.Success(eventId, target.displayName.ifBlank { "手机日历" })
        }.getOrElse { error ->
            CalendarResult.Failed(error.message?.take(80) ?: "写入日历失败")
        }
    }

    fun systemCalendarIntent(item: TodoItem, durationMinutes: Int = 30): Intent =
        Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI).apply {
            putExtra(CalendarContract.Events.TITLE, item.title)
            putExtra(CalendarContract.Events.DESCRIPTION, eventDescription(item))
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, item.dueAt)
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, item.dueAt + durationMinutes.coerceAtLeast(15) * 60_000L)
        }

    private fun eventDescription(item: TodoItem): String = buildString {
        if (item.detail.isNotBlank()) append(item.detail).append("\n\n")
        val from = item.contactName.ifBlank { item.speaker }
        if (from.isNotBlank()) append("来自：").append(from).append('\n')
        if (item.quote.isNotBlank()) append("原话：「").append(item.quote).append('」')
    }.trim()

    private fun queryCalendars(ctx: Context): List<CalendarCandidate> {
        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.ACCOUNT_TYPE,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
            CalendarContract.Calendars.IS_PRIMARY,
            CalendarContract.Calendars.VISIBLE,
        )
        return runCatching {
            ctx.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, projection, null, null, null)?.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(
                            CalendarCandidate(
                                id = cursor.getLong(0),
                                displayName = cursor.getString(1).orEmpty(),
                                accountType = cursor.getString(2).orEmpty(),
                                accessLevel = cursor.getInt(3),
                                primary = cursor.getInt(4) == 1,
                                visible = cursor.getInt(5) == 1,
                            )
                        )
                    }
                }
            }.orEmpty()
        }.getOrDefault(emptyList())
    }
}
