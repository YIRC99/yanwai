package dev.jev.wechatmood.reply

import org.junit.Assert.*
import org.junit.Test

class ReplyCompositionTest {
    private val context = ReplyContext("alice", listOf(ReplyMessage(1, "对方", 1, "明天见")))
    private val suggestion = ReplySuggestion(listOf("好呀", "明天见"), "回应约定")
    private val split = ReplySuggestion.fromBubbles(listOf(listOf("好呀", "明天见"), listOf("行")), "")

    private fun afterFill() = ReplyComposition().apply {
        accept(context, split, "", null, ReplyRelationship.UNSPECIFIED)
        markFilled(context.latestLoadedId)
    }

    @Test fun `only a confirmed send advances a split reply when reopened`() {
        val local = afterFill()
        val outgoing = ReplyMessage(2, "我", 2, "好呀", ownPlainText = true)
        val sent = ReplyContext("alice", context.messages + outgoing)
        val restored = ReplyComposition(local.result)
        restored.resumeBubbles(sent, "好呀")
        assertEquals("好呀", restored.selectedText)
        restored.resumeBubbles(context, "")
        assertEquals("好呀", restored.selectedText)
        restored.resumeBubbles(sent, "")
        assertEquals("明天见", restored.selectedText)
        assertEquals(2L, restored.fillBoundary)
        restored.markFilled(2)
        restored.resumeBubbles(ReplyContext("alice", sent.messages + outgoing.copy(id = 3, text = "明天见")), "")
        assertNull(restored.selectedText)
        restored.select(1)
        assertEquals("行", restored.selectedText)
    }

    @Test fun `new incoming messages and other chat or account never advance a sequence`() {
        val local = afterFill()
        val outgoing = ReplyMessage(2, "我", 2, "好呀", ownPlainText = true)
        val incoming = ReplyMessage(3, "对方", 3, "那晚上呢")
        local.resumeBubbles(ReplyContext("bob", listOf(outgoing)), "")
        local.resumeBubbles(ReplyContext("alice", listOf(outgoing, incoming)), "")
        local.resumeBubbles(ReplyContext("alice", listOf(incoming.copy(id = 2), outgoing.copy(id = 3))), "")
        assertEquals(1L, local.fillBoundary)
        assertEquals("好呀", local.selectedText)
        val history = ReplyHistory()
        history.remember(local.result!!, "accountA")
        assertNull(history.recall("alice", accountScope = "accountB"))
    }

    @Test fun `edited outgoing text lets the user pick the next bubble explicitly`() {
        val local = afterFill()
        local.resumeBubbles(ReplyContext("alice", listOf(ReplyMessage(2, "我", 2, "好诶", ownPlainText = true))), "")
        assertNull(local.selectedText)
        local.select(0, 1)
        assertEquals("明天见", local.selectedText)
    }

    @Test fun `old reply is not a source of contact identity`() {
        val old = RememberedReply(context, suggestion, relationship = ReplyRelationship.FRIEND)
        val reopened = ReplyComposition(old)
        assertEquals(ReplyRelationship.UNSPECIFIED, reopened.relationship)
        assertFalse(reopened.canUse)
        assertEquals(ReplyRelationship.FRIEND, reopened.result!!.relationship)
    }

    @Test fun `opening and selecting a role leave the composer waiting for explicit generation`() {
        val composer = ReplyComposition()
        assertEquals(ReplyRelationship.UNSPECIFIED, composer.relationship)
        assertNull(composer.result)
        composer.relationship = ReplyRelationship.CRUSH
        assertNull(composer.result)
        assertNull(composer.selectedText)
        assertFalse(composer.canUse)
    }

    @Test fun `role changes cannot reuse or relabel the previous result`() {
        val composer = ReplyComposition()
        composer.relationship = ReplyRelationship.FRIEND
        assertTrue(composer.accept(context, suggestion, "自然一点", null, ReplyRelationship.FRIEND))
        composer.relationship = ReplyRelationship.ELDER
        assertFalse(composer.canUse)
        assertEquals("", composer.previousText)
        assertEquals(ReplyRelationship.FRIEND, composer.result!!.relationship)
        assertFalse(composer.accept(context, suggestion, "迟到结果", null, ReplyRelationship.FRIEND))
        composer.relationship = ReplyRelationship.FRIEND
        assertTrue(composer.canUse)
        assertEquals(suggestion.text, composer.previousText)
        assertEquals("自然一点", composer.result!!.direction)
    }

    @Test fun `copy reads only selected part and reopening preserves manual selection`() {
        val composer = ReplyComposition()
        composer.accept(context, suggestion, "", null, ReplyRelationship.UNSPECIFIED)
        assertEquals("好呀", composer.selectedText)
        assertEquals("好呀", composer.selectedText)
        assertEquals(0, composer.selectedPart)
        composer.select(1)
        val reopened = ReplyComposition(composer.result)
        assertEquals("明天见", reopened.selectedText)
        assertEquals(1, reopened.selectedPart)
        assertEquals("明天见", reopened.selectedText)
        reopened.select(0)
        assertEquals("好呀", reopened.selectedText)
        assertThrows(IllegalArgumentException::class.java) { reopened.select(2) }
    }

    @Test fun `new successful generation resets selection and failures preserve old evidence`() {
        val composer = ReplyComposition()
        composer.accept(context, suggestion, "旧要求", 1, ReplyRelationship.UNSPECIFIED)
        composer.select(1)
        val history = ReplyHistory()
        history.remember(composer.result!!)
        assertNull(history.recall("bob"))
        assertEquals(1, history.recall("alice")!!.selectedPart)
        // A cancelled/failed request does not call accept; editing settings does not change old evidence.
        composer.relationship = ReplyRelationship.PARTNER
        assertEquals("旧要求", composer.result!!.direction)
        val newer = context.copy(messages = listOf(ReplyMessage(2, "对方", 2, "几点？")))
        composer.accept(newer, ReplySuggestion(listOf("下午吧", "你方便吗"), "确认时间"), "新要求", 2,
            ReplyRelationship.PARTNER)
        assertEquals(0, composer.selectedPart)
        assertEquals(newer, composer.result!!.context)
        assertEquals("新要求", composer.result!!.direction)
        assertEquals(ReplyRelationship.PARTNER, composer.result!!.relationship)
    }

    @Test fun `changing history count does not relabel or reuse the old suggestion`() {
        val composer = ReplyComposition()
        composer.accept(context, suggestion, "", null, ReplyRelationship.UNSPECIFIED)
        composer.historyLimit = 30
        assertFalse(composer.canUse)
        assertEquals(ReplyHistoryLimit.DEFAULT, composer.result!!.context.requestedMessages)
        assertFalse(composer.accept(context, suggestion, "", null, ReplyRelationship.UNSPECIFIED))
        assertTrue(composer.accept(context.copy(requestedMessages = 30), suggestion, "", null, ReplyRelationship.UNSPECIFIED))
        assertTrue(composer.canUse)
        // A result is evidence of an older request, not the account's current preference.
        assertEquals(ReplyHistoryLimit.DEFAULT, ReplyComposition(composer.result).historyLimit)
    }
}
