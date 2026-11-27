package dev.jev.wechatmood.todo

import android.provider.CalendarContract
import dev.jev.wechatmood.analysis.IntentProtocol
import dev.jev.wechatmood.analysis.LlmEmotionProtocol
import dev.jev.wechatmood.memory.ConversationBatchProtocol
import dev.jev.wechatmood.memory.MemoryMessage
import dev.jev.wechatmood.reply.ReplySettings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class TodoReminderTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun millis(year: Int, month: Int, day: Int, hour: Int, minute: Int) =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

    private fun chatResponse(payload: JSONObject): String = JSONObject()
        .put("choices", JSONArray().put(
            JSONObject().put("finish_reason", "stop")
                .put("message", JSONObject().put("content", payload.toString()))
        )).toString()

    @Test fun resolveDueAtParsesExplicitFormatsAndFallsBackToTwoHoursOrMorning() {
        val morningNow = millis(2026, 11, 27, 10, 12)
        val (offsetDue, offsetInferred) = TodoTimePlanner.resolveDueAt("2026-11-27T18:30:00+08:00", morningNow, zone)
        assertTrue(offsetInferred)
        assertEquals(millis(2026, 11, 27, 18, 30), offsetDue)

        val (localDue, localInferred) = TodoTimePlanner.resolveDueAt("2026-11-28 14:00:00", morningNow, zone)
        assertTrue(localInferred)
        assertEquals(millis(2026, 11, 28, 14, 0), localDue)

        val (dateDue, dateInferred) = TodoTimePlanner.resolveDueAt("2026-11-29", morningNow, zone)
        assertTrue(dateInferred)
        assertEquals(millis(2026, 11, 29, 9, 0), dateDue)

        // 10:12 + 2h = 12:12 -> rounded up to 12:15
        val (fallbackDue, fallbackInferred) = TodoTimePlanner.resolveDueAt("", morningNow, zone)
        assertFalse(fallbackInferred)
        assertEquals(millis(2026, 11, 27, 12, 15), fallbackDue)

        // 21:30 + 2h = 23:30 -> deferred to next morning 09:00
        val lateNight = millis(2026, 11, 27, 21, 30)
        val (nextMorning, _) = TodoTimePlanner.resolveDueAt(null, lateNight, zone)
        assertEquals(millis(2026, 11, 28, 9, 0), nextMorning)

        // 02:10 + 2h = 04:10 -> deferred to same day 09:00
        val earlyMorning = millis(2026, 11, 27, 2, 10)
        val (sameMorning, _) = TodoTimePlanner.resolveDueAt("invalid-date", earlyMorning, zone)
        assertEquals(millis(2026, 11, 27, 9, 0), sameMorning)
    }

    @Test fun parseDraftValidatesFieldsClampsReminderAndRejectsSensitiveContent() {
        val now = millis(2026, 11, 27, 10, 0)
        val valid = TodoTimePlanner.parseDraft(
            JSONObject()
                .put("title", "帮大胡找项目资料")
                .put("detail", "把去年的方案发给她")
                .put("due_at", "2026-11-27T16:00:00+08:00")
                .put("due_hint", "今天下午")
                .put("reminder_minutes", 5000),
            defaultMessageId = 42L,
            defaultMessageTime = now,
            defaultQuote = "你帮我找一下去年的资料",
            nowMillis = now,
            zone = zone,
        )!!
        assertEquals("帮大胡找项目资料", valid.title)
        assertEquals(42L, valid.messageId)
        assertEquals(millis(2026, 11, 27, 16, 0), valid.dueAt)
        assertEquals(1440, valid.reminderMinutes)
        assertEquals("你帮我找一下去年的资料", valid.quote)

        assertNull(TodoTimePlanner.parseDraft(JSONObject().put("title", "啊")))
        assertNull(TodoTimePlanner.parseDraft(JSONObject().put("title", "发送验证码给对方")))
        assertNull(TodoTimePlanner.parseDraft(JSONObject().put("title", "联系朋友").put("detail", "手机号 13812345678")))
    }

    @Test fun todoItemRoundTripsThroughJson() {
        val item = TodoItem(
            id = "abc123",
            talker = "wxid_dahu",
            contactName = "大胡",
            speaker = "对方",
            messageId = 99L,
            messageTime = 1700000000000L,
            title = "帮大胡找一下资料",
            detail = "整理好发给她",
            quote = "你帮我找一下那个资料",
            dueAt = 1700007200000L,
            dueInferred = false,
            dueHint = "今天",
            reminderMinutes = 30,
            status = TodoStatus.SCHEDULED,
            source = "memory",
            createdAt = 1700000001000L,
            updatedAt = 1700000005000L,
            calendarEventId = 777L,
        )
        val restored = TodoItem.read(JSONObject(item.json().toString()))
        assertEquals(item, restored)
        assertNull(TodoItem.read(JSONObject().put("id", "x")))
    }

    @Test fun selectCalendarFiltersReadOnlyAndPrefersPrimaryThenLocalVisible() {
        val readOnly = CalendarCandidate(1, "订阅日历", "com.example", CalendarContract.Calendars.CAL_ACCESS_READ, true, true)
        val hiddenLocal = CalendarCandidate(2, "隐藏本地", CalendarContract.ACCOUNT_TYPE_LOCAL, CalendarContract.Calendars.CAL_ACCESS_OWNER, false, false)
        val visibleSynced = CalendarCandidate(3, "同步日历", "com.google", CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR, false, true)
        val visibleLocal = CalendarCandidate(4, "本地日历", CalendarContract.ACCOUNT_TYPE_LOCAL, CalendarContract.Calendars.CAL_ACCESS_OWNER, false, true)
        val primaryVisible = CalendarCandidate(5, "主日历", "com.xiaomi", CalendarContract.Calendars.CAL_ACCESS_OWNER, true, true)

        assertNull(CalendarScheduler.selectCalendar(listOf(readOnly)))
        assertEquals(5L, CalendarScheduler.selectCalendar(listOf(readOnly, visibleLocal, primaryVisible))?.id)
        assertEquals(4L, CalendarScheduler.selectCalendar(listOf(readOnly, hiddenLocal, visibleSynced, visibleLocal))?.id)
        assertEquals(3L, CalendarScheduler.selectCalendar(listOf(readOnly, hiddenLocal, visibleSynced))?.id)
        assertEquals(2L, CalendarScheduler.selectCalendar(listOf(readOnly, hiddenLocal))?.id)
    }

    @Test fun realtimeIntentAndLlmEmotionProtocolsParseOptionalTodoWithoutBreakingLegacyJson() {
        val intentWithoutTodo = IntentProtocol.parse(chatResponse(
            JSONObject().put("intent", "打招呼").put("concern", "无法判断").put("tone", "平和")
        ))
        assertNull(intentWithoutTodo.todo)

        val intentWithTodo = IntentProtocol.parse(chatResponse(
            JSONObject().put("intent", "请你帮忙找资料").put("concern", "想尽快拿到材料").put("tone", "请求协助")
                .put("todo", JSONObject().put("title", "找一下大胡要的资料").put("detail", "找到后发给她").put("due_hint", "尽快"))
        ))
        assertEquals("找一下大胡要的资料", intentWithTodo.todo?.title)

        val llmWithTodo = LlmEmotionProtocol.parse(chatResponse(
            JSONObject().put("emotion", "平静").put("intent", "委托找资料").put("concern", "需要参考材料").put("tone", "礼貌请求")
                .put("todo", JSONObject().put("title", "给大胡发资料").put("due_hint", "明晚前"))
        ))
        assertEquals("给大胡发资料", llmWithTodo.todo?.title)
    }

    @Test fun memoryBatchProtocolExtractsTodosForPeerMessagesAndRejectsOwnOrStolenQuotes() {
        val config = ReplySettings.fromInput("https://example.org/v1", "key", "deepseek-chat")
        val peerMsg = MemoryMessage(10L, 1700000000000L, "对方", "你明天帮我找一下上次那个资料呗")
        val ownMsg = MemoryMessage(11L, 1700000005000L, "我", "好，我记得明天给你发")
        val payload = ConversationBatchProtocol.request(config, listOf(peerMsg, ownMsg), setOf(11L), emptyList(), "")
        val userContent = JSONObject(payload.getJSONArray("messages").getJSONObject(1).getString("content"))
        assertTrue(userContent.getString("current_time").isNotBlank())

        val body = chatResponse(
            JSONObject()
                .put("my_style", JSONObject().put("summary", "").put("ids", JSONArray()))
                .put("memory_changes", JSONArray())
                .put("todos", JSONArray()
                    .put(JSONObject().put("id", 10L).put("title", "帮对方找资料").put("detail", "把上次的资料发给对方").put("quote", "帮我找一下上次那个资料"))
                    .put(JSONObject().put("id", 11L).put("title", "不该提取自己的消息"))
                    .put(JSONObject().put("id", 10L).put("title", "重复消息去重"))
                    .put(JSONObject().put("id", 10L).put("title", "盗用他人原话").put("quote", ownMsg.text)))
        )
        val parsed = ConversationBatchProtocol.parse(body, listOf(peerMsg, ownMsg), setOf(11L), emptyList())
        assertEquals(1, parsed.todos.size)
        assertEquals("帮对方找资料", parsed.todos.single().title)
        assertEquals(10L, parsed.todos.single().messageId)
    }
}
