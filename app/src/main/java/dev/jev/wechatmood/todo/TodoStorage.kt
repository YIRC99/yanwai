package dev.jev.wechatmood.todo

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.memory.MemoryStorage
import org.json.JSONArray
import org.json.JSONObject

/** Persistent local store for AI-detected action items with cross-channel deduplication. */
object TodoStorage {
    const val FILE = "todo_reminders_v1"
    private const val KEY_ENABLED = "todo_reminders_enabled"
    private const val KEY_ITEMS = "todo_items_v1"
    private const val MAX_ITEMS = 200
    private const val MEMORY_MAX_AGE_MS = 14L * 86_400_000L

    fun prefs(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    @Synchronized fun enabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, true)

    @Synchronized fun setEnabled(ctx: Context, value: Boolean) {
        check(prefs(ctx).edit().putBoolean(KEY_ENABLED, value).commit())
    }

    internal fun todoId(conversationKey: String, messageId: Long): String =
        AnalysisCacheKey.digest("todo-v1", conversationKey, messageId.toString())

    @Synchronized fun all(ctx: Context): List<TodoItem> = readAll(ctx).sortedWith(
        compareBy<TodoItem> {
            when (it.status) {
                TodoStatus.PENDING -> 0
                TodoStatus.SCHEDULED -> 1
                TodoStatus.DISMISSED -> 2
            }
        }.thenBy { if (it.status == TodoStatus.PENDING) it.dueAt else -it.updatedAt }
            .thenByDescending { it.updatedAt }
    )

    @Synchronized fun pendingCount(ctx: Context): Int = readAll(ctx).count { it.status == TodoStatus.PENDING }

    @Synchronized fun find(ctx: Context, id: String?): TodoItem? =
        if (id.isNullOrBlank()) null else readAll(ctx).firstOrNull { it.id == id }

    @Synchronized fun recordFromMemory(
        ctx: Context,
        conversationKey: String,
        talker: String,
        contactName: String,
        speaker: String,
        draft: TodoDraft,
        nowMillis: Long = System.currentTimeMillis(),
    ): TodoItem? {
        if (talker.isBlank() || draft.messageId <= 0) return null
        return record(ctx, conversationKey, talker, contactName, speaker, draft, source = "memory", nowMillis = nowMillis)
    }

    @Synchronized fun record(
        ctx: Context,
        conversationKey: String,
        talker: String,
        contactName: String,
        speaker: String,
        draft: TodoDraft,
        source: String = "realtime",
        nowMillis: Long = System.currentTimeMillis(),
    ): TodoItem? {
        if (!enabled(ctx)) return null
        if (talker.isBlank() || draft.messageId <= 0 || draft.title.isBlank()) return null
        if (source == "memory" && draft.messageTime > 0 && nowMillis - draft.messageTime > MEMORY_MAX_AGE_MS) {
            return null
        }
        val id = todoId(conversationKey, draft.messageId)
        val items = readAll(ctx).toMutableList()
        if (items.any { it.id == id }) return null

        val (dueAt, inferred) = if (draft.dueAt != null && draft.dueAt > 0) {
            val resolved = if (draft.dueAt < nowMillis) nowMillis + 15 * 60_000L else draft.dueAt
            resolved to true
        } else {
            TodoTimePlanner.defaultDueAt(nowMillis) to false
        }

        val item = TodoItem(
            id = id,
            talker = talker,
            contactName = contactName.trim().ifBlank { talker },
            speaker = speaker.trim().ifBlank { "对方" },
            messageId = draft.messageId,
            messageTime = draft.messageTime,
            title = draft.title.trim().take(80),
            detail = draft.detail.trim().take(300),
            quote = draft.quote.trim().take(160),
            dueAt = dueAt,
            dueInferred = inferred,
            dueHint = draft.dueHint.trim().take(40),
            reminderMinutes = draft.reminderMinutes.coerceIn(0, 1440),
            status = TodoStatus.PENDING,
            source = source,
            createdAt = nowMillis,
            updatedAt = nowMillis,
        )
        items.add(item)
        trimToLimit(items)
        saveAll(ctx, items)
        return item
    }

    @Synchronized fun update(
        ctx: Context,
        id: String,
        title: String,
        detail: String,
        dueAt: Long,
        reminderMinutes: Int,
        nowMillis: Long = System.currentTimeMillis(),
    ): TodoItem? {
        val cleanedTitle = title.trim().take(80)
        if (cleanedTitle.length < 2 || dueAt <= 0L) return null
        val items = readAll(ctx).toMutableList()
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return null
        val updated = items[index].copy(
            title = cleanedTitle,
            detail = detail.trim().take(300),
            dueAt = dueAt,
            dueInferred = true,
            reminderMinutes = reminderMinutes.coerceIn(0, 1440),
            updatedAt = nowMillis,
        )
        items[index] = updated
        saveAll(ctx, items)
        return updated
    }

