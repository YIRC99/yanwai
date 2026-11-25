package dev.jev.wechatmood.memory

import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.hook.VisibleConversationLearning
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplySettings
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ConversationBatchProtocolTest {
    private fun row(id: Int, own: Boolean, text: String, talker: String = "friend", server: Long = id.toLong()) =
        VisibleConversationLearning.Row(id, MessageMetadata(1, if (own) 1 else 0, text, talker, id.toLong(),
            1000L * id, serverId = server))

    private fun style(summary: String, vararg ids: Long) =
        JSONObject().put("summary", summary).put("ids", JSONArray(ids.toList()))

    private fun answer(own: JSONObject, peer: JSONObject, vararg changes: JSONObject): String {
        val result = JSONObject().put("my_style", own).put("their_style", peer)
            .put("memory_changes", JSONArray(changes.toList()))
        return JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
            .put("message", JSONObject().put("content", result.toString())))).toString()
    }

    @Test fun confirmedVisibleMessagesProduceOneBatchWithTwoSeparateVoicesAndSourceBackedFacts() = runBlocking {
        val rows = listOf(row(1, false, "以后叫我小林吧。"), row(2, true, "行呀"), row(3, true, "周五七点见？"),
            row(4, false, "好啊，七点见。"), row(5, true, "没发出去", server = 0), row(6, true, "隔壁聊天", "other"))
        val events = VisibleConversationLearning.encode("friend", "小林", rows, 1000, setOf(2, 3))
        val samples = events.objects().map { ContactSample.read(it, 1000)!! }
        assertEquals(listOf(2L, 3L), samples.map { it.sent.id })
        val batch = ConversationQueue().append(3L, samples).flush().batch()
        val messages = batch.messages()
        val agreement = JSONObject().put("op", "keep").put("subject", "shared").put("topic", "周五见面")
            .put("text", "双方约定周五见").put("proposal_id", 3).put("proposal_quote", "周五七点见？")
            .put("id", 4).put("quote", "好啊，七点见。")
        MockWebServer().use { server ->
            val body = answer(style("常用简短语气词", 2, 3), style("约定时会复述时间", 1, 4), agreement)
            server.enqueue(MockResponse().setBody(body))
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "test", "chat")
            val payload = ConversationBatchProtocol.request(config, messages, batch.authoredOwn, emptyList(), "", "")
            val insight = ReplyHttpClient().request(config, payload, { reply ->
                ConversationBatchProtocol.parse(reply, messages, batch.authoredOwn, emptyList())
            })
            assertEquals(1, server.requestCount)
            assertEquals(3L, insight.changes.single().fact.proposal?.id)
            assertEquals("常用简短语气词", insight.ownStyle)
            assertEquals("约定时会复述时间", insight.peerStyle)
            val wire = server.takeRequest().body.readUtf8()
            assertFalse(wire.contains("没发出去"))
            assertFalse(wire.contains("隔壁聊天"))
            assertTrue(ConversationBatchProtocol.parse(body, messages.map { it.copy(previousId = 0) },
                batch.authoredOwn, emptyList()).changes.isEmpty())
        }
    }

    @Test fun cannotCountGeneratedSuggestionsOrOtherSpeakerAsStyleEvidence() {
        val messages = listOf(MemoryMessage(1, 1, "我", "我的话"), MemoryMessage(2, 2, "我", "选中的候选"),
            MemoryMessage(3, 3, "对方", "好"), MemoryMessage(4, 4, "对方", "行"))
        val body = answer(style("误学候选", 1, 2), style("误学我的口吻", 1, 3))
        val result = ConversationBatchProtocol.parse(body, messages, setOf(1), emptyList())
        assertTrue(result.ownStyle.isEmpty())
        assertTrue(result.peerStyle.isEmpty())
    }

    @Test fun verifiedQuoteWinsOverContradictoryModelParaphrase() {
        val msg = MemoryMessage(7, 1000, "对方", "我对花生过敏")
        val op = JSONObject().put("op", "keep").put("subject", "contact").put("topic", "饮食")
            .put("text", "对方可以吃花生").put("quote", msg.text).put("id", msg.id)
        val result = ConversationBatchProtocol.parse(answer(style(""), style(""), op), listOf(msg), emptySet(), emptyList())
        assertEquals("对方说「我对花生过敏」", result.changes.single().fact.text)
        assertTrue(ConversationBatchProtocol.parse(answer(style(""), style(""), op),
            listOf(msg.copy(complete = false)), emptySet(), emptyList()).changes.isEmpty())
    }
}
