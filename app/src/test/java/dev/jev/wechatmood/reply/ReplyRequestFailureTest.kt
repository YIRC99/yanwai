package dev.jev.wechatmood.reply

import kotlinx.coroutines.runBlocking
import dev.jev.wechatmood.core.HttpClients
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class ReplyRequestFailureTest {
    private val imagePayload = JSONObject("""{"messages":[{"role":"user","content":[{"type":"text","text":"{}"},{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,AA=="}}]}]}""")
    private val client = ReplyHttpClient(HttpClients.shared.newBuilder().callTimeout(2, TimeUnit.SECONDS).build())

    @Test fun onlyAnExplicitCapabilityErrorCanDiscardImages() = runBlocking {
        MockWebServer().use { server ->
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "test-key", "test-model")
            var skipped = 0
            for ((status, code, expected) in listOf(
                Triple(401, "invalid_api_key", ReplyFailureKind.AUTH),
                Triple(402, "", ReplyFailureKind.QUOTA),
                Triple(429, "insufficient_quota", ReplyFailureKind.QUOTA),
                Triple(429, "rate_limit_exceeded", ReplyFailureKind.RATE_LIMIT),
                Triple(400, "context_length_exceeded", ReplyFailureKind.CONTEXT_LIMIT),
                Triple(400, "invalid_image_url", ReplyFailureKind.BAD_REQUEST),
                Triple(422, "", ReplyFailureKind.BAD_REQUEST),
                Triple(503, "", ReplyFailureKind.SERVICE)
            )) {
                server.enqueue(MockResponse().setResponseCode(status).setBody(
                    """{"error":{"code":"$code","message":"private test marker"}}"""))
                val before = server.requestCount
                val failure = runCatching { client.request(config, imagePayload, ReplyProtocol::parse,
                    onImagesSkipped = { skipped++ }) }.exceptionOrNull() as ReplyRequestFailure
                assertEquals(expected, failure.kind)
                assertEquals(status, failure.httpStatus)
                assertFalse(failure.message.orEmpty().contains("private test marker"))
                assertEquals(before + 1, server.requestCount)
                assertEquals(0, skipped)
            }
            server.enqueue(MockResponse().setResponseCode(400)
                .setBody("""{"error":{"message":"This model only supports text input."}}"""))
            server.enqueue(MockResponse().setBody("ok"))
            assertEquals("ok", client.request(config, imagePayload, { it }, onImagesSkipped = { skipped++ }))
            assertEquals(1, skipped)
        }
    }

    @Test fun networkAndMalformedModelOutputHaveDifferentSafeFailures() = runBlocking {
        MockWebServer().use { server ->
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "test-key", "test-model")
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
            val network = runCatching { client.request(config, imagePayload, ReplyProtocol::parse) }.exceptionOrNull()
            assertEquals(ReplyFailureKind.NETWORK, (network as ReplyRequestFailure).kind)
            server.enqueue(MockResponse().setBody("private test marker"))
            val malformed = runCatching { client.request(config, imagePayload, ReplyProtocol::parse) }.exceptionOrNull()
            assertEquals(ReplyFailureKind.MODEL_OUTPUT, (malformed as ReplyRequestFailure).kind)
            assertFalse(malformed.message.orEmpty().contains("private test marker"))
        }
    }

    @Test fun retriesOnlyActualTruncationAndNeverEchoesAnUnknownFinishReason() = runBlocking {
        MockWebServer().use { server ->
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "test-key", "test-model")
            fun response(reason: String) = MockResponse().setBody(
                """{"choices":[{"finish_reason":"$reason","message":{"content":"{\"reply\":\"OK\"}"}}]}""")
            server.enqueue(response("length"))
            server.enqueue(response("stop"))
            assertEquals("OK", client.request(config, imagePayload, ReplyProtocol::parse).text)
            server.takeRequest()
            val retry = JSONObject(server.takeRequest().body.readUtf8())
            assertTrue(retry.getInt("max_tokens") >= 2400)
            assertEquals(2, retry.getJSONArray("messages").getJSONObject(0).getJSONArray("content").length())
            server.enqueue(response("private test marker"))
            val error = runCatching { client.request(config, imagePayload, ReplyProtocol::parse) }.exceptionOrNull()
            assertEquals(ReplyFailureKind.MODEL_OUTPUT, (error as ReplyRequestFailure).kind)
            assertFalse(error.message.orEmpty().contains("private test marker"))
            assertEquals(3, server.requestCount)
        }
    }
}
