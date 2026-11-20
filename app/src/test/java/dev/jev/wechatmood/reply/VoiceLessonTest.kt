package dev.jev.wechatmood.reply

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceLessonTest {
    private val config = ReplySettings.fromInput("https://example.com", "key", "model")
    private val page = ReplyContext("friend", listOf(
        ReplyMessage(1, "对方", 1, "忙完了吗"),
        ReplyMessage(2, "我", 2, "刚好忙完呀", ownPlainText = true),
        ReplyMessage(3, "我", 3, "这是模型填入的文字", ownPlainText = true)), requestedMessages = 10)

    @Test fun oneTaskIncludesBothSidesInOrderAndLabelsGeneratedRepliesAsContext() {
        val lesson = VoiceLesson.create(page, config) { it.startsWith("这是模型") }
        val input = JSONObject(lesson.request(config, "偏爱短句").getJSONArray("messages").getJSONObject(1).getString("content"))
        val turns = input.getJSONArray("conversation")
        assertEquals(3, turns.length())
        assertEquals("忙完了吗", turns.getJSONObject(0).getString("text"))
        assertEquals("对方", turns.getJSONObject(0).getString("speaker"))
        assertEquals("我", turns.getJSONObject(1).getString("speaker"))
        assertEquals("我（AI候选）", turns.getJSONObject(2).getString("speaker"))
        assertEquals("偏爱短句", input.getString("prior_style"))
        assertEquals(10, lesson.limit)
    }

    @Test fun queuedLessonsSurviveRestartAndKeepEachResultWithoutRetainingCompletedChatText() {
        val first = VoiceLesson.create(page, config) { false }
        val second = VoiceLesson.create(page, config) { false }
        val previous = MyVoice(active = "现用口吻")
        val queued = previous.enqueue(first).enqueue(second).enqueue(first)
        assertEquals(2, queued.lessons.size)
        val recovered = MyVoice.decode(queued.encode())
        val success = recovered.finishLesson(first.id, Result.success("习惯说呀"))
        assertEquals(second.id, success.nextLesson?.id)
        val finished = success.finishLesson(second.id, Result.failure(IllegalStateException("额度不足")))
        assertNull(finished.nextLesson)
        assertEquals("习惯说呀", finished.lessons.first().summary)
        assertEquals("额度不足", finished.lessons.last().error)
        assertEquals(previous.active, finished.active)
        assertFalse(finished.encode().contains("刚好忙完呀"))
        assertEquals(finished, MyVoice.decode(finished.encode()))
    }

    @Test fun oldProfileWithoutHistoryKeepsItsActivePrompt() {
        val old = JSONObject(MyVoice(active = "短句").encode()).also { it.remove("lessons") }
        assertEquals("短句", MyVoice.decode(old.toString()).active)
        assertTrue(MyVoice.decode(old.toString()).lessons.isEmpty())
    }

    @Test fun configuredCountUsesTheLatestTurnsAndKeepsLongReplies() {
        val longReply = "呀".repeat(501)
        val recent = page.copy(requestedMessages = 2, messages = page.messages +
            ReplyMessage(4, "我", 4, longReply, ownPlainText = true))
        val lesson = VoiceLesson.create(recent, config) { false }
        assertEquals(listOf("这是模型填入的文字", longReply), lesson.turns.map { it.text })
        assertEquals(2, lesson.count)
    }

    @Test fun conversationReachesTheLearningModelAndItsPromptCanBeUsedInAnotherChat() = kotlinx.coroutines.runBlocking {
        okhttp3.mockwebserver.MockWebServer().use { server ->
            fun response(content: String) = okhttp3.mockwebserver.MockResponse().setBody(
                JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("finish_reason", "stop")
                    .put("message", JSONObject().put("content", content)))).toString())
            server.enqueue(response("""{"style":"接问句时先回答，用呀结尾"}"""))
            server.enqueue(response("""{"replies":["刚到呀"],"reason":"简短回答"}"""))
            val local = ReplySettings.fromInput(server.url("/v1").toString(), "test", "test-model")
            val lesson = VoiceLesson.create(page, local) { false }
            val client = ReplyHttpClient()
            val learned = client.request(local, lesson.request(local, ""), MyVoice::parse)
            val history = MyVoice().enqueue(lesson).finishLesson(lesson.id, Result.success(learned))
            val outgoing = ReplyContext("another-contact", listOf(ReplyMessage(1, "对方", 1, "到了吗")),
                personalStyle = history.lessons.single().summary)
            client.generate(local, outgoing, "", "", "")
            val submitted = server.takeRequest().body.readUtf8()
            assertTrue(submitted.contains("忙完了吗") && submitted.contains("刚好忙完呀"))
            val applied = server.takeRequest().body.readUtf8()
            assertTrue(applied.contains("接问句时先回答，用呀结尾"))
            assertFalse(applied.contains("忙完了吗"))
        }
    }
}
