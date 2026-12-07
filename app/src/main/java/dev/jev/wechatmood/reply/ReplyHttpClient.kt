package dev.jev.wechatmood.reply

import dev.jev.wechatmood.core.HttpClients
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.usage.TokenUsage
import dev.jev.wechatmood.usage.UsageScope
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

class ReplyHttpClient(private val client: Call.Factory = HttpClients.shared.newBuilder()
    .connectTimeout(15, TimeUnit.SECONDS).writeTimeout(30, TimeUnit.SECONDS)
    .readTimeout(90, TimeUnit.SECONDS).callTimeout(120, TimeUnit.SECONDS).build(),
    private val memory: dev.jev.wechatmood.memory.MemoryTurn? = null,
    private val recordUsage: (String, TokenUsage) -> Unit = UsageScope.app("模型检测").recorder(),
    private val sessionCache: ReplyConversationCache? = null) {
    suspend fun generate(settings: ReplySettings, context: ReplyContext, draft: String, direction: String,
        knowledge: String, previous: String = "", focusMessageId: Long? = null,
        relationship: ReplyRelationship = ReplyRelationship.UNSPECIFIED, customRelationship: String = "",
        onPartial: ((String) -> Unit)? = null): ReplySuggestion {
        check(settings.isConfigured) { "请先在言外的「回复建议」中保存地址、API Key 和模型名" }
        val cache = sessionCache
        val key = cache?.keyFor(settings, "reply", context, relationship, customRelationship, memory)
        val continuation = if (cache != null && key != null) {
            cache.tryContinuation(key, settings, context, stream = true, maxTokens = 1200, buildFollowUp = { added ->
                ReplyProtocol.followUpUserContent(added, context, draft, direction, knowledge, focusMessageId)
            })
        } else null
        if (continuation != null && cache != null && key != null) {
            try {
                var assistantContent = ""
                val result = request(settings, continuation.payload, { body ->
                    val parsed = ReplyProtocol.parse(body)
                    assistantContent = runCatching { ReplyProtocol.responseObject(body).toString() }.getOrDefault("")
                    parsed
                }, onPartial = onPartial, decorateMemory = false)
                cache.recordContinuation(key, continuation, assistantContent)
                return result
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                cache.invalidate(key)
            }
        }
        val payload = ReplyProtocol.payload(settings, context, draft, direction, knowledge, previous, focusMessageId,
            relationship, customRelationship, stream = true)
        var assistantContent = ""
        val result = request(settings, payload, { body ->
            val parsed = ReplyProtocol.parse(body)
            assistantContent = runCatching { ReplyProtocol.responseObject(body).toString() }.getOrDefault("")
            parsed
        }, onPartial = onPartial)
        if (cache != null && key != null) cache.recordInitial(key, payload, context, assistantContent)
        return result
    }

    suspend fun findTopics(settings: ReplySettings, context: ReplyContext, draft: String, notes: String,
        knowledge: String, relationship: ReplyRelationship, time: TopicTimeContext,
        previous: List<TopicSuggestion> = emptyList(), customRelationship: String = ""): List<TopicSuggestion> {
        check(settings.isConfigured) { "请先配置回复模型" }
        val cache = sessionCache
        val key = cache?.keyFor(settings, "topics", context, relationship, customRelationship, memory)
        val continuation = if (cache != null && key != null) {
            cache.tryContinuation(key, settings, context, stream = false, maxTokens = 1400, buildFollowUp = { added ->
                TopicProtocol.followUpUserContent(added, context, draft, notes, knowledge, time)
            })
        } else null
        if (continuation != null && cache != null && key != null) {
            try {
                var assistantContent = ""
                val result = request(settings, continuation.payload, { body ->
                    val parsed = TopicProtocol.parse(body)
                    assistantContent = runCatching { ReplyProtocol.responseObject(body).toString() }.getOrDefault("")
                    parsed
                }, decorateMemory = false)
                cache.recordContinuation(key, continuation, assistantContent)
                return result
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                cache.invalidate(key)
            }
        }
        val payload = TopicProtocol.payload(settings, context, draft, notes, knowledge, relationship, time, previous, customRelationship)
        var assistantContent = ""
        val result = request(settings, payload, { body ->
            val parsed = TopicProtocol.parse(body)
            assistantContent = runCatching { ReplyProtocol.responseObject(body).toString() }.getOrDefault("")
            parsed
        })
        if (cache != null && key != null) cache.recordInitial(key, payload, context, assistantContent)
        return result
    }

    internal suspend fun <T> request(settings: ReplySettings, payload: JSONObject, parse: (String) -> T,
        onPartial: ((String) -> Unit)? = null, onImagesSkipped: (() -> Unit)? = null,
        retryOnTruncated: Boolean = true, decorateMemory: Boolean = true): T {
        if (decorateMemory) memory?.decorate(payload)
        var current = if (payload.optBoolean("stream")) JSONObject(payload.toString())
            .put("stream_options", JSONObject().put("include_usage", true)) else payload
        var raisedOutputLimit = false
        while (true) {
            try {
                return once(settings, current, parse, onPartial)
            } catch (failure: ReplyRequestFailure) {
                when {
                    failure.rejectsStreamOptions && current.has("stream_options") -> {
                        current = JSONObject(current.toString()).apply { remove("stream_options") }
                    }
                    failure.kind == ReplyFailureKind.TRUNCATED && retryOnTruncated && !raisedOutputLimit -> {
                        raisedOutputLimit = true
                        current = JSONObject(current.toString()).put("max_tokens", maxOf(2400, current.optInt("max_tokens") * 2))
                    }
                    failure.kind == ReplyFailureKind.IMAGE_UNSUPPORTED && hasImage(current) -> {
                        current = withoutImage(current)
                        MoodLog.w("REPLY_FALLBACK_TEXT ${failure.diagnostic}")
                        onImagesSkipped?.invoke()
                    }
                    else -> throw failure
                }
            }
        }
    }

    private fun hasImage(payload: JSONObject): Boolean {
        val messages = payload.optJSONArray("messages") ?: return false
        for (index in 0 until messages.length()) {
            val content = messages.optJSONObject(index)?.optJSONArray("content") ?: continue
            for (part in 0 until content.length()) {
                if (content.optJSONObject(part)?.optString("type") == "image_url") return true
            }
        }
        return false
    }

    /** 把多模态 user 消息还原成纯文本，作为不支持图片时的兜底。 */
    private fun withoutImage(payload: JSONObject): JSONObject {
        val copy = JSONObject(payload.toString())
        val messages = copy.optJSONArray("messages") ?: return copy
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            val content = message.optJSONArray("content") ?: continue
            val text = (0 until content.length()).mapNotNull { part ->
                content.optJSONObject(part)?.takeIf { it.optString("type") == "text" }?.optString("text")?.let { text ->
                    val evidence = runCatching { JSONObject(text) }.getOrNull()
                    if (evidence == null || (!evidence.has("media_included") && !evidence.has("image_message_ids"))) text
                    else evidence.apply {
                        if (has("media_included")) put("media_included", false)
                        remove("image_message_ids")
                    }.toString()
                }
            }.joinToString("\n")
            message.put("content", text)
        }
        return copy
    }

    private suspend fun <T> once(settings: ReplySettings, payload: JSONObject, parse: (String) -> T,
        onPartial: ((String) -> Unit)?): T =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(Request.Builder().url(settings.endpoint).header("Authorization", "Bearer ${settings.apiKey}")
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(ReplyRequestFailure(ReplyFailureKind.NETWORK))
                }
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use { reply ->
                            if (!reply.isSuccessful) {
                                val envelope = runCatching { JSONObject(reply.peekBody(8192).string()) }.getOrNull()
                                envelope?.optJSONObject("usage")?.let { recordUsage(settings.model, TokenUsage().update(it)) }
                                throw ReplyRequestFailure.service(reply.code, envelope?.optJSONObject("error"))
                            }
                            var usage = TokenUsage()
                            try {
                                val body = reply.body ?: throw ReplyRequestFailure(ReplyFailureKind.MODEL_OUTPUT)
                                val streaming = payload.optBoolean("stream") && body.contentType()?.toString()?.contains("event-stream") == true
                                if (streaming) streamBody(body, onPartial) { usage = usage.update(it) } else {
                                    MoodLog.i("REPLY_STREAM off")
                                    readWhole(body).also { raw ->
                                        usage = usage.update(runCatching { JSONObject(raw).optJSONObject("usage") }.getOrNull())
                                    }
                                }
                            } finally {
                                recordUsage(settings.model, usage)
                            }
                        }.let(parse)
                    }.recoverCatching { error ->
                        throw when (error) {
                            is ReplyRequestFailure -> error
                            is IOException -> ReplyRequestFailure(ReplyFailureKind.NETWORK)
                            else -> ReplyRequestFailure(ReplyFailureKind.MODEL_OUTPUT)
                        }
                    }
                    if (continuation.isActive) continuation.resumeWith(result)
                }
            })
        }

    private fun readWhole(body: ResponseBody): String {
        val source = body.source()
        source.request(1024 * 1024L + 1)
        if (source.buffer.size > 1024 * 1024L) throw ReplyRequestFailure(ReplyFailureKind.MODEL_OUTPUT)
        return source.readUtf8()
    }

    /**
     * SSE 逐段读取。第一组的第一个气泡一旦完整就先回调给界面，不必等整组 3–5 条都生成完。
     * 返回体拼成普通 Chat Completions 响应，复用 [ReplyProtocol.parse] 与截断判断。
     */
    private fun streamBody(body: ResponseBody, onPartial: ((String) -> Unit)?, onUsage: (JSONObject) -> Unit): String {
        val source = body.source()
        val content = StringBuilder()
        var finishReason: String? = null
        var done = false
        var emitted = false
        var size = 0L
        val startedAt = System.currentTimeMillis()
        var firstAt = 0L
        while (true) {
            val line = source.readUtf8Line() ?: break
            size += line.length
            if (size > 1024 * 1024L) throw ReplyRequestFailure(ReplyFailureKind.MODEL_OUTPUT)
            if (!line.startsWith("data:")) continue
            val data = line.substring(5).trim()
            if (data == "[DONE]") { done = true; break }
            if (data.isEmpty()) continue
            val json = runCatching { JSONObject(data) }.getOrNull() ?: continue
            json.optJSONObject("usage")?.let(onUsage)
            if (!json.isNull("error")) throw ReplyRequestFailure.service(null, json.optJSONObject("error"))
            val choices = json.optJSONArray("choices") ?: continue
            if (choices.length() == 0) continue
            val choice = choices.optJSONObject(0) ?: continue
            if (!choice.isNull("finish_reason")) finishReason = choice.optString("finish_reason")
            val delta = choice.optJSONObject("delta") ?: choice.optJSONObject("message")
            if (delta != null && !delta.isNull("refusal") && delta.optString("refusal").isNotBlank())
                throw ReplyRequestFailure(ReplyFailureKind.MODEL_OUTPUT)
            val piece = delta?.opt("content") as? String ?: continue
            if (piece.isEmpty()) continue
            if (firstAt == 0L) firstAt = System.currentTimeMillis()
            content.append(piece)
            if (!emitted) {
                firstReply(content)?.let { partial ->
                    emitted = true
                    runCatching { onPartial?.invoke(partial) }
                }
            }
        }
        if (finishReason == "length") throw ReplyRequestFailure(ReplyFailureKind.TRUNCATED)
        if (content.isEmpty() || (finishReason == null && !done) || (finishReason != null && finishReason != "stop"))
            throw ReplyRequestFailure(ReplyFailureKind.MODEL_OUTPUT)
        // 只记耗时和长度，不记内容：用于确认流式是否真的生效。
        dev.jev.wechatmood.core.MoodLog.i(
            "REPLY_STREAM ok chars=${content.length} first=${if (firstAt == 0L) -1 else firstAt - startedAt}ms total=${System.currentTimeMillis() - startedAt}ms")
        return JSONObject().put("choices", JSONArray().put(JSONObject()
            .put("message", JSONObject().put("content", content.toString()).put("refusal", JSONObject.NULL))
            .put("finish_reason", "stop"))).toString()
    }

    companion object {
        private val firstBubbleStart = Regex("\"replies\"\\s*:\\s*\\[\\s*(?:\\[\\s*)?\"")

        /** Read only the first complete string. Its closing candidate/array may arrive in later SSE frames. */
        internal fun firstReply(buffer: CharSequence): String? {
            val start = firstBubbleStart.find(buffer)?.range?.last ?: return null
            var index = start + 1
            while (index < buffer.length) {
                when (buffer[index]) {
                    '\\' -> index += 2
                    '"' -> {
                        val token = buffer.substring(start, index + 1)
                        return runCatching { JSONArray("[$token]").getString(0).trim() }.getOrNull()?.takeIf(String::isNotBlank)
                    }
                    else -> index++
                }
            }
            return null
        }
    }
}
