package dev.jev.wechatmood.reply

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** One account's active voice, learning history and pending automatic samples. */
data class MyVoice(
    val samples: List<String> = emptyList(),
    val active: String = "",
    val draft: String = "",
    val ticket: String = "",
    val endpoint: String = "",
    val model: String = "",
    val error: String = "",
    val lessons: List<VoiceLesson> = emptyList(),
    val automatic: AutomaticVoice = AutomaticVoice(),
    val phrases: Map<String, String> = emptyMap(),
    val explicitStyle: String = ""
) {
    val nextLesson: VoiceLesson? get() = lessons.firstOrNull { it.pending }

    fun writingStyle(style: String = active): String = listOfNotNull(
        style.takeIf { it.isNotBlank() && it != explicitStyle },
        vocabulary().takeIf { it.isNotBlank() }?.let { "分场景惯用说法（符合当前情境时使用）：\n$it" },
        explicitStyle.takeIf { it.isNotBlank() }?.let { "用户手动指定，优先遵循：$it" }
    ).joinToString("\n\n")

    fun vocabulary() = phrases.entries.joinToString("\n") { (scene, word) -> "$scene → $word" }

    fun retireLegacyJobs(): MyVoice {
        if (ticket.isEmpty() && automatic == AutomaticVoice() && lessons.none { it.pending }) return this
        return copy(ticket = "", automatic = AutomaticVoice(), lessons = lessons.map { lesson ->
            if (lesson.pending) lesson.copy(turns = emptyList(), error = "旧版任务已停止") else lesson
        })
    }

    fun scheduleAutomatic(config: ReplySettings, now: Long): MyVoice {
        if (!config.isConfigured || !automatic.ready(now) || lessons.any { it.pending && it.autoUntil > 0 }) return this
        return copy(automatic = automatic.copy(attempted = now), lessons = lessons + automatic.lesson(config, now))
    }

    fun enqueue(lesson: VoiceLesson): MyVoice {
        require(lesson.pending && lesson.autoUntil == 0L && ReplyHistoryLimit.valid(lesson.limit) && lesson.count in 1..lesson.limit &&
            lesson.turns.size == lesson.count && lesson.turns.any { (it.speaker == "我" || it.speaker == "我（语音转写）") && it.text.isNotBlank() })
        if (lessons.any { it.id == lesson.id }) return this
        return copy(lessons = lessons + lesson)
    }

    fun finishLesson(id: String, result: Result<String>, words: Map<String, String> = emptyMap(), now: Long = System.currentTimeMillis()): MyVoice {
        val task = lessons.firstOrNull { it.id == id && it.pending } ?: return this
        val finished = result.fold({ task.copy(turns = emptyList(), summary = it) }, {
            task.copy(turns = emptyList(), error = it.message?.take(180)?.ifBlank { null } ?: "学习失败")
        })
        return copy(lessons = lessons.map { if (it.id == id) finished else it },
            active = finished.summary.ifBlank { active }, draft = if (finished.summary.isEmpty()) draft else "",
            phrases = mergeWords(words), automatic = if (task.autoUntil > 0 && finished.summary.isNotEmpty())
                automatic.copy(updated = now, samples = automatic.samples.filter { it.id > task.autoUntil }) else automatic)
    }
    private fun mergeWords(words: Map<String, String>): Map<String, String> =
        ((phrases - words.keys) + words).entries.toList().takeLast(40).associate { it.toPair() }

    fun submit(words: List<String>, endpoint: String, model: String): MyVoice {
        require(words.isNotEmpty() && words.all { it.isNotBlank() && it.length <= MAX_WORD }) { "每条原话限 500 字" }
        val merged = (samples + words.map(String::trim)).distinct()
        require(merged.size <= 80 && merged.sumOf { it.length } <= 12000) { "样本最多 80 条、共 12000 字，请在言外精简样本" }
        if (merged == samples && error.isEmpty() && this.endpoint == endpoint && this.model == model) return this
        return copy(samples = merged, ticket = UUID.randomUUID().toString(), endpoint = endpoint, model = model, error = "")
    }

    fun encode(): String = JSONObject().put("samples", JSONArray(samples)).put("active", active)
        .put("draft", draft).put("ticket", ticket).put("endpoint", endpoint).put("model", model).put("error", error)
        .put("lessons", JSONArray(lessons.map { it.encode() })).put("automatic", automatic.encode())
        .put("phrases", JSONArray(phrases.map { JSONArray().put(it.key).put(it.value) }))
        .put("explicit", explicitStyle).toString()

    fun finish(expected: String, result: Result<String>, words: Map<String, String> = emptyMap()): MyVoice {
        if (expected.isEmpty() || ticket != expected) return this
        return result.fold({ copy(active = it, draft = "", ticket = "", error = "", phrases = mergeWords(words)) },
            { copy(ticket = "", error = it.message?.take(180) ?: "分析失败，请重试") })
    }

    companion object {
        const val MAX_WORD = 500
        const val MAX_STYLE = 1200

        fun accountKey(caller: Int, account: String?): String {
            require(account != null && account.matches(Regex("[0-9a-f]{64}"))) { "微信账号尚未确认" }
            return "$caller-$account"
        }

        fun decode(text: String): MyVoice {
            val obj = JSONObject(text)
            val words = obj.getJSONArray("samples")
            val history = obj.optJSONArray("lessons") ?: JSONArray()
            return MyVoice((0 until words.length()).map(words::getString), obj.getString("active"),
                obj.getString("draft"), obj.getString("ticket"), obj.getString("endpoint"),
                obj.getString("model"), obj.getString("error"), (0 until history.length()).map { VoiceLesson.decode(history.getJSONObject(it)) },
                AutomaticVoice.decode(obj.optJSONObject("automatic")), buildMap {
                    val words = obj.optJSONArray("phrases") ?: JSONArray()
                    for (i in 0 until words.length()) words.getJSONArray(i).let { put(it.getString(0), it.getString(1)) }
                }, obj.optString("explicit"))
        }

        fun choices(messages: List<ReplyMessage>, generated: (String) -> Boolean): List<String> =
            messages.filter { it.ownPlainText && it.speaker == "我" }.map { it.text.trim() }
                .filter { it.length in 1..MAX_WORD && !generated(it) }.distinct()

        fun request(settings: ReplySettings, samples: List<String>, prior: String = ""): JSONObject =
            VoiceStylePrompt.request(settings, samples.map { LessonTurn("我", it) }, prior, conversation = false)

        fun learnedWords(body: String, authored: List<String>): Map<String, String> {
            val entries = ReplyProtocol.responseObject(body).optJSONArray("phrases") ?: return emptyMap()
            return buildMap {
                for (i in 0 until minOf(40, entries.length())) {
                    val entry = entries.optJSONObject(i) ?: continue
                    val scene = entry.optString("scene").trim()
                    val word = entry.optString("word").trim()
                    if (scene.length in 1..24 && word.length in 1..16 && authored.count { word in it } >= 2)
                        put(scene, word)
                }
            }
        }

        fun parse(body: String): String {
            val style = (ReplyProtocol.responseObject(body).opt("style") as? String).orEmpty().trim()
            check(style.length in 1..MAX_STYLE) { "模型返回的口吻为空或过长，请重试" }
            return style
        }
    }
}
