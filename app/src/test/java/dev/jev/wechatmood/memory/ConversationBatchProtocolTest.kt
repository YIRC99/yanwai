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

    private fun answer(own: JSONObject, vararg changes: JSONObject): String {
        val result = JSONObject().put("my_style", own)
            .put("memory_changes", JSONArray(changes.toList()))
        return JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
            .put("message", JSONObject().put("content", result.toString())))).toString()
    }

    @Test fun confirmedVisibleMessagesProduceOneBatchWithOwnVoiceAndSourceBackedFacts() = runBlocking {
        val rows = listOf(row(1, false, "以后叫我小林吧。"), row(2, true, "行呀"), row(3, true, "周五七点见？"),
            row(4, false, "好啊，七点见。"), row(5, true, "没发出去", server = 0), row(6, true, "隔壁聊天", "other"))
        val events = VisibleConversationLearning.encode("friend", "小林", rows, 1000, setOf(2, 3))
        val samples = events.objects().map { ContactSample.read(it, 1000)!! }
        assertEquals(listOf(1L, 2L, 3L, 4L), samples.map { it.sent.id })
        val batch = ConversationQueue().append(4L, samples).flush().batch()
        val messages = batch.messages()
        val agreement = JSONObject().put("op", "keep").put("subject", "shared").put("topic", "周五见面")
            .put("text", "双方约定周五七点见").put("proposal_id", 3).put("proposal_quote", "周五七点见？")
            .put("id", 4).put("quote", "好啊，七点见。")
        MockWebServer().use { server ->
            val body = answer(style("常用简短语气词", 2, 3), agreement)
            server.enqueue(MockResponse().setBody(body))
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "test", "chat")
            val payload = ConversationBatchProtocol.request(config, messages, batch.authoredOwn, emptyList(), "")
            val insight = ReplyHttpClient().request(config, payload, { reply ->
                ConversationBatchProtocol.parse(reply, messages, batch.authoredOwn, emptyList())
            })
            assertEquals(1, server.requestCount)
            assertEquals(3L, insight.changes.single().fact.proposal?.id)
            assertEquals("双方约定周五七点见", insight.changes.single().fact.text)
            assertEquals("常用简短语气词", insight.ownStyle)
            val wire = server.takeRequest().body.readUtf8()
            assertFalse(wire.contains("没发出去"))
            assertFalse(wire.contains("隔壁聊天"))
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
            row(1, false, "").let { it.copy(message = it.message.copy(type = 3), image = image) },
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
        val fromSuggestion = ConversationBatchProtocol.parse(answer(style("误学候选", 1, 2)), messages, setOf(1), emptyList())
        assertTrue(fromSuggestion.ownStyle.isEmpty())
        val fromPeer = ConversationBatchProtocol.parse(answer(style("误学对方", 1, 3)), messages, setOf(1), emptyList())
        assertTrue(fromPeer.ownStyle.isEmpty())
    }

    @Test fun preservesModelSummaryAndCapturesColloquialLifeUpdatesLikeBreakup() {
        val cases = listOf(
            "我们分手了",
            "刚分手，好难受",
            "和对象分手了",
            "这几天心情不好，刚和男朋友分手了",
            "唉，我分手了",
        )
        for ((index, line) in cases.withIndex()) {
            val msg = MemoryMessage(10L + index, 1000L + index, "对方", line)
            val op = JSONObject().put("op", "keep").put("subject", "contact").put("topic", "感情状态")
                .put("text", "刚分手，目前单身").put("quote", line).put("id", msg.id)
            val result = ConversationBatchProtocol.parse(answer(style(""), op), listOf(msg), emptySet(), emptyList())
            val fact = result.changes.single().fact
            assertEquals(line, "感情状态", fact.topic)
            assertEquals(line, "刚分手，目前单身", fact.text)
            assertEquals(line, line, fact.quote)
        }
    }

    @Test fun incompleteMessagesAndSensitiveContentAreSkipped() {
        val truncated = MemoryMessage(7, 1000, "对方", "我对花生过敏", complete = false)
        val op = JSONObject().put("op", "keep").put("subject", "contact").put("topic", "饮食")
            .put("text", "对花生过敏").put("quote", truncated.text).put("id", truncated.id)
        assertTrue(ConversationBatchProtocol.parse(answer(style(""), op),
            listOf(truncated), emptySet(), emptyList()).changes.isEmpty())

        val secret = MemoryMessage(8, 1001, "对方", "我的验证码是 123456")
        val secretOp = JSONObject().put("op", "keep").put("subject", "contact").put("topic", "验证码")
            .put("text", "验证码123456").put("quote", secret.text).put("id", secret.id)
        assertTrue(ConversationBatchProtocol.parse(answer(style(""), secretOp),
            listOf(secret), emptySet(), emptyList()).changes.isEmpty())
    }

    @Test fun modelCanGroundShortAnswerWithQuestionIdAndKeepConciseSummary() {
        val question = MemoryMessage(7, 1000, "我", "你报上名了吗？")
        val reply = MemoryMessage(8, 1001, "对方", "还没呢", previousId = 7)
        val op = JSONObject().put("op", "keep").put("subject", "contact").put("topic", "报名进度")
            .put("text", "还没有报名").put("quote", reply.text).put("id", reply.id).put("question_id", 7)
        val fact = ConversationBatchProtocol.parse(answer(style(""), op),
            listOf(question, reply), emptySet(), emptyList()).changes.single().fact
        assertEquals("报名进度", fact.topic)
        assertEquals("还没有报名", fact.text)
        assertEquals(question, MemoryFact.read(fact.json()).question)
    }

    @Test fun factsAreUpdatedWhenStatusChanges() {
        val old = MemoryMessage(7, 1000, "对方", "最近在谈恋爱")
        val oldOp = JSONObject().put("op", "keep").put("subject", "contact").put("topic", "感情状态")
            .put("text", "正在恋爱中").put("quote", old.text).put("id", old.id)
        val book = MemoryBook()
        val first = ConversationBatchProtocol.parse(answer(style(""), oldOp), listOf(old), emptySet(), emptyList())
        book.apply(first.changes, listOf(old.id))
        assertEquals("正在恋爱中", book.facts.values.single().text)

        val breakup = MemoryMessage(9, 2000, "对方", "我们分手了")
        val nextOp = JSONObject().put("op", "keep").put("subject", "contact").put("topic", "感情状态")
            .put("text", "刚分手，目前单身").put("quote", breakup.text).put("id", breakup.id)
        val second = ConversationBatchProtocol.parse(answer(style(""), nextOp), listOf(breakup), emptySet(), book.facts.values.toList())
        book.apply(second.changes, listOf(breakup.id))
        assertEquals("刚分手，目前单身", book.facts.values.single().text)
        assertEquals("我们分手了", book.facts.values.single().quote)
    }

    @Test fun transcribedIncomingAndGroupVoicesAreEncodedWithoutLeakingRawPayload() {
        val peerVoice = VisibleConversationLearning.Row(1,
            MessageMetadata(34, 0, "sender:3000:0", "friend", 10, 10_000, imagePath = "voice_10"),
            voiceText = "我现在改住西湖区了")
        val ownVoice = VisibleConversationLearning.Row(2,
            MessageMetadata(34, 1, "me:4000:0", "friend", 11, 11_000, imagePath = "voice_11", serverId = 11),
            voiceText = "周六三点咖啡店见")
        val untranscribed = VisibleConversationLearning.Row(3,
            MessageMetadata(34, 0, "sender:2000:0", "friend", 12, 12_000, imagePath = "voice_12"))
        val unconfirmedOwn = VisibleConversationLearning.Row(4,
            MessageMetadata(34, 1, "me:1000:0", "friend", 13, 13_000, imagePath = "voice_13", serverId = 0),
            voiceText = "没发出去")
        val events = VisibleConversationLearning.encode("friend", "小林",
            listOf(peerVoice, ownVoice, untranscribed, unconfirmedOwn), 1000, setOf(11L), observedAt = 60_000)
        assertEquals(listOf(10L, 11L), events.objects().map { it.getLong("id") })
        val first = events.getJSONObject(0)
        assertEquals("voice", first.getString("kind"))
        assertEquals("对方", first.getString("speaker"))
        assertEquals("我现在改住西湖区了", first.getString("text"))
        assertFalse(first.getBoolean("authored"))
        assertEquals(0L, first.getLong("previousId"))
        val second = events.getJSONObject(1)
        assertEquals("voice", second.getString("kind"))
        assertEquals("我", second.getString("speaker"))
        assertEquals("周六三点咖啡店见", second.getString("text"))
        assertFalse(second.getBoolean("authored"))
        assertEquals(10L, second.getLong("previousId"))
        assertFalse(events.toString().contains("sender:3000:0"))
        assertFalse(events.toString().contains("没发出去"))

        val room = "room@chatroom"
        val groupVoice = VisibleConversationLearning.Row(1,
            MessageMetadata(34, 0, "wxid_member:3000:0", room, 20, 20_000, imagePath = "voice_20"),
            speakerLabel = "阿青", voiceText = "我下周去上海出差")
        val groupEvents = VisibleConversationLearning.encode(room, "朋友群", listOf(groupVoice), 1000, emptySet(), observedAt = 60_000)
        assertEquals("群成员 · 阿青", groupEvents.getJSONObject(0).getString("speaker"))
        assertEquals("我下周去上海出差", groupEvents.getJSONObject(0).getString("text"))
    }

    @Test fun profileAndStyleTracksAreIsolatedAndStyleTrackCountsOnlyOwnTypedText() {
        val peerText = ContactSample(MemoryMessage(1, 1000, "对方", "你帮我找一下资料"), false, null, null, "text", 2000)
        val ownImage = ContactSample(MemoryMessage(2, 2000, "我", "图片", image = "a".repeat(64)), true, null, null, "image", 2000)
        val ownVoice = ContactSample(MemoryMessage(3, 3000, "我", "待会发你", voice = true), false, null, null, "voice", 3000)
        val ownCandidate = ContactSample(MemoryMessage(4, 4000, "我", "选中的建议"), false, null, null, "text", 4000)
        val ownTyped = ContactSample(MemoryMessage(5, 5000, "我", "行呀，一会发你"), true, null, null, "text", 5000)

        val styleRows = ContactLearning.styleOnlyRows(listOf(peerText, ownImage, ownVoice, ownCandidate, ownTyped))
        assertEquals(listOf(5L), styleRows.map { it.sent.id })

        val config = ReplySettings.fromInput("https://example.org/v1", "test", "chat")
        val allMsgs = listOf(peerText.sent, ownTyped.sent)
        val stylePayload = ConversationBatchProtocol.request(config, listOf(ownTyped.sent), setOf(5L),
            listOf(MemoryFact("职业", "设计师", "我是设计师", "对方", 1, 1000)), "简短", track = LearningTrack.STYLE)
        val styleEvidence = JSONObject(stylePayload.getJSONArray("messages").getJSONObject(1).getString("content"))
        assertFalse(styleEvidence.has("contact_memory"))
        assertTrue(styleEvidence.has("conversation_style"))

        val styleOnlyAnswer = JSONObject().put("choices", JSONArray().put(
            JSONObject().put("finish_reason", "stop").put("message", JSONObject().put("content",
                JSONObject().put("my_style", style("句末少标点", 5L)).toString()))
        )).toString()
        val styleParsed = ConversationBatchProtocol.parse(styleOnlyAnswer, listOf(ownTyped.sent), setOf(5L), emptyList(), LearningTrack.STYLE)
        assertEquals("句末少标点", styleParsed.ownStyle)
        assertTrue(styleParsed.changes.isEmpty())
        assertTrue(styleParsed.todos.isEmpty())

        val profilePayload = ConversationBatchProtocol.request(config, allMsgs, setOf(5L), emptyList(), "简短", track = LearningTrack.PROFILE)
        val profileEvidence = JSONObject(profilePayload.getJSONArray("messages").getJSONObject(1).getString("content"))
        assertFalse(profileEvidence.has("conversation_style"))
        val profileAnswer = JSONObject().put("choices", JSONArray().put(
            JSONObject().put("finish_reason", "stop").put("message", JSONObject().put("content",
                JSONObject()
                    .put("my_style", style("不该返回口吻", 5L))
                    .put("memory_changes", JSONArray().put(JSONObject().put("op", "keep").put("subject", "contact")
                        .put("topic", "事项").put("text", "需要找资料").put("id", 1L).put("quote", "找一下资料")))
                    .put("todos", JSONArray().put(JSONObject().put("id", 1L).put("title", "帮对方找资料")))
                    .toString()))
        )).toString()
        val profileParsed = ConversationBatchProtocol.parse(profileAnswer, allMsgs, setOf(5L), emptyList(), LearningTrack.PROFILE)
        assertEquals("", profileParsed.ownStyle)
        assertEquals(1, profileParsed.changes.size)
        assertEquals(1, profileParsed.todos.size)
    }

    @Test fun voiceTranscriptsFeedMemoryAndAgreementsWithoutAffectingOwnTypingStyle() {
        val peerVoice = MemoryMessage(10, 10_000, "对方", "我现在改住西湖区了", voice = true)
        val ownVoice = MemoryMessage(11, 11_000, "我", "那周六三点去咖啡店见吧", previousId = 10, voice = true)
        val confirmText = MemoryMessage(12, 12_000, "对方", "行，周六三点见", previousId = 11)
        val config = ReplySettings.fromInput("https://example.org/v1", "test", "chat")
        val payload = ConversationBatchProtocol.request(config, listOf(peerVoice, ownVoice, confirmText),
            authoredOwn = setOf(11L), known = emptyList(), ownStyle = "")
        val system = payload.getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(system.contains("voice_transcript"))
        val evidence = JSONObject(payload.getJSONArray("messages").getJSONObject(1).getString("content"))
        val wireMessages = evidence.getJSONArray("messages").objects()
        assertEquals("voice_transcript", wireMessages[0].getString("message_source"))
        assertFalse(wireMessages[0].getBoolean("authored"))
        assertEquals("voice_transcript", wireMessages[1].getString("message_source"))
        assertFalse(wireMessages[1].getBoolean("authored"))
        assertFalse(wireMessages[2].has("message_source"))

        val factOp = JSONObject().put("op", "keep").put("subject", "contact").put("topic", "居住地")
            .put("text", "现居西湖区").put("id", 10).put("quote", "我现在改住西湖区了")
        val agreementOp = JSONObject().put("op", "keep").put("subject", "shared").put("topic", "周六见面")
            .put("text", "约定周六三点在咖啡店见面").put("proposal_id", 11).put("proposal_quote", "周六三点去咖啡店见吧")
            .put("id", 12).put("quote", "行，周六三点见")
        val insight = ConversationBatchProtocol.parse(answer(style("不应该学习语音口吻", 11), factOp, agreementOp),
            listOf(peerVoice, ownVoice, confirmText), authoredOwn = setOf(11L), known = emptyList())
        assertTrue(insight.ownStyle.isEmpty())
        assertEquals(2, insight.changes.size)
        assertEquals("现居西湖区", insight.changes[0].fact.text)
        assertEquals("约定周六三点在咖啡店见面", insight.changes[1].fact.text)
        assertEquals(11L, insight.changes[1].fact.proposal?.id)
    }
}
