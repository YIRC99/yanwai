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
        assertEquals(listOf(1L, 2L, 3L, 4L), samples.map { it.sent.id })
        val batch = ConversationQueue().append(4L, samples).flush().batch()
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

    @Test fun visibleOldIncomingTextUsesObservationTimeWithoutRewritingMessageTime() {
        val events = VisibleConversationLearning.encode("friend", "小林",
            listOf(row(1, false, "以前发的，现在才看到")), 50_000, emptySet(), observedAt = 60_000)
        val message = events.getJSONObject(0)
        assertEquals(1000L, message.getLong("time"))
        assertEquals(60_000L, message.getLong("observedAt"))
        assertEquals("对方", message.getString("speaker"))
        assertEquals("text", message.getString("kind"))
        assertFalse(message.getBoolean("authored"))
        assertEquals(0, VisibleConversationLearning.encode("friend", "小林",
            listOf(row(1, false, "开启前已离开屏幕")), 50_000, emptySet(), observedAt = 49_999).length())
    }

    @Test fun imagesRequireRealBoundedPixelsAndVideoNeverBecomesAnImage() {
        val image = "data:image/jpeg;base64,/9j/AA=="
        val rows = listOf(
            row(1, false, "" ).let { it.copy(message = it.message.copy(type = 3), image = image) },
            row(2, true, "").let { it.copy(message = it.message.copy(type = 3), image = image) },
            row(3, false, "").let { it.copy(message = it.message.copy(type = 3)) },
            row(4, false, "").let { it.copy(message = it.message.copy(type = 43), image = image) },
            row(5, false, "").let { it.copy(message = it.message.copy(type = 3), image = "x".repeat(200_001)) })
        val events = VisibleConversationLearning.encode("friend", "小林", rows, 1000, setOf(2), observedAt = 60_000)
        assertEquals(listOf(1L, 2L), events.objects().map { it.getLong("id") })
        assertTrue(events.objects().all { it.getString("image") == image && it.getString("kind") == "image" })
        assertTrue(events.objects().all { !it.getBoolean("authored") })
    }

    @Test fun groupMembersKeepSeparateNamesAndCannotPretendToBeTheOwner() {
        val room = "room@chatroom"
        val rows = listOf(row(1, false, "wxid_a:\n来了", room).copy(speakerLabel = "小林"),
            row(2, false, "wxid_b:\n好", room).copy(speakerLabel = "我"), row(3, true, "收到", room),
            row(5, false, "没有相邻气泡", room))
        val events = VisibleConversationLearning.encode(room, "朋友群", rows, 1000, setOf(1, 2, 3), observedAt = 60_000)
        assertEquals(listOf("群成员 · 小林", "群成员 · 我", "我", "群成员 · 未知"),
            events.objects().map { it.getString("speaker") })
        assertEquals("来了", events.getJSONObject(0).getString("text"))
        assertEquals(listOf(false, false, true, false), events.objects().map { it.getBoolean("authored") })
        assertEquals(listOf(0L, 1L, 2L, 0L), events.objects().map { it.getLong("previousId") })
    }

    @Test fun ipcChunksStayWithinTheCharacterAndRowBudgetsWithoutDroppingImages() {
        val image = "data:image/jpeg;base64," + "AAAA".repeat(45_000)
        val rows = (1..4).map { id -> row(id, false, "").let {
            it.copy(message = it.message.copy(type = 3), image = image)
        } }
        val encoded = VisibleConversationLearning.encode("friend", "小林", rows, 1000, emptySet(), observedAt = 60_000)
        val chunks = VisibleConversationLearning.chunks(encoded)
        assertEquals(4, chunks.size)
        assertTrue(chunks.all { it.toString().length <= 250_000 && it.length() <= 100 })
        assertEquals(listOf(1L, 2L, 3L, 4L), chunks.flatMap { it.objects() }.map { it.getLong("id") })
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

    @Test fun oneMessageCanSupplyTwoProfileFactsEvenIfTheModelOnlyReturnsStyleOrOneFact() {
        val msg = MemoryMessage(7, 1000, "对方", "最近想找份工作，还没有搬家。")
        val job = JSONObject().put("op", "keep").put("subject", "contact").put("topic", "工作计划")
            .put("text", "已经入职").put("quote", "最近想找份工作").put("id", msg.id)
        val combined = JSONObject(job.toString()).put("quote", msg.text)
        for (body in listOf(answer(style(""), style("")), answer(style(""), style(""), job), answer(style(""), style(""), combined))) {
            val result = ConversationBatchProtocol.parse(body, listOf(msg), emptySet(), emptyList())
            val book = MemoryBook().apply { apply(result.changes, listOf(msg.id)) }
            assertEquals(setOf("求职状态", "搬家进度"), book.facts.values.map { it.topic }.toSet())
            assertEquals(setOf("最近想找份工作", "还没有搬家"), book.facts.values.map { it.quote }.toSet())
            assertTrue(result.peerStyle.isEmpty())
            assertEquals("求职状态", MemoryTurn.relevant(book.facts.values, "面试顺利吗", 1100).single().topic)
        }
    }

    @Test fun modelCanGroundOtherProfileTopicsInAVerifiedQuestionAndAnswer() {
        val question = MemoryMessage(7, 1000, "我", "你报上名了吗？")
        val reply = MemoryMessage(8, 1001, "对方", "还没呢", previousId = 7)
        val op = JSONObject().put("op", "keep").put("subject", "contact").put("topic", "报名进度")
            .put("text", "已经报名").put("quote", reply.text).put("id", reply.id).put("question_id", 7)
        fun parse(q: MemoryMessage, r: MemoryMessage) = ConversationBatchProtocol.parse(answer(style(""), style(""), op),
            listOf(q, r), emptySet(), emptyList()).changes
        val fact = parse(question, reply).single().fact
        assertEquals("报名进度", fact.topic)
        assertEquals("我问「你报上名了吗？」，对方答「还没呢」", fact.text)
        assertEquals(question, MemoryFact.read(fact.json()).question)
        assertTrue(parse(question, reply.copy(previousId = 0)).isEmpty())
        assertTrue(parse(question.copy(text = "你朋友报上名了吗？"), reply).isEmpty())
        assertTrue(parse(question.copy(text = "你收到消息了吗？明天去不去？"), reply).isEmpty())
    }

    @Test fun factsSurviveAProfileSummaryMisfiledAsStyle() {
        val msg = MemoryMessage(7, 1000, "对方", "我想找工作")
        val next = MemoryMessage(8, 1001, "对方", "还没有搬家")
        val body = answer(style(""), style("对方想找工作，还没有搬家。", 7, 8))
        val result = ConversationBatchProtocol.parse(body, listOf(msg, next), emptySet(), emptyList())
        assertTrue(result.peerStyle.isEmpty())
        assertEquals(2, result.changes.size)
    }

    @Test fun modelRecognizesAnOpenEndedGoalAndChecksWhosePlansWereAskedAbout() {
        val question = MemoryMessage(7, 1000, "我", "你接下来有什么打算？")
        val reply = MemoryMessage(8, 1001, "对方", "想申请在职研究生", previousId = 7)
        val op = JSONObject().put("op", "keep").put("subject", "contact").put("topic", "进修计划")
            .put("text", "考虑继续读书").put("quote", reply.text).put("id", 8)
        fun parse(q: MemoryMessage) = ConversationBatchProtocol.parse(answer(style(""), style(""), op),
            listOf(q, reply), emptySet(), emptyList()).changes
        assertEquals(reply.text, parse(question).single().fact.quote)
        assertTrue(parse(question.copy(text = "你室友接下来有什么打算？")).isEmpty())
        val aboutSomeoneElse = reply.copy(text = "小陈今年毕业了，想申请在职研究生")
        assertTrue(ConversationBatchProtocol.parse(answer(style(""), style(""), op),
            listOf(aboutSomeoneElse), emptySet(), emptyList()).changes.isEmpty())
    }

    @Test fun adjacentShortAnswerGroundsMovingStatusAndLaterProgressReplacesIt() {
        val question = MemoryMessage(7, 1000, "我", "你搬家了吗？")
        val reply = MemoryMessage(8, 1001, "对方", "还没呢", previousId = 7)
        fun learn(vararg messages: MemoryMessage) = ConversationBatchProtocol.parse(answer(style(""), style("")),
            messages.toList(), emptySet(), emptyList()).changes
        val pending = learn(question, reply).single()
        assertTrue(pending.fact.text.contains("还没"))
        assertTrue(pending.fact.text.contains("搬家"))
        assertEquals(reply.text, pending.fact.quote)
        assertNull(pending.fact.proposal)
        assertTrue(learn(question, reply.copy(previousId = 0)).isEmpty())
        assertTrue(learn(question.copy(text = "你室友搬家了吗？"), reply).isEmpty())
        assertTrue(learn(question.copy(complete = false), reply).isEmpty())
        val moved = reply.copy(id = 9, time = 1002, text = "已经搬完家了")
        val book = MemoryBook()
        book.apply(listOf(pending), listOf(reply.id))
        book.apply(learn(moved), listOf(moved.id))
        assertEquals(moved.text, book.facts.values.single().quote)
    }

    @Test fun profileFallbackIgnoresUnclearSubjectsQuestionsAndHypotheses() {
        val lines = listOf("你想找工作吗？", "她还没有搬家", "我朋友说，想找工作", "如果找到房子，还没搬家也能去", "要是我毕业了，想找工作",
            "我想问问，想找工作吗", "我同学毕业了，还没搬家", "你呢，想找工作？")
        for (line in lines) {
            val msg = MemoryMessage(7, 1000, "对方", line)
            assertTrue(line, ConversationBatchProtocol.parse(answer(style(""), style("")), listOf(msg), emptySet(), emptyList()).changes.isEmpty())
        }
    }
}
