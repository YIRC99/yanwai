package dev.jev.wechatmood.preview

import org.junit.Assert.*
import org.junit.Test
import dev.jev.wechatmood.reply.ReplySuggestion

class NoticeDraftsTest {
    private val now = 1_800_000_000_000L
    @Test fun visibleIncomingMessageStartsWithoutNotificationAndTicksDoNotRestartIt() {
        val drafts = NoticeDrafts()
        val message = Notice("小李", "在吗", now)
        assertTrue(drafts.begin("selected", message, now, 42L))
        assertFalse(drafts.begin("selected", message, now + 1000, 42L))
        // The same notification can be posted later than the message's WeChat timestamp.
        assertFalse(drafts.begin("selected", message.copy(time = now + 18_000), now + 18_000))
        drafts.finish("selected", message, ReplySuggestion("在", ""))
        assertEquals("在", drafts.match("selected", message.digest, now, now, 42L)?.reply?.text)
        assertNull(drafts.match("selected", message.digest, now, now, 43L))
        assertTrue(drafts.begin("selected", message.copy(time = now + 20_000), now + 20_000, 43L))
    }
    @Test fun notificationAlreadyInFlightIsReusedWhenOpeningTheChat() {
        val drafts = NoticeDrafts()
        val notification = Notice("小李", "几点？", now + 12_000)
        assertTrue(drafts.begin("selected", notification, now + 12_000))
        assertFalse(drafts.begin("selected", notification.copy(time = now), now + 13_000, 42L))
        drafts.finish("selected", notification, ReplySuggestion("两点", ""))
        assertEquals("两点", drafts.match("selected", notification.digest, now, now + 14_000, 42L)?.reply?.text)
    }
    @Test fun replacementIgnoresLateCompletionAndOnlyMatchesLatestIncomingText() {
        val drafts = NoticeDrafts()
        val first = Notice("小李", "明天见", now)
        val second = Notice("小李", "下午两点？", now + 1000)
        assertTrue(drafts.begin("a", first, now))
        assertFalse(drafts.begin("a", first.copy(time = now + 200), now + 200))
        assertTrue(drafts.begin("a", second, now + 1000))
        drafts.finish("a", first, ReplySuggestion("旧回复", ""))
        assertNull(drafts.match("a", first.digest, now, now))
        assertNull(drafts.match("b", second.digest, now, now))
        assertNull(drafts.match("a", second.digest, now, now)?.reply)
        val replies = ReplySuggestion.fromBubbles(listOf(listOf("可以", "到时见"), listOf("下午见")), "")
        drafts.finish("a", second, replies)
        assertEquals(replies, drafts.match("a", second.digest, now, now)?.reply)
        assertNull(drafts.match("a", second.digest, now - 100_000L, now))
        assertNull(drafts.match("a", second.digest, now, now + NoticeDrafts.TTL + 1001))
        drafts.remove("a")
        drafts.finish("a", second, ReplySuggestion("迟到", ""))
        assertNull(drafts.match("a", second.digest, now, now))
    }
    @Test fun handlesCountsAndSkipsHiddenOrMediaOnlyNotifications() {
        assertEquals("几点？", Notice.parse("小李", "[2条]几点？", now)?.text)
        assertEquals("几点？", Notice.parse("小李", "[2条新消息] 几点？", now)?.text)
        assertNull(Notice.parse("微信", "几点？", now))
        assertNull(Notice.parse("小李", "你收到了一条新消息", now))
        assertNull(Notice.parse("小李", "[图片]", now))
        assertEquals("下午见？", Notice.parse("小李", "[2条]小李: 下午见？", now)?.text)
    }
    @Test fun onlyOneExactSelectedContactCanTriggerDrafting() {
        assertNull(Notice.recipient(emptyMap(), "小李"))
        val selected = mapOf("key_a" to "小李")
        assertNull(Notice.recipient(selected, "小李同学"))
        assertEquals("key_a", Notice.recipient(selected, "小李"))
        assertNull(Notice.recipient(selected + ("key_b" to "小李"), "小李"))
    }
    @Test fun tappingAReplyHidesOnlyItsOwnNotificationAndKeepsOtherChoicesForManualOpen() {
        val drafts = NoticeDrafts()
        val first = Notice("小李", "在吗", now)
        val second = Notice("小李", "在吗", now + 15_000)
        val reply = ReplySuggestion("在", "")
        for (notice in listOf(first, second)) {
            drafts.begin("a", notice, notice.time)
            drafts.finish("a", notice, reply)
        }
        drafts.markUsed("a", first.digest, first.time)
        assertFalse(drafts.match("a", second.digest, second.time, second.time)!!.used)
        drafts.markUsed("a", second.digest, second.time)
        val adopted = drafts.match("a", second.digest, second.time, second.time)!!
        assertTrue(adopted.used)
        assertEquals(reply, adopted.reply)
    }
    @Test fun failureAndRemovalAllowManualFallbackAndExpiredDraftsAreIgnored() {
        val drafts = NoticeDrafts()
        val notice = Notice("小李", "吃饭吗", now)
        assertFalse(drafts.begin("a", notice, now + NoticeDrafts.TTL + 1))
        assertTrue(drafts.begin("a", notice, now))
        drafts.finish("a", notice, null)
        assertNull(drafts.match("a", notice.digest, now, now))
        drafts.clear()
        drafts.finish("a", notice, ReplySuggestion("可以", ""))
        assertNull(drafts.match("a", notice.digest, now, now))
    }
}
