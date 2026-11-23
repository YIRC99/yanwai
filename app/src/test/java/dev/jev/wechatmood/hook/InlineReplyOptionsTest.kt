package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test

class InlineReplyOptionsTest {
    @Test fun showsTwoDifferentCandidatesInsteadOfTwoStepsOfTheFirstReply() {
        val groups = listOf(listOf("好呀", "下午见"), listOf("好呀"), listOf("几点见？"), listOf("行"))
        assertEquals(listOf(InlineReplyOption(0, "好呀"), InlineReplyOption(2, "几点见？")), inlineReplyOptions(groups))
    }
    @Test fun oneOptionFitsAloneAndNoResultHasNoSelectableRow() {
        assertEquals(listOf(InlineReplyOption(1, "明天见")), inlineReplyOptions(listOf(emptyList(), listOf("明天见"))))
        assertTrue(inlineReplyOptions(emptyList()).isEmpty())
    }
}
