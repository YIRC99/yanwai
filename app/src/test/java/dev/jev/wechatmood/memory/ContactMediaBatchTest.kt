package dev.jev.wechatmood.memory

import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyRequestFailure
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ContactMediaBatchTest {
    @Test fun textOnlyModelSkipsPicturesWithoutReadingFilesAndConsumesThem() {
        val image = row(picture(1, "对方"))
        val text = row(message(2, "我", "我看到了")).copy(sent = message(2, "我", "我看到了").copy(previousId = 1))
        val queue = ConversationQueue().append(2, listOf(image, text)).flush()
        val request = ContactModelRequest.prepare(config, queue.batch(), emptyList(), "", "", includeImages = false) {
            fail("A text-only model must not read image bytes")
            null
        }
        assertEquals(listOf(2L), request.messages.map { it.id })
        assertEquals(0L, request.messages.single().previousId)
        assertFalse(request.payload.toString().contains("image_url"))
        assertTrue(queue.finished(request.batch).pending.isEmpty())
        val onlyImage = ContactModelRequest.prepare(config, ContactBatch(listOf(image), emptyList()),
            emptyList(), "", "", includeImages = false)
        assertTrue(onlyImage.messages.isEmpty())
        assertEquals(listOf(image), onlyImage.batch.samples)
    }

    @Test fun groupMemoryKeysAreScopedByUidAccountAndConversation() {
        val account = "a".repeat(64)
        val group = MemoryStorage.key(1, account, "123@chatroom")
        assertNotEquals(group, MemoryStorage.key(2, account, "123@chatroom"))
        assertNotEquals(group, MemoryStorage.key(1, "b".repeat(64), "123@chatroom"))
        assertNotEquals(group, MemoryStorage.key(1, account, "124@chatroom"))
        assertNotEquals(group, MemoryStorage.key(1, account, "123"))
        assertNull(dev.jev.wechatmood.reply.ReplyContactKey.of(account, "123@chatroom"))
    }
    private val config = ReplySettings.fromInput("https://example.org/v1", "test", "vision")
    private fun message(id: Long, speaker: String, text: String) = MemoryMessage(id, id, speaker, text)
    private fun picture(id: Long, speaker: String) = message(id, speaker, "图片").copy(image = "token$id")
    private fun row(msg: MemoryMessage) = ContactSample(msg, true, null, null)
    private fun style(ids: List<Long>) = JSONObject().put("summary", "用简短的问句接话").put("ids", JSONArray(ids))
    private fun answer(ids: List<Long>, vararg changes: JSONObject): String {
        val result = JSONObject().put("my_style", style(ids)).put("their_style", style(ids))
            .put("memory_changes", JSONArray(changes.toList()))
        return JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
            .put("message", JSONObject().put("content", result.toString())))).toString()
    }
    private fun fact(msg: MemoryMessage, topic: String, text: String = "模型自行概括的内容") = JSONObject().put("op", "keep")
        .put("subject", "contact").put("topic", topic).put("text", text)
        .put("id", msg.id).put("quote", msg.text)

    @Test fun eachImagePartMatchesItsOriginalMessageAndPrivateTokensStayOnDevice() {
        val before = picture(1, "群成员 · 青")
        val after = picture(3, "我")
        val batch = ContactBatch(listOf(row(message(2, "我", "这张是哪天拍的？")).copy(before = before, after = after),
            row(after)), emptyList())
        val calls = mutableListOf<String>()
        val data = mapOf("token1" to "data:image/jpeg;base64,AAAA", "token3" to "data:image/jpeg;base64,BBBB")
        val prepared = ContactModelRequest.prepare(config, batch, emptyList(), "", "") { calls += it; data[it] }
        val parts = prepared.payload.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        val evidence = JSONObject(parts.getJSONObject(0).getString("text"))
        assertEquals(listOf(1L, 3L), evidence.getJSONArray("image_message_ids").ids())
        assertEquals(listOf("群成员 · 青", "我", "我"), evidence.getJSONArray("messages").objects().map { it.getString("speaker") })
        assertEquals("image", evidence.getJSONArray("messages").getJSONObject(0).getString("message_source"))
        assertFalse(evidence.getJSONArray("messages").getJSONObject(2).getBoolean("authored"))
        assertEquals(data.values.toList(), parts.objects().drop(1).map {
            assertEquals("image_url", it.getString("type"))
            it.getJSONObject("image_url").getString("url")
        })
        assertEquals(data.keys.toList(), calls)
        assertFalse(prepared.payload.toString().contains("token1"))
    }

    @Test fun imageCountAndEncodedBytesSplitAtRowBoundariesIndependentlyOfTextBudget() {
        val pictures = (1L..8L).map { row(picture(it, "我")) }
        fun fit(base64: String) = ContactModelRequest.prepare(config, ContactBatch(pictures, emptyList()),
            emptyList(), "", "") { "data:image/jpeg;base64,$base64" }
        val small = fit("AAAA")
        assertEquals(4, small.batch.samples.size)
        val large = fit("A".repeat(180_000))
        assertEquals(3, large.batch.samples.size)
        assertEquals(listOf(1L, 2L, 3L), large.messages.map { it.id })
        assertTrue(large.payload.toString().length > ContactModelRequest.MAX_CHARS)
    }

    @Test fun missingOversizedAndNonLocalImageDataFailPreparation() {
        val batch = ContactBatch(listOf(row(picture(1, "我"))), emptyList())
        for (invalid in listOf(null, "", "https://example.org/image.jpg", "data:image/jpeg;base64,",
            "data:image/jpeg;base64," + "A".repeat(200_000))) {
            val error = runCatching { ContactModelRequest.prepare(config, batch, emptyList(), "", "") { invalid } }.exceptionOrNull()
            assertEquals(ReplyFailureKind.IMAGE_UNAVAILABLE, (error as? ReplyRequestFailure)?.kind)
        }
    }

    @Test fun aMissingLaterAttachmentLeavesThatRowQueuedAndAllowsEarlierCompleteRowsThrough() {
        val first = row(message(1, "我", "先发的文字"))
        val pendingImage = row(picture(2, "我"))
        val queue = ConversationQueue(cursor = 2, pending = listOf(first, pendingImage)).flush()
        val ready = ContactModelRequest.prepare(config, queue.batch(), emptyList(), "", "") { null }
        assertEquals(listOf(first), ready.batch.samples)
        val remaining = queue.finished(ready.batch)
        assertEquals(listOf(pendingImage), remaining.pending)
        assertTrue(runCatching { ContactModelRequest.prepare(config, remaining.batch(), emptyList(), "", "") { null } }.isFailure)
    }

    @Test fun placeholdersCannotSupplyStyleOrFactsWithOrWithoutVisibleImageParts() {
        for (speaker in listOf("我", "对方", "群成员 · 青")) {
            val pictures = (1L..2L).map { picture(it, speaker) }
            val learned = ConversationBatchProtocol.parse(answer(listOf(1, 2), fact(pictures.first(), "爱好")),
                pictures, setOf(1, 2), emptyList())
            assertEquals(BatchInsights(emptyList(), "", ""), learned)
        }
        val messages = listOf(picture(1, "我"), message(2, "我", "什么时候拍的？"), message(3, "我", "这张呢？"))
        val learned = ConversationBatchProtocol.parse(answer(listOf(2, 3)), messages, setOf(1, 2, 3), emptyList())
        assertTrue(learned.ownStyle.isNotEmpty())
    }

    @Test fun groupMemberFactsRetainSeparateOwnersQuotesAndColloquialUpdates() {
        val q1 = message(1, "群成员 · Q", "刚分手")
        val q2 = message(2, "群成员 · q", "我已经搬完家了")
        val result = ConversationBatchProtocol.parse(
            answer(listOf(1, 2), fact(q1, "感情状态", "刚分手"), fact(q2, "搬家进度", "已经搬完家")),
            listOf(q1, q2), emptySet(), emptyList()
        )
        val book = MemoryBook().apply { apply(result.changes, listOf(1L, 2L)) }
        assertEquals(2, book.facts.size)
        val savedQ1 = book.facts.values.single { it.speaker == q1.speaker }
        assertEquals("刚分手", savedQ1.quote)
        assertEquals("Q：刚分手", savedQ1.text)
        val savedQ2 = book.facts.values.single { it.speaker == q2.speaker }
        assertEquals("我已经搬完家了", savedQ2.quote)
        assertEquals("q：已经搬完家", savedQ2.text)
        assertTrue(result.peerStyle.isEmpty())
    }

    @Test fun modelFiledGroupFactsRequireTheActualSpeakersQuoteAndCannotRemoveAnotherMembersFact() {
        val blue = message(1, "群成员 · 青", "我对花生过敏")
        val white = message(2, "群成员 · 白", "我对芝麻过敏")
        val learned = ConversationBatchProtocol.parse(answer(emptyList(), fact(blue, "食物过敏", "对花生过敏"),
            fact(white, "食物过敏", "对芝麻过敏"), fact(white, "编造", "对花生过敏").put("quote", blue.text)),
            listOf(blue, white), emptySet(), emptyList())
        assertEquals(listOf(blue.text, white.text), learned.changes.map { it.fact.quote })
        val known = learned.changes.map { it.fact }
        val green = message(3, "群成员 · 绿", "我对花生过敏")
        val deletion = fact(green, "食物过敏").put("op", "forget")
        assertTrue(ConversationBatchProtocol.parse(answer(emptyList(), deletion), listOf(green),
            emptySet(), known).changes.isEmpty())
    }

    @Test fun groupAgreementsAndUnknownMembersDoNotBecomePersonalRecords() {
        val proposal = message(1, "群成员 · 青", "周五七点见？")
        val reply = message(2, "群成员 · 白", "好啊，七点见。").copy(previousId = 1)
        val unknown = message(4, "群成员 · 未知", "我想找工作")
        val agreement = fact(reply, "见面").put("subject", "shared")
            .put("proposal_id", 1).put("proposal_quote", proposal.text)
        val result = ConversationBatchProtocol.parse(answer(listOf(1, 2), agreement,
            fact(unknown, "求职")), listOf(proposal, reply, unknown), emptySet(), emptyList())
        assertEquals(BatchInsights(emptyList(), "", ""), result)
    }
}