    @Synchronized fun markScheduled(
        ctx: Context,
        id: String,
        eventId: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): TodoItem? = updateStatus(ctx, id, TodoStatus.SCHEDULED, eventId, nowMillis)

    @Synchronized fun markDismissed(
        ctx: Context,
        id: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): TodoItem? = updateStatus(ctx, id, TodoStatus.DISMISSED, 0L, nowMillis)

    @Synchronized fun restorePending(
        ctx: Context,
        id: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): TodoItem? = updateStatus(ctx, id, TodoStatus.PENDING, 0L, nowMillis)

    @Synchronized fun delete(ctx: Context, id: String): Boolean {
        val items = readAll(ctx).toMutableList()
        val removed = items.removeAll { it.id == id }
        if (removed) saveAll(ctx, items)
        return removed
    }

    fun dispatch(ctx: Context, uid: Int, method: String, account: String?, extras: Bundle?): Bundle {
        require(method == "todo_report")
        if (!enabled(ctx)) return Bundle().apply { putBoolean("created", false) }
        val args = requireNotNull(extras)
        val talker = requireNotNull(args.getString("talker"))
        if (talker.startsWith("gh_") || talker in setOf("filehelper", "weixin", "fmessage", "newsapp")) {
            return Bundle().apply { putBoolean("created", false) }
        }
        val messageId = args.getLong("messageId")
        if (messageId <= 0L) return Bundle().apply { putBoolean("created", false) }
        val title = args.getString("title")?.trim().orEmpty()
        if (title.length !in 2..80 || title.any(Char::isISOControl)) {
            return Bundle().apply { putBoolean("created", false) }
        }
        val detail = args.getString("detail")?.trim().orEmpty().take(300)
        val quote = args.getString("quote")?.trim().orEmpty().take(160)
        val messageTime = args.getLong("messageTime")
        val dueAt = if (args.containsKey("dueAt")) args.getLong("dueAt").takeIf { it > 0L } else null
        val dueHint = args.getString("dueHint")?.trim().orEmpty().take(40)
        val reminder = args.getInt("reminderMinutes", 15).coerceIn(0, 1440)
        val contactName = args.getString("contactName")?.trim().orEmpty().take(64)
        val speaker = args.getString("speaker")?.trim().orEmpty().take(64)
        val conversationKey = MemoryStorage.key(uid, account, talker)
        val draft = TodoDraft(
            title = title,
            detail = detail,
            quote = quote,
            messageId = messageId,
            messageTime = messageTime,
            dueAt = dueAt,
            dueHint = dueHint,
            reminderMinutes = reminder,
        )
        val created = record(ctx, conversationKey, talker, contactName, speaker, draft, source = "realtime")
        if (created != null) {
            TodoNotifier.notify(ctx, created)
        }
        return Bundle().apply {
            putBoolean("created", created != null)
            created?.let { putString("id", it.id) }
        }
    }

    private fun updateStatus(
        ctx: Context,
        id: String,
        status: TodoStatus,
        eventId: Long,
        nowMillis: Long,
    ): TodoItem? {
        val items = readAll(ctx).toMutableList()
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return null
        val updated = items[index].copy(
            status = status,
            calendarEventId = if (status == TodoStatus.SCHEDULED) eventId else items[index].calendarEventId,
            updatedAt = nowMillis,
        )
        items[index] = updated
        saveAll(ctx, items)
        return updated
    }

    private fun trimToLimit(items: MutableList<TodoItem>) {
        while (items.size > MAX_ITEMS) {
            val evictNonPending = items.withIndex()
                .filter { it.value.status != TodoStatus.PENDING }
                .minByOrNull { it.value.updatedAt }
            val evict = evictNonPending ?: items.withIndex().minByOrNull { it.value.updatedAt } ?: break
            items.removeAt(evict.index)
        }
    }

    private fun readAll(ctx: Context): List<TodoItem> {
        val raw = prefs(ctx).getString(KEY_ITEMS, null) ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { TodoItem.read(array.optJSONObject(it)) }
    }

    private fun saveAll(ctx: Context, items: List<TodoItem>) {
        val array = JSONArray(items.map { it.json() })
        check(prefs(ctx).edit().putString(KEY_ITEMS, array.toString()).commit())
    }
}
