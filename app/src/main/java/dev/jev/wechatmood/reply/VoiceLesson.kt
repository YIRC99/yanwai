package dev.jev.wechatmood.reply

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class LessonTurn(val speaker: String, val text: String, val time: Long = 0, val newTurn: Boolean = false) {
    fun encode(): JSONObject = JSONObject().put("speaker", speaker).put("text", text)
        .apply {
            if (time > 0) put("time", time)
            if (newTurn) put("new_turn", true)
        }
}

data class VoiceLesson(
    val id: String,
    val created: Long,
    val limit: Int,
    val count: Int,
    val model: String,
    val endpoint: String,
    val turns: List<LessonTurn>,
    val summary: String = "",
    val error: String = "",
    val autoUntil: Long = 0
) {
    val pending get() = summary.isEmpty() && error.isEmpty()

    fun encode() = JSONObject().put("id", id).put("created", created).put("limit", limit)
        .put("count", count).put("model", model).put("endpoint", endpoint)
        .put("auto_until", autoUntil).put("turns", JSONArray(turns.map { it.encode() })).put("summary", summary).put("error", error)

    fun request(config: ReplySettings, prior: String): JSONObject =
        VoiceStylePrompt.request(config, turns, prior, conversation = true)

    companion object {
        fun create(page: ReplyContext, config: ReplySettings, generated: (String) -> Boolean): VoiceLesson {
            val turns = page.messages.takeLast(page.requestedMessages).map {
                val speaker = when {
                    it.speaker != "我" -> "对方"
                    it.id in page.generatedMessageIds || it.text.trim() in page.generatedStyleTexts || generated(it.text) -> "我（AI候选）"
                    it.voiceState == dev.jev.wechatmood.voice.VoiceState.FAILED -> "我（未转写）"
                    it.voice != null -> "我（语音转写）"
                    !it.ownPlainText -> "我（上下文）"
                    else -> "我"
                }
                LessonTurn(speaker, it.text, it.time)
            }
            require(turns.any { (it.speaker == "我" || it.speaker == "我（语音转写）") && it.text.isNotBlank() }) { "这段聊天里没有可学习的本人发言，可增加聊天条数" }
            return VoiceLesson(UUID.randomUUID().toString(), System.currentTimeMillis(), page.requestedMessages,
                turns.size, config.model, config.endpoint, turns)
        }

        fun decode(obj: JSONObject): VoiceLesson {
            val turns = obj.getJSONArray("turns")
            return VoiceLesson(obj.getString("id"), obj.getLong("created"), obj.getInt("limit"), obj.getInt("count"),
                obj.getString("model"), obj.getString("endpoint"), (0 until turns.length()).map { i ->
                    val turn = turns.getJSONObject(i)
                    LessonTurn(turn.getString("speaker"), turn.getString("text"), turn.optLong("time", 0), turn.optBoolean("new_turn"))
                }, obj.getString("summary"), obj.getString("error"), obj.optLong("auto_until"))
        }
    }
}
