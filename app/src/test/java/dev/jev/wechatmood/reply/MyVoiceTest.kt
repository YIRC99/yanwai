package dev.jev.wechatmood.reply

import org.junit.Assert.*
import org.junit.Test

class MyVoiceTest {
    @Test fun delayedResultsCannotRestoreDeletedProfilesOrReplaceNewerTasks() {
        val first = MyVoice(active = "已保存").submit(listOf("好嘞"), "service", "model")
        val second = first.submit(listOf("那就这样哈"), "service", "model")
        assertEquals(second, second.finish(first.ticket, Result.success("过期")))
        assertEquals(MyVoice(), MyVoice().finish(second.ticket, Result.success("已清除")))
        val ready = second.finish(second.ticket, Result.success("句尾会加哈"))
        assertEquals("句尾会加哈", ready.active)
        assertEquals("", ready.draft)
        val next = ready.submit(listOf("明天见"), "service", "model")
        val failed = next.finish(next.ticket, Result.failure(IllegalStateException("网络异常")))
        assertEquals(ready.draft, failed.draft)
        assertEquals(ready.active, failed.active)
        assertEquals("网络异常", failed.error)
        assertTrue(failed.submit(next.samples, "service", "model").ticket.isNotEmpty())
    }

    @Test fun accountIsolationRequiresBothCallerAndVerifiedAccount() {
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        assertNotEquals(MyVoice.accountKey(1, a), MyVoice.accountKey(2, a))
        assertNotEquals(MyVoice.accountKey(1, a), MyVoice.accountKey(1, b))
        assertTrue(runCatching { MyVoice.accountKey(1, null) }.isFailure)
    }

    @Test fun collectedSamplesIgnoreOthersQuotesAndTruncatedText() {
        fun row(type: Int, sent: Int, text: String, id: Long) =
            dev.jev.wechatmood.hook.MessageMetadata(type, sent, text, "friend", id, id)
        val messages = ReplyContext.collect("friend", listOf(row(1, 1, "好嘞我到啦", 1),
            row(1, 0, "到哪里啦", 2), row(49, 1, "<msg>转发</msg>", 3))).messages
        assertEquals(listOf("好嘞我到啦"), MyVoice.choices(messages) { false })
        val cut = ReplyContext.collect("friend", listOf(row(1, 1, "x".repeat(600), 1),
            row(1, 0, "y".repeat(11990), 2))).messages
        assertTrue(MyVoice.choices(cut) { false }.isEmpty())
    }
    @Test fun pickingUsesOnlyCompleteOwnPlainTextAndExcludesKnownCandidates() {
        val own = ReplyMessage(1, "我", 0, "等你回来一起吃呀", ownPlainText = true)
        val other = own.copy(id = 2, speaker = "对方")
        val quote = own.copy(id = 3, text = "【引用】别人的原话", ownPlainText = false)
        val generated = own.copy(id = 4, text = "这段是我刚才采纳的模型回复")
        assertEquals(listOf(own.text), MyVoice.choices(listOf(own, other, quote, generated, own)) { it == generated.text })
    }

    @Test fun laterChatsExtendOneProfileAndDuplicateSubmissionsAreIdempotent() {
        val first = MyVoice().submit(listOf("好呀", "回来一起吃"), "service", "model")
        val second = first.copy(active = "多用短句").submit(listOf("好呀", "我到啦"), "service", "model")
        assertEquals(listOf("好呀", "回来一起吃", "我到啦"), second.samples)
        assertEquals("多用短句", second.active)
        assertEquals(second, second.submit(listOf("我到啦"), "service", "model"))
        assertEquals(second, MyVoice.decode(second.encode()))
    }

    @Test fun replyUsesSavedStyleAndLearningRequestContainsOnlyChosenWords() {
        val config = ReplySettings.fromInput("https://example.com", "key", "model")
        val page = ReplyContext("contact", listOf(ReplyMessage(1, "对方", 0, "周五去吗")))
        val payload = ReplyProtocol.payload(config, page.copy(personalStyle = "习惯用短句"), "", "", "")
        assertTrue(payload.getJSONArray("messages").getJSONObject(0).getString("content").contains("习惯用短句"))
        assertFalse(org.json.JSONObject(payload.getJSONArray("messages").getJSONObject(1).getString("content")).has("personal_style"))
        assertFalse(ReplyProtocol.evidence(page, "", "").has("personal_style"))
        val messages = MyVoice.request(config, listOf("好呀")).getJSONArray("messages")
        val data = org.json.JSONObject(messages.getJSONObject(1).getString("content"))
        assertEquals(listOf("好呀"), data.getJSONArray("conversation").let { rows ->
            (0 until rows.length()).map { rows.getJSONObject(it).getString("text") }
        })
    }

    @Test fun learningResponseImmediatelyAppliesToTheNormalReplyRequest() = kotlinx.coroutines.runBlocking {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.start()
        try {
            fun respond(content: String) {
                val choice = org.json.JSONObject().put("finish_reason", "stop")
                    .put("message", org.json.JSONObject().put("content", content))
                val body = org.json.JSONObject().put("choices", org.json.JSONArray().put(choice))
                server.enqueue(okhttp3.mockwebserver.MockResponse().setBody(body.toString()))
            }
            val settings = ReplySettings.fromInput(server.url("/").toString(), "test", "test-model")
            val task = MyVoice().submit(listOf("回头碰个面呀"), settings.endpoint, settings.model)
            respond("""{"style":"常用短句，句尾带呀"}""")
            val client = ReplyHttpClient()
            val summary = client.request(settings, MyVoice.request(settings, task.samples), MyVoice::parse)
            val saved = task.finish(task.ticket, Result.success(summary))
            assertEquals(summary, saved.active)
            val current = ReplyContext("new-chat", listOf(ReplyMessage(2, "对方", 1, "今天忙吗")), personalStyle = saved.active)
            respond("""{"replies":["还好呀","刚忙完"],"reason":"自然接话"}""")
            client.generate(settings, current, "", "", "")
            server.takeRequest()
            val replyBody = server.takeRequest().body.readUtf8()
            assertTrue(replyBody.contains("常用短句，句尾带呀"))
            assertFalse(replyBody.contains("回头碰个面呀"))
        } finally { server.shutdown() }
    }
}
