package dev.jev.wechatmood.reply

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReplyProtocolTest {
    private val settings = ReplySettings.fromInput("https://example.com", "key", "test-model")
    private val context = ReplyContext("a", listOf(ReplyMessage(1, "对方", 1700000000000, "周末想去哪？")))

    @Test fun `protocol includes evidence draft and user direction separately from instructions`() {
        val payload = ReplyProtocol.payload(settings, context, "想看电影", "自然一点", "资料")
        assertEquals("test-model", payload.getString("model"))
        assertFalse(payload.getBoolean("stream"))
        val messages = payload.getJSONArray("messages")
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        val input = JSONObject(messages.getJSONObject(1).getString("content"))
        assertEquals(false, input.opt("is_group"))
        assertEquals("想看电影", input.getString("draft"))
        assertEquals("自然一点", input.getString("direction"))
        assertTrue(input.getJSONObject("ambient").getString("local_time").isNotBlank())
        assertFalse(input.getJSONObject("ambient").has("my_nearby_weather"))
        assertEquals("对方", input.getJSONArray("messages").getJSONObject(0).getString("speaker"))
        assertTrue(input.getJSONArray("messages").getJSONObject(0).getString("time").contains("2023"))
    }

    @Test fun `group reply request distinguishes a selected message from other members talking to each other`() = runBlocking {
        val group = ReplyContext("example@chatroom", listOf(
            ReplyMessage(1, "小林", 1000, "@小陈 明天你带电脑吗？"),
            ReplyMessage(2, "小陈", 2000, "我带。"),
        ))
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(envelope("""{"replies":["收到"]}""")))
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "key", "model")
            ReplyHttpClient().generate(config, group, "", "", "", focusMessageId = 1)
            val request = server.takeRequest().body.readUtf8()
            val messages = JSONObject(request).getJSONArray("messages")
            val input = JSONObject(messages.getJSONObject(1).getString("content"))
            assertEquals(true, input.opt("is_group"))
            assertFalse(request.contains(group.talker))
            assertEquals("小林", input.getJSONObject("reply_target").getString("speaker"))
            assertEquals("小陈", input.getJSONArray("messages").getJSONObject(1).getString("speaker"))
            assertTrue(messages.getJSONObject(0).getString("content").contains("不要替别人回答"))
        }
    }

    @Test fun `valid structured reply parses but incomplete or refusal results fail closed`() {
        assertEquals("去看电影吧？", ReplyProtocol.parse(envelope("{\"reply\":\"去看电影吧？\",\"reason\":\"回应邀约\"}")).text)
        assertThrows(IllegalStateException::class.java) { ReplyProtocol.parse(envelope("", "stop")) }
        assertThrows(IllegalStateException::class.java) { ReplyProtocol.parse(envelope("半句话", "length")) }
        assertThrows(IllegalStateException::class.java) { ReplyProtocol.parse("{\"choices\":[]}") }
    }

    @Test fun `model sees whether evidence was expanded or limited to loaded page`() {
        for (source in ReplyContextSource.entries) {
            val payload = ReplyProtocol.payload(settings, context.copy(source = source), "", "", "")
            val evidence = JSONObject(payload.getJSONArray("messages").getJSONObject(1).getString("content"))
            assertEquals(source.name, evidence.getString("context_source"))
            assertEquals(source == ReplyContextSource.LOADED_PAGE, evidence.getBoolean("page_only"))
            assertFalse(evidence.getBoolean("media_included"))
        }
    }

    @Test fun `short messages stay ordered and are not alternatives or one merged reply`() {
        val result = ReplyProtocol.parse(envelope("""{"replies":[" 好呀 ","周六下午怎么样？"],"reason":"先回应再确认时间"}"""))
        assertEquals(listOf("好呀", "周六下午怎么样？"), result.parts)
        assertEquals("好呀\n周六下午怎么样？", result.text)
        assertEquals(listOf("好的"), ReplyProtocol.parse(envelope("""{"reply":"好的"}""")).parts)
    }

    @Test fun `malformed segments never fall back to a misleading partial reply`() {
        listOf("[]", "[\"\"]", "[\"好的\",null]", "[\"好的\",3]", "[{}]", "\"好的\"",
            org.json.JSONArray(List(7) { "好" }).toString(),
            org.json.JSONArray(listOf("字".repeat(4000), "字".repeat(4001))).toString()
        ).forEach { parts ->
            assertThrows(IllegalStateException::class.java) {
                ReplyProtocol.parse(envelope("""{"replies":$parts,"reply":"不要静默退回这条"}"""))
            }
        }
    }

    @Test fun `candidates retain individual bubbles but legacy newlines stay within one bubble`() {
        val result = ReplyProtocol.parse(envelope("""{"replies":[[" 收到 ","等我一下"],["行"],"上半句\n下半句"]}"""))
        assertEquals(listOf("收到\n等我一下", "行", "上半句\n下半句"), result.parts)
        assertEquals(listOf("收到", "等我一下"), result.bubbles(0))
        assertEquals(listOf("行"), result.bubbles(1))
        assertEquals(listOf("上半句\n下半句"), result.bubbles(2))
        for (bad in listOf("[[]]", """[["好", " "]]""", """[["好", 2]]""", """[[["好"]]]""")) {
            assertThrows(IllegalStateException::class.java) { ReplyProtocol.parse(envelope("""{"replies":$bad}""")) }
        }
    }

    @Test fun `a saved style and original chat turns are supplied together`() {
        fun own(id: Long, text: String, plain: Boolean = true) = ReplyMessage(id, "我", id * 1000, text, ownPlainText = plain)
        val page = context.copy(messages = listOf(ReplyMessage(1, "对方", 1000, "到了没"),
            own(2, "快了"), own(3, "楼下了"), ReplyMessage(4, "对方", 4000, "行不行"), own(5, "好"),
            own(6, "模型写的"), own(7, "引用里的", false)), personalStyle = "喜欢短句", generatedStyleTexts = setOf("模型写的"))
        val input = ReplyProtocol.evidence(page, "", "")
        val examples = input.getJSONArray("style_examples")
        assertEquals(2, examples.length())
        assertEquals("到了没", examples.getJSONObject(0).getString("incoming"))
        assertEquals(listOf("快了", "楼下了"), examples.getJSONObject(0).getJSONArray("my_bubbles").let { list ->
            (0 until list.length()).map(list::getString)
        })
        assertEquals("好", examples.getJSONObject(1).getJSONArray("my_bubbles").getString(0))
        assertFalse(examples.toString().contains("引用里的"))
        assertFalse(examples.toString().contains("模型写的"))
        // Personal style is sent once in system prompt to avoid duplicate input tokens in user JSON.
        assertFalse(input.has("personal_style"))
        assertTrue(ReplyProtocol.payload(settings, page, "", "", "")
            .getJSONArray("messages").getJSONObject(0).getString("content").contains("喜欢短句"))
    }

    @Test fun `http carries selected relationship and returns individual messages`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(envelope("""{"replies":["嗯好","你也早点休息"],"reason":"关心家人"}""")))
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "secret", "m")
            val result = ReplyHttpClient().generate(config, context, "", "别太正式", "家庭资料",
                relationship = ReplyRelationship.YOUNGER_SIBLING)
            assertEquals(listOf("嗯好", "你也早点休息"), result.parts)
            val messages = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages")
            val input = JSONObject(messages.getJSONObject(1).getString("content"))
            assertEquals("younger_sibling", input.getJSONObject("relationship").getString("id"))
            assertEquals("弟弟妹妹", input.getJSONObject("relationship").getString("label"))
            assertEquals(ReplyRelationship.YOUNGER_SIBLING.guidance, input.getJSONObject("relationship").getString("guidance"))
        }
    }

    @Test fun `http detects business errors and never returns raw sensitive service body`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(envelope("{\"reply\":\"好的\",\"reason\":\"确认\"}")))
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "secret", "m")
            val client = ReplyHttpClient()
            assertEquals("好的", client.generate(config, context, "", "", "").text)
            val request = server.takeRequest()
            assertEquals("/v1/chat/completions", request.path)
            assertEquals("Bearer secret", request.getHeader("Authorization"))
            server.enqueue(MockResponse().setResponseCode(401).setBody("secret 用户聊天"))
            val failure = runCatching { client.generate(config, context, "", "", "") }.exceptionOrNull()!!
            assertFalse(failure.message.orEmpty().contains("secret"))
            assertFalse(failure.message.orEmpty().contains("用户聊天"))
        }
    }

    @Test fun `personal style is promoted into system prompt with balanced temperature`() {
        val styled = context.copy(personalStyle = "句末不加句号，常说确实")
        val payload = ReplyProtocol.payload(settings, styled, "", "", "可选话术参考")
        val system = payload.getJSONArray("messages").getJSONObject(0).getString("content")
        val user = JSONObject(payload.getJSONArray("messages").getJSONObject(1).getString("content"))
        assertTrue(system.contains("句末不加句号，常说确实"))
        assertFalse(user.has("personal_style"))
        assertEquals("可选话术参考", user.getString("reference_knowledge"))
        assertEquals(0.7, payload.getDouble("temperature"), 0.001)
    }

    @Test fun `reply payload disables thinking for official endpoints without guessing custom gateways`() {
        val deepseek = ReplySettings.fromInput("https://api.deepseek.com/v1", "secret", "deepseek-chat")
        val dsPayload = ReplyProtocol.payload(deepseek, context, "", "", "")
        assertEquals("disabled", dsPayload.getJSONObject("thinking").getString("type"))
        assertEquals("json_object", dsPayload.getJSONObject("response_format").getString("type"))

        val customPayload = ReplyProtocol.payload(settings, context, "", "", "")
        assertFalse(customPayload.has("thinking"))
        assertFalse(customPayload.has("response_format"))
    }

    @Test fun `knowledge selector skips irrelevant small talk and matches recent context within tight budget`() {
        val longKnowledge = buildString {
            append("## 通用原则\n").append("不要照抄话术。".repeat(40)).append("\n\n")
            append("## 职场沟通\n").append("甲方需求变更和排期确认时先对齐边界与交付时间。".repeat(30)).append("\n\n")
            append("## 约会看展\n").append("周末约看摄影展和咖啡馆散步可以留出轻松转场空间。".repeat(30)).append("\n\n")
            append("## 礼物准备\n").append("挑生日礼物重在呼应平时提过的细节。".repeat(30))
        }
        assertTrue(longKnowledge.length > 1_600)
        assertEquals("", ReplyKnowledgeSelector.select(longKnowledge, "吃了吗 晚安"))

        val oldHistory = "甲方排期需求变更\n" + "嗯嗯好的。".repeat(900)
        val recentChat = "\n周末想去摄影展和咖啡馆"
        val picked = ReplyKnowledgeSelector.select(longKnowledge, oldHistory + recentChat)
        assertTrue(picked.contains("约会看展"))
        assertFalse(picked.contains("职场沟通"))
        assertTrue(picked.length <= 1_600)
    }

    private fun envelope(content: String, finish: String = "stop") = JSONObject().put("choices", org.json.JSONArray().put(
        JSONObject().put("finish_reason", finish).put("message", JSONObject().put("content", content)))).toString()
}
