package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.ContextMessage
import dev.jev.wechatmood.core.OrderedJson
import dev.jev.wechatmood.memory.ContactBatch
import dev.jev.wechatmood.memory.ContactModelRequest
import dev.jev.wechatmood.memory.ContactSample
import dev.jev.wechatmood.memory.ConversationBatchProtocol
import dev.jev.wechatmood.memory.ConversationQueue
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.MemoryBook
import dev.jev.wechatmood.memory.MemoryFact
import dev.jev.wechatmood.memory.MemoryMessage
import dev.jev.wechatmood.memory.MemoryTurn
import dev.jev.wechatmood.reply.ContactBackground
import dev.jev.wechatmood.reply.LessonTurn
import dev.jev.wechatmood.reply.ReplyAmbient
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyConversationCache
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.ReplyProtocol
import dev.jev.wechatmood.reply.ReplyRelationship
import dev.jev.wechatmood.reply.ReplyRequestFailure
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.reply.TopicProtocol
import dev.jev.wechatmood.reply.TopicTimeContext
import dev.jev.wechatmood.reply.VoiceStylePrompt
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class PromptCacheAndSessionTest {
    private val deepseek = ReplySettings.fromInput("https://api.deepseek.com/v1", "test-key", "deepseek-flash")
    private val generic = ReplySettings.fromInput("https://example.com/v1", "test-key", "test-model")

    private fun chatEnvelope(content: String, finish: String = "stop"): String = JSONObject()
        .put("choices", JSONArray().put(JSONObject()
            .put("finish_reason", finish)
            .put("message", JSONObject().put("content", content))))
        .toString()

    // ==================== P0: Thinking disabled, circuit breaker, timestamp placement ====================

    @Test fun `P0 batch memory and voice style protocols disable DeepSeek thinking and place current_time last`() {
        val msgs = listOf(
            MemoryMessage(1, 1_700_000_001_000L, "对方", "我搬到杭州了"),
            MemoryMessage(2, 1_700_000_002_000L, "我", "真的假的"),
        )
        val fact = MemoryFact("职业", "后端工程师", "我在写后端", "对方", 10, 1_699_000_000_000L)

        val profileReq = ConversationBatchProtocol.request(deepseek, msgs, setOf(2), listOf(fact), "", LearningTrack.PROFILE)
        assertEquals("disabled", profileReq.getJSONObject("thinking").getString("type"))
        assertEquals("json_object", profileReq.getJSONObject("response_format").getString("type"))
        val profileUser = profileReq.getJSONArray("messages").getJSONObject(1).getString("content")
        assertTrue("contact_memory should precede messages", profileUser.indexOf("\"contact_memory\"") < profileUser.indexOf("\"messages\""))
        assertTrue("current_time should be after messages", profileUser.indexOf("\"messages\"") < profileUser.indexOf("\"current_time\""))
        val currentTime = JSONObject(profileUser).getString("current_time")
        assertFalse("current_time should be minute precision without sub-second nanos", currentTime.contains("."))

        val styleReq = ConversationBatchProtocol.request(deepseek, msgs, setOf(2), listOf(fact), "短句", LearningTrack.STYLE)
        assertEquals("disabled", styleReq.getJSONObject("thinking").getString("type"))
        val styleUser = styleReq.getJSONArray("messages").getJSONObject(1).getString("content")
        assertFalse("STYLE track should not include current_time", JSONObject(styleUser).has("current_time"))

        val voiceReq = VoiceStylePrompt.request(deepseek, listOf(LessonTurn("我", "确实")), "短句", conversation = false)
        assertEquals("disabled", voiceReq.getJSONObject("thinking").getString("type"))
        assertEquals("json_object", voiceReq.getJSONObject("response_format").getString("type"))
    }

    @Test fun `P0 queue pauses automatic retries after repeated failures and resumes on manual flush`() {
        val samples = (1L..20L).map { id ->
            ContactSample(MemoryMessage(id, id * 1000, "对方", "消息$id"), authored = false, before = null, after = null)
        }
        var queue = ConversationQueue().append(20, samples)
        assertTrue(queue.hasAutoWork())
        assertTrue(queue.ready(1000))

        // Failures 1..3 still schedule bounded backoff retries.
        var now = 1_000L
        repeat(ConversationQueue.MAX_AUTO_FAILURES - 1) {
            queue = queue.failed(now, "模型输出被截断")
            assertFalse(queue.paused)
            assertTrue(queue.hasAutoWork())
            now = queue.retryAt + 1
            assertTrue(queue.ready(now))
        }

        // Failure #4 trips the circuit breaker so background JobScheduler stops waking forever.
        queue = queue.failed(now, "模型输出被截断")
        assertTrue(queue.paused)
        assertFalse(queue.hasAutoWork())
        assertFalse(queue.ready(Long.MAX_VALUE - 1))
        assertTrue(queue.status.contains("已暂停自动重试"))

        // Round-trip through storage preserves paused state; manual flush resets failures & resumes.
        val restored = ConversationQueue.read(queue.json())
        assertTrue(restored.paused)
        assertFalse(restored.hasAutoWork())
        val flushed = restored.flush()
        assertFalse(flushed.paused)
        assertEquals(0, flushed.failures)
        assertTrue(flushed.ready(now))
    }

    @Test fun `P0 batch client can disable automatic max_tokens doubling on truncation`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(chatEnvelope("{\"memory_changes\":[", finish = "length")))
            val cfg = ReplySettings.fromInput(server.url("/v1").toString(), "key", "model")
            val payload = ConversationBatchProtocol.request(cfg, listOf(MemoryMessage(1, 1000, "对方", "测试")), emptySet(), emptyList(), "")
            assertThrows(ReplyRequestFailure::class.java) {
                runBlocking {
                    ReplyHttpClient().request(cfg, payload, { body ->
                        ConversationBatchProtocol.parse(body, emptyList(), emptySet(), emptyList())
                    }, retryOnTruncated = false)
                }
            }
            assertEquals("Should not double max_tokens and resend blindly", 1, server.requestCount)
        }
    }

    // ==================== P1: Byte-identical prefixes, no duplicate style, compact facts ====================

    @Test fun `P1 LLM analysis keeps system static across contacts and puts stable history before mutable target`() {
        val history = listOf(
            ContextMessage("我", "周末有空吗", 1_700_000_000_000L, messageId = 10),
            ContextMessage("对方", "周六可能要加班", 1_700_000_060_000L, messageId = 11),
        )
        val inputA = AnalysisInput("那周日呢", "alice", history, speaker = "我", messageId = 12, createdAt = 1_700_000_120_000L,
            background = ContactBackground("朋友A", "r1"))
        val inputB = AnalysisInput("算了改天吧", "bob", history, speaker = "对方", messageId = 13, createdAt = 1_700_000_240_000L,
            background = ContactBackground("同事B", "r2"))

        val payloadA = LlmEmotionProtocol.payload(inputA, deepseek)
        val payloadB = LlmEmotionProtocol.payload(inputB, deepseek)
        // Cross-contact system prompt is 100% byte-identical.
        assertEquals(
            payloadA.getJSONArray("messages").getJSONObject(0).getString("content"),
            payloadB.getJSONArray("messages").getJSONObject(0).getString("content"),
        )

        // Same contact, same history, different target message -> prefix up to context_coverage is byte-identical!
        val inputA2 = inputA.copy(text = "周日下午也行", messageId = 13, createdAt = 1_700_000_300_000L)
        val user1 = LlmEmotionProtocol.payload(inputA, deepseek).getJSONArray("messages").getJSONObject(1).getString("content")
        val user2 = LlmEmotionProtocol.payload(inputA2, deepseek).getJSONArray("messages").getJSONObject(1).getString("content")
        val targetMarker = "\"message\":\"那周日呢\""
        val stablePrefix = user1.substring(0, user1.indexOf(targetMarker))
        assertTrue("Prefix up to target message must match byte-for-byte", user2.startsWith(stablePrefix))

        // History entries must NOT contain relative-to-target fields that invalidate prefix cache.
        val parsed = JSONObject(user1)
        assertFalse(parsed.has("time_note"))
        val firstCtx = parsed.getJSONArray("context").getJSONObject(0)
        assertFalse(firstCtx.has("minutes_before_target"))
        assertFalse(firstCtx.has("different_day_from_target"))
    }

    @Test fun `P1 reply and topic prompts keep system static across relationships and knowledge changes`() {
        val ctx = ReplyContext("friend", listOf(
            ReplyMessage(1, "对方", 1_700_000_000_000L, "今天好累"),
            ReplyMessage(2, "我", 1_700_000_060_000L, "怎么啦", ownPlainText = true),
        ), personalStyle = "简短口语，不打句号", background = ContactBackground("好朋友", "r1"))

        val p1 = ReplyProtocol.payload(deepseek, ctx, "草稿1", "方向1", "参考资料A", relationship = ReplyRelationship.FRIEND)
        val p2 = ReplyProtocol.payload(deepseek, ctx, "草稿2", "方向2", "完全不同的参考资料B", relationship = ReplyRelationship.COLLEAGUE)
        // System prompt must stay byte-identical even when relationship & dynamic knowledge change.
        assertEquals(
            p1.getJSONArray("messages").getJSONObject(0).getString("content"),
            p2.getJSONArray("messages").getJSONObject(0).getString("content"),
        )
        // Same contact regenerating with different draft/direction/knowledge shares entire prefix up to reference_knowledge/draft.
        val p1Regen = ReplyProtocol.payload(deepseek, ctx, "草稿改了", "方向改了", "参考资料B", relationship = ReplyRelationship.FRIEND)
        val u1 = p1.getJSONArray("messages").getJSONObject(1).getString("content")
        val u1Regen = p1Regen.getJSONArray("messages").getJSONObject(1).getString("content")
        val splitIdx = u1.indexOf("\"reference_knowledge\"")
        assertTrue(splitIdx > 100)
        assertTrue("Reply user prefix (contact+history) must be byte-identical", u1Regen.startsWith(u1.substring(0, splitIdx)))

        // MemoryTurn.decorate injects compact facts right after contact_background without touching system prompt or repeating raw quote.
        val facts = listOf(
            MemoryFact("饮食", "不吃香菜", "千万别放香菜真的受不了", "对方", 1, 1_700_000_000_000L),
            MemoryFact("居住地", "住在杭州", "我现在搬来杭州了", "对方", 2, 1_700_000_010_000L),
        )
        val decorated = MemoryTurn(facts, emptyList(), ownStyle = "每条5-10字").decorate(JSONObject(p1.toString()))
        assertEquals(
            p1.getJSONArray("messages").getJSONObject(0).getString("content"),
            decorated.getJSONArray("messages").getJSONObject(0).getString("content"),
        )
        val decoratedUser = decorated.getJSONArray("messages").getJSONObject(1).getString("content")
        assertTrue(decoratedUser.indexOf("\"contact_background\"") < decoratedUser.indexOf("\"contact_memory\""))
        assertTrue(decoratedUser.indexOf("\"contact_memory\"") < decoratedUser.indexOf("\"messages\""))
        assertFalse("Compact memory must omit verbose raw quote", decoratedUser.contains("千万别放香菜真的受不了"))
    }

    @Test fun `P1 ambient local_time truncates to minute precision to avoid second-level cache busts`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val t1 = Instant.parse("2026-12-07T01:30:05.123Z")
        val t2 = Instant.parse("2026-12-07T01:30:58.987Z")
        val e1 = ReplyAmbient().toEvidence(t1, zone).getString("local_time")
        val e2 = ReplyAmbient().toEvidence(t2, zone).getString("local_time")
        assertEquals(e1, e2)
        assertEquals("2026-12-07T09:30:00+08:00", e1)
    }

    // ==================== P2: Multi-turn Sessions for Analysis, Reply, and Topics ====================

    @Test fun `P2 AnalysisSessionStore reuses exact multi-turn prefix across consecutive messages and falls back on error`() = runBlocking {
        val store = AnalysisSessionStore(maxSessions = 2, maxTurns = 3, ttlMs = 60_000L)
        val memory = MemoryTurn(listOf(MemoryFact("爱好", "喜欢咖啡", "爱喝美式", "对方", 1, 1_000L)), emptyList())
        val baseHistory = listOf(ContextMessage("我", "下午去喝咖啡吗", 10_000L, messageId = 10))
        val msg1 = AnalysisInput("好呀几点", "friend", baseHistory, speaker = "对方", messageId = 11, createdAt = 20_000L)
        val msg2 = AnalysisInput("三点行吗", "friend", baseHistory + ContextMessage("对方", "好呀几点", 20_000L, messageId = 11),
            speaker = "对方", messageId = 12, createdAt = 30_000L)

        val key = store.keyFor(deepseek, "llm_emotion", msg1, memory)
        val req1 = store.prepare(key, msg1, deepseek, LlmEmotionProtocol.SYSTEM_PROMPT, memory, nowMs = 100_000L)
        assertFalse(req1.isContinuation)
        assertEquals(2, req1.payload.getJSONArray("messages").length())

        val ans1 = chatEnvelope("""{"emotion":"开心","intent":"同意约咖啡","concern":"确认时间","tone":"语气积极"}""")
        store.commit(req1, ans1, nowMs = 100_500L)

        // Second message in same chat reuses exact [system, user1, assistant1] prefix and sends only delta!
        val req2 = store.prepare(key, msg2, deepseek, LlmEmotionProtocol.SYSTEM_PROMPT, memory, nowMs = 105_000L)
        assertTrue(req2.isContinuation)
        val msgs2 = req2.payload.getJSONArray("messages")
        assertEquals(4, msgs2.length())
        assertEquals(req1.payload.getJSONArray("messages").getJSONObject(0).getString("content"), msgs2.getJSONObject(0).getString("content"))
        assertEquals(req1.payload.getJSONArray("messages").getJSONObject(1).getString("content"), msgs2.getJSONObject(1).getString("content"))
        assertEquals("assistant", msgs2.getJSONObject(2).getString("role"))
        val deltaUser = JSONObject(msgs2.getJSONObject(3).getString("content"))
        assertTrue(deltaUser.getBoolean("continuation"))
        assertEquals("三点行吗", deltaUser.getString("message"))
        assertFalse("Already-sent message 10 and 11 must not be re-sent in new_context", deltaUser.has("new_context"))

        // Scrolling back to an older message does NOT misuse the forward session.
        val older = AnalysisInput("更早的话", "friend", emptyList(), speaker = "对方", messageId = 5, createdAt = 5_000L)
        val reqOld = store.prepare(key, older, deepseek, LlmEmotionProtocol.SYSTEM_PROMPT, memory, nowMs = 106_000L)
        assertFalse(reqOld.isContinuation)

        // SignalAnalyzer.exchangeWithSession automatically falls back to single-turn if continuation fails.
        SignalAnalyzer.sessions.clear()
        val sentPayloads = mutableListOf<JSONObject>()
        val ans2 = chatEnvelope("""{"emotion":"平静","intent":"提议三点见面","concern":"时间安排","tone":"平和确认"}""")
        SignalAnalyzer.exchangeWithSession(msg1, deepseek, "llm_emotion", LlmEmotionProtocol.SYSTEM_PROMPT, memory) { _, p ->
            sentPayloads += p; ans1
        }
        var failOnce = true
        val recovered = SignalAnalyzer.exchangeWithSession(msg2, deepseek, "llm_emotion", LlmEmotionProtocol.SYSTEM_PROMPT, memory) { _, p ->
            sentPayloads += p
            if (failOnce) { failOnce = false; throw IllegalStateException("context error") }
            ans2
        }
        assertEquals(ans2, recovered)
        assertEquals(3, sentPayloads.size)
        assertEquals(4, sentPayloads[1].getJSONArray("messages").length()) // failed continuation
        assertEquals(2, sentPayloads[2].getJSONArray("messages").length()) // clean single-turn fallback
        SignalAnalyzer.sessions.clear()
    }

    @Test fun `P2 ReplyConversationCache reuses exact prefix for reply regenerate, incremental message, and more topics`() = runBlocking {
        MockWebServer().use { server ->
            val cfg = ReplySettings.fromInput(server.url("/v1").toString(), "key", "deepseek-flash")
            val cache = ReplyConversationCache()
            val memory = MemoryTurn(listOf(MemoryFact("偏好", "喜欢轻松聊天", "随便聊聊", "对方", 1, 1_000L)), emptyList(), ownStyle = "短句")
            val client = ReplyHttpClient(memory = memory, sessionCache = cache)

            val m1 = ReplyMessage(10, "对方", 10_000L, "周末去吃火锅吗")
            val ctx1 = ReplyContext("friend", listOf(m1), personalStyle = "简短口语")

            // Turn 1: initial reply
            server.enqueue(MockResponse().setBody(chatEnvelope("""{"replies":[["走啊"],["去哪家"]],"reason":"自然答应"}""")))
            val r1 = client.generate(cfg, ctx1, "", "", "", relationship = ReplyRelationship.FRIEND)
            assertEquals("走啊", r1.parts.first())

            // Turn 2: regenerate with new direction -> multi-turn continuation (4 messages) with byte-identical prefix!
            server.enqueue(MockResponse().setBody(chatEnvelope("""{"replies":[["行 几点"],["可以啊看你安排"]],"reason":"换更随意口吻"}""")))
            val r2 = client.generate(cfg, ctx1, "", "再随意一点", "", previous = r1.text, relationship = ReplyRelationship.FRIEND)
            assertEquals("行 几点", r2.parts.first())

            // Turn 3: 1 new message arrives -> incremental continue (6 messages) with byte-identical prefix!
            val m2 = ReplyMessage(11, "对方", 20_000L, "晚上七点吧")
            val ctx2 = ctx1.copy(messages = listOf(m1, m2))
            server.enqueue(MockResponse().setBody(chatEnvelope("""{"replies":[["没问题七点见"]],"reason":"确认时间"}""")))
            val r3 = client.generate(cfg, ctx2, "", "", "", relationship = ReplyRelationship.FRIEND)
            assertEquals("没问题七点见", r3.parts.first())

            val req1 = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages")
            val req2 = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages")
            val req3 = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages")
            assertEquals(2, req1.length())
            assertEquals(4, req2.length())
            assertEquals(6, req3.length())
            // Prefix [0..1] in req2 matches req1 byte-for-byte
            assertEquals(req1.getJSONObject(0).getString("content"), req2.getJSONObject(0).getString("content"))
            assertEquals(req1.getJSONObject(1).getString("content"), req2.getJSONObject(1).getString("content"))
            assertEquals("regenerate", JSONObject(req2.getJSONObject(3).getString("content")).getString("action"))
            // Prefix [0..3] in req3 matches req2 byte-for-byte
            for (i in 0..3) {
                assertEquals(req2.getJSONObject(i).getString("content"), req3.getJSONObject(i).getString("content"))
            }
            val turn3User = JSONObject(req3.getJSONObject(5).getString("content"))
            assertEquals("continue", turn3User.getString("action"))
            assertEquals(1, turn3User.getJSONArray("new_messages").length())
            assertEquals(11L, turn3User.getJSONArray("new_messages").getJSONObject(0).getLong("id"))

            // Topics batch 1 -> batch 2 uses multi-turn continuation!
            val topicTime = TopicTimeContext(ZonedDateTime.parse("2026-12-07T09:30:00+08:00[Asia/Shanghai]"), "十月廿八", emptyList())
            val topicsJson1 = JSONObject().put("topics", JSONArray((1..5).map { i ->
                JSONObject().put("title", "话题$i").put("replies", JSONArray(listOf("开场$i"))).put("reason", "理由$i")
            })).toString()
            val topicsJson2 = JSONObject().put("topics", JSONArray((6..10).map { i ->
                JSONObject().put("title", "话题$i").put("replies", JSONArray(listOf("开场$i"))).put("reason", "理由$i")
            })).toString()
            server.enqueue(MockResponse().setBody(chatEnvelope(topicsJson1)))
            server.enqueue(MockResponse().setBody(chatEnvelope(topicsJson2)))
            val t1 = client.findTopics(cfg, ctx1, "", "", "", ReplyRelationship.FRIEND, topicTime)
            val t2 = client.findTopics(cfg, ctx1, "", "", "", ReplyRelationship.FRIEND, topicTime, previous = t1)
            assertEquals(5, t2.size)
            val treq1 = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages")
            val treq2 = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages")
            assertEquals(2, treq1.length())
            assertEquals(4, treq2.length())
            assertEquals(treq1.getJSONObject(0).getString("content"), treq2.getJSONObject(0).getString("content"))
            assertEquals(treq1.getJSONObject(1).getString("content"), treq2.getJSONObject(1).getString("content"))
            assertEquals("more_topics", JSONObject(treq2.getJSONObject(3).getString("content")).getString("action"))
        }
    }

    // ==================== P2: MemoryBook compaction & OrderedJson ====================

    @Test fun `P2 MemoryBook compact expires old auto agreements and bounds auto facts while keeping manual facts`() {
        val now = 100L * 24 * 60 * 60_000L
        val book = MemoryBook()
        // Add an expired auto shared agreement (>30 days old) and a manual old agreement.
        val oldProposal = MemoryMessage(1, now - 40L * 24 * 60 * 60_000L, "我", "周五见")
        val expiredShared = MemoryFact("旧约定", "周五见面", "好", "对方", 2, now - 40L * 24 * 60 * 60_000L, proposal = oldProposal)
        val manualShared = MemoryFact("手动约定", "重要纪念日", "记住", "对方", 3, now - 60L * 24 * 60 * 60_000L, manual = true, proposal = oldProposal)
        book.facts[expiredShared.key] = expiredShared
        book.facts[manualShared.key] = manualShared

        // Add 25 auto facts + 2 manual facts -> auto facts should be capped to 20 (newest kept), manual facts untouched.
        for (i in 1..25) {
            val f = MemoryFact("主题$i", "内容$i", "原话$i", "对方", 100L + i, now - (30 - i) * 60_000L)
            book.facts[f.key] = f
        }
        val manualFact = MemoryFact("手动档案", "不能删", "手动", "对方", 9, now - 90L * 24 * 60 * 60_000L, manual = true)
        book.facts[manualFact.key] = manualFact

        book.compact(now, isGroup = false)

        assertFalse("Expired auto shared agreement should be pruned", expiredShared.key in book.facts)
        assertTrue("Manual shared agreement must be preserved", manualShared.key in book.facts)
        assertTrue("Manual personal fact must be preserved", manualFact.key in book.facts)
        val remainingAuto = book.facts.values.filter { !it.manual }
        assertEquals(MemoryBook.MAX_AUTO_PRIVATE_FACTS, remainingAuto.size)
        // Oldest 5 auto facts (主题1..主题5) should be evicted, newest 20 (主题6..主题25) kept.
        assertFalse(remainingAuto.any { it.topic == "主题1" })
        assertTrue(remainingAuto.any { it.topic == "主题25" })
    }

    @Test fun `OrderedJson splices fields immediately after anchor key preserving exact byte order`() {
        val base = OrderedJson().put("a", 1).put("contact_background", OrderedJson().put("text", "hi")).put("messages", listOf("x"))
        val extra = OrderedJson().put("contact_memory", listOf("m1"))
        val spliced = OrderedJson.spliceIntoJsonObject(base.toString(), "contact_background", extra)
        assertEquals("""{"a":1,"contact_background":{"text":"hi"},"contact_memory":["m1"],"messages":["x"]}""", spliced)
    }
}
