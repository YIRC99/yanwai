package dev.jev.wechatmood.reply

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PersonalReplyFlowTest {
    @Test fun realRequestPreservesAuthoredRhythmAndSelectedBubbleThroughAReopen() = runBlocking {
        MockWebServer().use { server ->
            val response = JSONObject().put("replies", JSONArray()
                .put(JSONArray().put("出门了"))
                .put(JSONArray().put("刚走").put("楼下等你"))).put("reason", "回答进度")
            val choice = JSONObject().put("finish_reason", "stop")
                .put("message", JSONObject().put("content", response.toString()))
            server.enqueue(MockResponse().setBody(JSONObject().put("choices", JSONArray().put(choice)).toString()))
            val now = System.currentTimeMillis()
            val turns = listOf(ReplyMessage(1, "对方", now - 6000, "到哪了"),
                ReplyMessage(2, "我", now - 5000, "快了", ownPlainText = true),
                ReplyMessage(3, "我", now - 4500, "楼下见", ownPlainText = true),
                ReplyMessage(4, "对方", now - 1000, "出门了吗"))
            val page = ReplyContext("chat", turns, personalStyle = "答进度很短，有具体安排时再补一条",
                ambient = ReplyAmbient("上海市", now, NearbyWeather(now, 18.0, 61)))
            val settings = ReplySettings.fromInput(server.url("/v1").toString(), "test", "test")
            val suggestion = ReplyHttpClient().generate(settings, page, "", "", "")
            val request = JSONObject(server.takeRequest().body.readUtf8())
            val system = request.getJSONArray("messages").getJSONObject(0).getString("content")
            val input = JSONObject(request.getJSONArray("messages").getJSONObject(1).getString("content"))
            assertTrue(system.contains(page.personalStyle))
            assertFalse(input.has("personal_style"))
            assertEquals(listOf("快了", "楼下见"), input.getJSONArray("style_examples").getJSONObject(0)
                .getJSONArray("my_bubbles").let { (0 until it.length()).map(it::getString) })
            assertEquals("上海市", input.getJSONObject("ambient").getString("my_approximate_city"))
            val drawer = ReplyComposition()
            assertTrue(drawer.accept(page, suggestion, "", null, drawer.relationship))
            assertEquals("出门了", drawer.selectedText)
            drawer.select(1)
            assertEquals("刚走", drawer.selectedText)
            drawer.markFilled(4)
            val reopened = ReplyComposition(drawer.result)
            val sent = ReplyMessage(5, "我", now + 1000, "刚走", ownPlainText = true)
            reopened.resumeBubbles(page.copy(messages = turns + sent, latestLoadedId = 5), "")
            assertEquals("楼下等你", reopened.selectedText)
        }
    }
}
