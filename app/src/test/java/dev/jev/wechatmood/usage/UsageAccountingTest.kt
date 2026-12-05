package dev.jev.wechatmood.usage

import dev.jev.wechatmood.analysis.JevHttpClient
import dev.jev.wechatmood.core.ApiSettings
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.ReplySettings
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.sql.DriverManager

class UsageAccountingTest {
    private val chat = ReplyContext("example", listOf(ReplyMessage(1, "对方", 1, "好久不见")))
    private val answer = """{"choices":[{"message":{"content":"{\"replies\":[\"你好\"],\"reason\":\"\"}"},"finish_reason":"stop"}]}"""

    @Test fun `stream retry records both generations once even with repeated and empty choices frames`() = runBlocking {
        MockWebServer().use { server ->
            fun stream(finish: String, usage: String): MockResponse {
                val piece = JSONObject(answer).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
                val data = """{"choices":[{"delta":$piece,"finish_reason":"$finish"}]}"""
                val counter = """{"choices":[],"usage":$usage}"""
                return MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody("data: $data\n\ndata: $counter\n\ndata: $counter\n\ndata: [DONE]\n\n")
            }
            server.enqueue(stream("length", """{"prompt_tokens":100,"completion_tokens":10,"prompt_tokens_details":{"cached_tokens":60}}"""))
            server.enqueue(stream("stop", """{"prompt_cache_hit_tokens":90,"prompt_cache_miss_tokens":10,"completion_tokens":20}"""))
            val events = mutableListOf<Pair<String, TokenUsage>>()
            val client = ReplyHttpClient(recordUsage = { model, usage -> events.add(model to usage) })
            val settings = ReplySettings.fromInput(server.url("/v1").toString(), "test", "example")
            assertEquals("你好", client.generate(settings, chat, "", "", "").text)
            assertEquals(listOf("example" to TokenUsage(100, 10, 60), "example" to TokenUsage(100, 20, 90)), events)
            assertEquals(230L, events.sumOf { it.second.total!! })
            assertTrue(JSONObject(server.takeRequest().body.readUtf8()).getJSONObject("stream_options").getBoolean("include_usage"))
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun `unsupported streaming options fall back once and missing usage remains unknown`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"param":"stream_options","message":"unsupported field"}}"""))
            server.enqueue(MockResponse().setBody(answer))
            val events = mutableListOf<TokenUsage>()
            val client = ReplyHttpClient(recordUsage = { _, usage -> events.add(usage) })
            val settings = ReplySettings.fromInput(server.url("/v1").toString(), "test", "example")
            assertEquals("你好", client.generate(settings, chat, "", "", "").text)
            assertEquals(listOf(TokenUsage()), events)
            server.takeRequest()
            val fallback = JSONObject(server.takeRequest().body.readUtf8())
            assertTrue(fallback.getBoolean("stream"))
            assertFalse(fallback.has("stream_options"))
        }
    }

    @Test fun `both whole response paths preserve usage even if output parsing fails`() = runBlocking {
        MockWebServer().use { server ->
            val usage = """{"input_tokens":80,"output_tokens":4,"input_tokens_details":{"cached_tokens":0},"total_tokens":84}"""
            val body = """{"usage":$usage}"""
            repeat(3) { server.enqueue(MockResponse().setBody(body)) }
            val events = mutableListOf<TokenUsage>()
            val sink = { _: String, tokens: TokenUsage -> events.add(tokens); Unit }
            val reply = ReplyHttpClient(recordUsage = sink)
            val settings = ReplySettings.fromInput(server.url("/v1").toString(), "test", "example")
            assertTrue(runCatching { reply.generate(settings, chat, "", "", "") }.isFailure)
            val jev = JevHttpClient(recordUsage = sink)
            val api = ApiSettings.fromInput(server.url("/jev").toString(), "test", "custom", "example")
            assertEquals(body, jev.exchange(JSONObject(), api))
            assertEquals(body, jev.exchangeSuspending(JSONObject(), api))
            assertEquals(List(3) { TokenUsage(80, 4, 0, 84) }, events)
        }
    }

    @Test fun `panel SQL aggregates known counters and weights the rate using only paired inputs`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { it.execute(UsageSql.CREATE) }
            fun record(id: String, at: Long, input: Long?, output: Long?, cached: Long?, total: Long?) {
                db.prepareStatement(UsageSql.INSERT).use { stmt ->
                    listOf(id, at, "model", input, output, cached, total, "UNKNOWN", "", "未分类", "")
                        .forEachIndexed { i, v -> stmt.setObject(i + 1, v) }
                    stmt.executeUpdate()
                }
            }
            record("old", 1, 1000, 100, 1000, 1100)
            record("a", 2, 100, 10, 80, 110)
            record("a", 2, 100, 10, 80, 110) // Same receipt replayed after a lost acknowledgement.
            record("b", 3, 300, 90, 0, 390)
            record("missing-cache", 4, 100, 25, null, 125)
            record("total-only", 5, null, null, null, 10)
            record("unknown", 6, null, null, null, null)
            val where = UsageSql.where(UsageFilter())
            db.prepareStatement(UsageSql.SUMMARY + where).use { stmt ->
                stmt.setLong(1, 2)
                stmt.setLong(2, 7)
                stmt.executeQuery().use { result ->
                    assertTrue(result.next())
                    assertEquals(listOf(5L, 635L, 500L, 125L, 80L, 4L, 3L, 3L, 2L, 80L, 400L),
                        (1..11).map(result::getLong))
                }
                stmt.setLong(1, 6)
                stmt.executeQuery().use { result ->
                    assertTrue(result.next())
                    assertEquals(1, result.getInt(1))
                    assertNull(result.getObject(2))
                    assertNull(result.getObject(5))
                }
            }
            db.prepareStatement(UsageSql.FIELDS + where + UsageSql.RECENT_ORDER).use { stmt ->
                stmt.setLong(1, 2)
                stmt.setLong(2, 7)
                stmt.executeQuery().use { result ->
                    assertEquals(listOf("unknown", "total-only", "missing-cache", "b", "a"),
                        buildList { while (result.next()) add(result.getString("id")) })
                }
            }
        }
    }
}
