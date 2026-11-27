package dev.jev.wechatmood.todo

import org.json.JSONObject

enum class TodoStatus {
    PENDING,
    SCHEDULED,
    DISMISSED,
}

data class TodoDraft(
    val title: String,
    val detail: String,
    val quote: String,
    val messageId: Long = 0,
    val messageTime: Long = 0,
    val dueAt: Long? = null,
    val dueHint: String = "",
    val reminderMinutes: Int = 15,
)

data class TodoItem(
    val id: String,
    val talker: String,
    val contactName: String,
    val speaker: String,
    val messageId: Long,
    val messageTime: Long,
    val title: String,
    val detail: String,
    val quote: String,
    val dueAt: Long,
    val dueInferred: Boolean,
    val dueHint: String,
    val reminderMinutes: Int = 15,
    val status: TodoStatus = TodoStatus.PENDING,
    val source: String = "realtime",
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val calendarEventId: Long = 0L,
) {
    fun json(): JSONObject = JSONObject()
        .put("id", id)
        .put("talker", talker)
        .put("contactName", contactName)
        .put("speaker", speaker)
        .put("messageId", messageId)
        .put("messageTime", messageTime)
        .put("title", title)
        .put("detail", detail)
        .put("quote", quote)
        .put("dueAt", dueAt)
        .put("dueInferred", dueInferred)
        .put("dueHint", dueHint)
        .put("reminderMinutes", reminderMinutes)
        .put("status", status.name)
        .put("source", source)
        .put("createdAt", createdAt)
        .put("updatedAt", updatedAt)
        .put("calendarEventId", calendarEventId)

    companion object {
        fun read(j: JSONObject?): TodoItem? {
            if (j == null) return null
            val id = j.optString("id").trim()
            val talker = j.optString("talker").trim()
            val title = j.optString("title").trim()
            val dueAt = j.optLong("dueAt")
            val status = TodoStatus.entries.firstOrNull { it.name == j.optString("status") } ?: TodoStatus.PENDING
            if (id.isEmpty() || talker.isEmpty() || title.isEmpty() || dueAt <= 0L) return null
            return TodoItem(
                id = id,
                talker = talker,
                contactName = j.optString("contactName").trim(),
                speaker = j.optString("speaker").trim().ifEmpty { "对方" },
                messageId = j.optLong("messageId"),
                messageTime = j.optLong("messageTime"),
                title = title,
                detail = j.optString("detail").trim(),
                quote = j.optString("quote").trim(),
                dueAt = dueAt,
                dueInferred = j.optBoolean("dueInferred", false),
                dueHint = j.optString("dueHint").trim(),
                reminderMinutes = j.optInt("reminderMinutes", 15).coerceIn(0, 1440),
                status = status,
                source = j.optString("source").trim().ifEmpty { "realtime" },
                createdAt = j.optLong("createdAt"),
                updatedAt = j.optLong("updatedAt"),
                calendarEventId = j.optLong("calendarEventId"),
            )
        }
    }
}
