package dev.jev.wechatmood.reply

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AutomaticVoiceTest {
    private val config = ReplySettings.fromInput("https://example.com", "key", "model")
    private val now = 100_000_000L
    private fun sample(id: Long) = VoiceSample(id, 0, now + id, "好呀")

    @Test fun checkpointsAreIdempotentAndLateResultsKeepNewSamples() {
        val first = AutomaticVoice(since = now).append(0, 79, (1L..79).map(::sample))
        assertFalse(first.ready(now))
        val ready = first.append(79, 80, listOf(sample(79), sample(80)))
        assertEquals(ready, ready.append(79, 80, listOf(sample(80))))
        val queued = MyVoice(automatic = ready).scheduleAutomatic(config, now)
        assertEquals(queued, queued.scheduleAutomatic(config, now + 3_600_000))
        val extra = queued.copy(automatic = queued.automatic.append(80, 160, (81L..160).map(::sample)))
        val restored = MyVoice.decode(extra.encode())
        val id = restored.nextLesson!!.id
        val failed = restored.finishLesson(id, Result.failure(Exception("失败")), now = now)
        assertEquals(160, failed.automatic.samples.size)
        assertFalse(failed.automatic.ready(now))
        assertTrue(failed.automatic.ready(now + 3_600_000))
        val applied = restored.finishLesson(id, Result.success("先回应，再补一句"), mapOf("应约" to "好呀"), now)
        assertEquals("先回应，再补一句", applied.active)
        assertEquals(81L, applied.automatic.samples.first().id)
        assertFalse(applied.automatic.ready(now + 86_399_999))
        assertTrue(applied.automatic.ready(now + 86_400_000))
        assertTrue(applied.writingStyle().contains("应约 → 好呀"))
        assertEquals(applied, MyVoice.decode(applied.encode()))
    }

    @Test fun retiringOldLearningKeepsProfilesAndCompletedHistory() {
        val queued = MyVoice(active = "短句", explicitStyle = "自己编辑", ticket = "old",
            automatic = AutomaticVoice(since = now).append(0, 80, (1L..80).map(::sample))).scheduleAutomatic(config, now)
        val completed = queued.lessons.single().copy(id = "done", turns = emptyList(), summary = "已有记录")
        val retired = queued.copy(lessons = queued.lessons + completed).retireLegacyJobs()
        assertEquals("短句", retired.active)
        assertEquals("自己编辑", retired.explicitStyle)
        assertTrue(retired.lessons.first().turns.isEmpty())
        assertNull(retired.nextLesson)
        assertEquals(completed, retired.lessons.last())
        assertTrue(retired.ticket.isEmpty())
        assertEquals(AutomaticVoice(), retired.automatic)
        assertEquals(retired, MyVoice.decode(retired.encode()).retireLegacyJobs())
    }

    @Test fun phrasesRequireRepeatedOriginalWordingAndExplicitPreferencesSurviveNewLearning() {
        val content = JSONObject().put("style", "短句").put("phrases", JSONArray()
            .put(JSONObject().put("scene", "应约").put("word", "成"))
            .put(JSONObject().put("scene", "确认").put("word", "没问题")))
        val body = JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
            .put("message", JSONObject().put("content", content.toString())))).toString()
        val words = MyVoice.learnedWords(body, listOf("成", "成，回头见", "没问题"))
        assertEquals(mapOf("应约" to "成"), words)
        val state = MyVoice(explicitStyle = "工作消息不用表情", phrases = mapOf("客户确认" to "收到"))
            .submit(listOf("成"), config.endpoint, config.model)
        val learned = state.finish(state.ticket, Result.success("短句"), words)
        assertTrue(learned.writingStyle().contains("工作消息不用表情"))
        assertEquals(mapOf("客户确认" to "收到", "应约" to "成"), learned.phrases)
    }
}
