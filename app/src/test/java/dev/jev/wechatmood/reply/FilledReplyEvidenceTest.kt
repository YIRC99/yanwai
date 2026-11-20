package dev.jev.wechatmood.reply

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class FilledReplyEvidenceTest {
    private fun word(id: Long, time: Long, text: String = "嗯") =
        ReplyMessage(id, "我", time, text, ownPlainText = true)

    @Test fun onlyOneSubsequentOutgoingMessageInTheSameChatMatchesAFilledBubble() {
        val records = FilledReplyEvidence.append("", "chat-one", "嗯", 2000)
        val page = ReplyContext("chat-one", listOf(word(1, 1000), ReplyMessage(2, "对方", 2001, "嗯"),
            word(3, 2100), word(4, 2200)))
        assertEquals(setOf(3L), FilledReplyEvidence.match(records, page))
        assertEquals(emptySet<Long>(), FilledReplyEvidence.match(records, page.copy(talker = "chat-two")))
        assertFalse(records.contains("chat-one") || records.contains("嗯"))
    }

    @Test fun changedDraftAndMuchLaterCoincidenceRemainEligibleStyleEvidence() {
        val records = FilledReplyEvidence.append("", "chat-one", "嗯", 2000)
        val page = ReplyContext("chat-one", listOf(word(1, 2200, "嗯嗯"), word(2, 2_000_000)))
        assertEquals(emptySet<Long>(), FilledReplyEvidence.match(records, page))
    }
}
