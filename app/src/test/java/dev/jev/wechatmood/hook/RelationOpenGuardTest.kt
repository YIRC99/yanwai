package dev.jev.wechatmood.hook

import dev.jev.wechatmood.reply.ReplyContactKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 只有能确认「这条档案属于别的账号」时才拦跳转。 */
class RelationOpenGuardTest {
    private val wxid = "wxid_abc123"
    private val scopeA = "a".repeat(64)
    private val scopeB = "b".repeat(64)
    private fun key(scope: String) = ReplyContactKey.of(scope, wxid)!!.value

    @Test fun `same account opens while another account is blocked`() {
        assertEquals(true, RelationOpenGuard.verdict(wxid, key(scopeA), setOf(scopeA)))
        assertEquals(false, RelationOpenGuard.verdict(wxid, key(scopeA), setOf(scopeB)))
    }

    @Test fun `two opened accounts are left unjudged`() {
        // 切过账号时旧库还开着，分不清当前是哪个：不能拦，否则正常跳转会被卡掉。
        assertNull(RelationOpenGuard.verdict(wxid, key(scopeA), setOf(scopeA, scopeB)))
        assertNull(RelationOpenGuard.verdict(wxid, key(scopeB), setOf(scopeA, scopeB)))
    }

    @Test fun `unknown state never blocks`() {
        assertNull(RelationOpenGuard.verdict(wxid, key(scopeA), emptySet()))
        assertNull(RelationOpenGuard.verdict(wxid, null, setOf(scopeA)))
        assertNull(RelationOpenGuard.verdict(null, key(scopeA), setOf(scopeA)))
        assertNull(RelationOpenGuard.verdict(wxid, "not-a-contact-key", setOf(scopeA)))
    }

    @Test fun `group talker has no contact key and stays unjudged`() {
        val room = "123@chatroom"
        assertNull(ReplyContactKey.of(scopeA, room))
        assertNull(RelationOpenGuard.verdict(room, "c".repeat(64), setOf(scopeA)))
    }
}
