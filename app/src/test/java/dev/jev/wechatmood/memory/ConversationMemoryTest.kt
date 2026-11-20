package dev.jev.wechatmood.memory

import dev.jev.wechatmood.analysis.JevProtocol
import dev.jev.wechatmood.analysis.LlmEmotionProtocol
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.reply.ReplyContactKey
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.ReplySettings
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ConversationMemoryTest {
    private val msg = MemoryMessage(12, 1000, "对方", "我现在住在杭州")
    private val fact = MemoryFact("居住地", "现居杭州", "现在住在杭州", "对方", msg.id, msg.time)
    private fun operation(source: MemoryMessage = msg, text: String = "现居杭州", op: String = "keep") =
        JSONObject().put("topic", "居住地").put("subject", "contact").put("text", text).put("id", source.id).put("quote", source.text).put("op", op)
    private fun response(vararg ops: JSONObject): String {
        val result = JSONObject().put("replies", JSONArray(listOf(listOf("好呀"))))
            .put("memory_changes", JSONArray(ops.toList()))
        return JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
            .put("message", JSONObject().put("content", result.toString())))).toString()
    }
    @Test fun normalReplyRecordsWithoutAnotherRequestAndRecallsOnLaterAnalysis() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(response(operation())))
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "test", "chat")
            val turn = MemoryTurn(emptyList(), listOf(msg))
            val ctx = ReplyContext("friend", listOf(ReplyMessage(msg.id, msg.speaker, msg.time, msg.text)))
            val reply = ReplyHttpClient(memory = turn).generate(config, ctx, "未发草稿", "", "")
            assertEquals("好呀", reply.text)
            assertEquals(1, server.requestCount)
            val sent = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages")
            val evidence = JSONObject(sent.getJSONObject(1).getString("content"))
            assertEquals(listOf(msg.id), evidence.getJSONArray("memory_source_ids").ids())
            val book = MemoryBook().apply { apply(turn.changes, turn.checked) }
            val restored = MemoryBook.read(book.json())
            assertEquals(msg.text, restored.facts.values.single().quote)
            val later = msg.copy(id = 13, time = 2000, text = "杭州有什么好玩的？")
            val next = MemoryTurn(MemoryTurn.relevant(restored.facts.values, listOf(later)), listOf(later))
            val payload = next.decorate(LlmEmotionProtocol.payload(AnalysisInput(later.text, "friend"), config))
            val state = JSONObject(payload.getJSONArray("messages").getJSONObject(1).getString("content"))
            assertEquals("现居杭州", state.getJSONArray("contact_memory").getJSONObject(0).getString("text"))
        }
    }

    @Test fun personalFactRequiresContactSelfReportAndWholeMessageContext() {
        for (source in listOf(msg.copy(speaker = "我", text = "我不吃辣"),
                msg.copy(text = "我妈不吃辣"), msg.copy(text = "如果我不吃辣会怎样？"),
                msg.copy(text = "今天我不吃辣"), msg.copy(text = "你不吃辣吧"),
                msg.copy(text = "我不是不吃辣"))) {
            val turn = MemoryTurn(emptyList(), listOf(source))
            turn.capture(response(operation(source, "对方不吃辣").put("quote", "不吃辣")))
            assertTrue(source.text, turn.changes.isEmpty())
        }
    }

    @Test fun agreementRequiresProposalAndLaterAcceptanceFromDifferentPeople() {
        val proposal = msg.copy(text = "周六三点在书店见？", speaker = "我")
        val confirmation = msg.copy(id = 13, time = 2000, text = "好，三点书店见")
        val op = operation(confirmation, "双方约好周六三点在书店见").put("subject", "shared").put("topic", "约定·书店")
        val turn = MemoryTurn(emptyList(), listOf(proposal, confirmation))
        turn.capture(response(op))
        assertTrue(turn.changes.isEmpty())
        op.put("proposal_id", proposal.id).put("proposal_quote", proposal.text)
        turn.capture(response(op))
        assertEquals(1, turn.changes.size)
        val stored = MemoryBook().apply { apply(turn.changes, turn.checked) }
        assertEquals(proposal, MemoryBook.read(stored.json()).facts.values.single().proposal)
        val sameSpeaker = MemoryTurn(emptyList(), listOf(proposal.copy(speaker = "对方"), confirmation))
        sameSpeaker.capture(response(op))
        assertTrue(sameSpeaker.changes.isEmpty())
        val refusal = confirmation.copy(text = "好，不过我来不了")
        val rejected = MemoryTurn(emptyList(), listOf(proposal, refusal))
        rejected.capture(response(op.put("quote", refusal.text)))
        assertTrue(rejected.changes.isEmpty())
    }

    @Test fun nativeClassifierCannotPromoteThirdPartyOrTemporaryDetail() {
        for (text in listOf("我妈不吃辣", "今天我不吃辣", "哈哈哈", "要不要明天见？")) {
            val source = msg.copy(text = text)
            val turn = MemoryTurn(emptyList(), listOf(source))
            turn.captureNative("""{"answers":{"memory_change":{"choice":"detail"}}}""", source.id)
            assertTrue(text, turn.changes.isEmpty())
        }
    }

    @Test fun sourceMustBeFromThisTurnAndQuoteMustBeLiteral() {
        val turn = MemoryTurn(emptyList(), listOf(msg))
        turn.capture(response(operation().put("id", 22), operation().put("quote", "草稿里的话")))
        assertTrue(turn.changes.isEmpty())
        assertTrue(turn.checked.isEmpty())
        turn.capture(response())
        assertEquals(listOf(msg.id), turn.checked)
    }

    @Test fun newerEvidenceUpdatesAndExplicitRetractionSurvivesReplay() {
        val changed = msg.copy(id = 13, time = 2000, text = "我已经搬到成都了")
        val book = MemoryBook()
        fun apply(source: MemoryMessage, op: String, text: String) {
            val turn = MemoryTurn(book.facts.values.toList(), listOf(source))
            turn.capture(response(operation(source, text, op)))
            book.apply(turn.changes, turn.checked)
        }
        apply(changed, "keep", "现居成都")
        apply(msg, "keep", "现居杭州")
        assertEquals("现居成都", book.facts.values.single().text)
        apply(changed.copy(id = 14, time = 3000, text = "我不在成都住了"), "forget", "")
        assertTrue(book.facts.isEmpty())
        book.seen.clear()
        apply(changed, "keep", "现居成都")
        assertTrue(book.facts.isEmpty())
    }

    @Test fun manualCorrectionAndForgettingWinOverInFlightModelResults() {
        val book = MemoryBook()
        book.facts[fact.key] = fact.copy(manual = true, text = "用户已纠正")
        book.apply(listOf(MemoryChange(fact.copy(time = 2000, messageId = 13), true)), emptyList())
        assertEquals("用户已纠正", book.facts[fact.key]?.text)
        book.forget(fact.key)
        val restored = MemoryBook.read(book.json())
        restored.apply(listOf(MemoryChange(fact.copy(topic = "现在住在哪儿"))), emptyList())
        assertTrue(restored.facts.isEmpty())
        assertFalse(book.json().contains(msg.text))
        assertFalse(book.json().contains("杭州"))
    }

    @Test fun genericNativeClassifierCanChangeAnExistingFactUsingActualWords() {
        val moved = msg.copy(id = 14, time = 2000, text = "这次彻底搬上海了")
        val input = AnalysisInput(moved.text, "friend", messageId = moved.id, createdAt = moved.time)
        val turn = MemoryTurn(listOf(fact), listOf(moved))
        val native = JevProtocol.payload(input, "model")
        assertTrue(turn.addNativeQuestion(native))
        assertTrue(native.getJSONObject("questions").getJSONObject("memory_change").getJSONObject("criteria").has("update_0"))
        turn.captureNative("""{"answers":{"memory_change":{"choice":"update_0"}}}""", moved.id)
        assertEquals(fact.topic, turn.changes.single().fact.topic)
        assertEquals(moved.text, turn.changes.single().fact.quote)
        assertFalse(turn.addNativeQuestion(JevProtocol.emotionPayload(input, "model")))
    }

    @Test fun fallbackDistinguishesSpeakersQuestionsAndHypotheses() {
        val turn = MemoryTurn(emptyList(), listOf(msg, msg.copy(id = 13, speaker = "我"),
            msg.copy(id = 14, text = "如果我住在杭州"), msg.copy(id = 15, text = "我住在杭州吗？")))
        turn.localFallback()
        assertEquals(listOf(msg.id), turn.checked)
        assertEquals("居住地", turn.changes.single().fact.topic)
    }

    @Test fun onlyMessagesInTheActualPayloadAreMarkedAsExamined() {
        val older = msg.copy(id = 1)
        val turn = MemoryTurn(emptyList(), listOf(older, msg))
        val config = ReplySettings.fromInput("https://example.com", "test", "model")
        val payload = LlmEmotionProtocol.payload(AnalysisInput(msg.text, "friend", messageId = msg.id), config)
        turn.decorate(payload)
        turn.capture(response())
        assertEquals(listOf(msg.id), turn.checked)
    }

    @Test fun specificDietaryChangeReplacesOnePreferenceAndPreservesOtherFacts() {
        val book = MemoryBook()
        fun learn(id: Long, text: String) {
            val turn = MemoryTurn(emptyList(), listOf(MemoryMessage(id, id * 1000, "对方", text)))
            turn.localFallback()
            book.apply(turn.changes, turn.checked)
        }
        learn(1, "我不吃香菜")
        learn(2, "我对花生过敏")
        learn(3, "我现在能吃香菜了")
        assertEquals(2, book.facts.size)
        assertEquals(setOf("我对花生过敏", "我现在能吃香菜了"), book.facts.values.map { it.quote }.toSet())
        val recalled = MemoryTurn.relevant(book.facts.values, listOf(msg.copy(time = 4000, text = "晚上吃什么")))
        assertEquals(2, recalled.size)
    }

    @Test fun forgettingAlsoRejectsAConcurrentUpdateFromBeforeUserAction() {
        val book = MemoryBook()
        book.facts[fact.key] = fact
        book.forget(fact.key, now = 3000)
        book.apply(listOf(MemoryChange(fact.copy(time = 2000, messageId = 13))), emptyList())
        assertTrue(book.facts.isEmpty())
        book.apply(listOf(MemoryChange(fact.copy(time = 4000, messageId = 14))), emptyList())
        assertEquals(14L, book.facts.values.single().messageId)
    }

    @Test fun noFutureFactsAndNoCrossAccountOrGroupOwner() {
        assertTrue(MemoryTurn.relevant(listOf(fact), listOf(msg.copy(time = 999))).isEmpty())
        assertTrue(MemoryTurn.relevant(listOf(fact), listOf(msg.copy(text = "收到"))).isEmpty())
        val a = "1".repeat(64)
        assertNotEquals(ReplyContactKey.of(a, "friend"), ReplyContactKey.of("2".repeat(64), "friend"))
        assertNull(ReplyContactKey.of(a, "group@chatroom"))
        assertNull(ReplyContactKey.of(null, "friend"))
    }
}
