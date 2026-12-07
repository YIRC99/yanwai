package dev.jev.wechatmood.reply

import org.junit.Assert.*
import org.junit.Test

class VoiceEvidenceTest {
    @Test fun countsOnlyAuthoredWritingAndMeasuresBubblesInContext() {
        val turns = listOf(LessonTurn("对方", "哈哈哈哈真的呀！！"), LessonTurn("我", "等下呀"),
            LessonTurn("我", "好呀"), LessonTurn("我（AI候选）", "当然呀！"), LessonTurn("我（语音转写）", "哈哈哈"),
            LessonTurn("我", "收到。"))
        val observed = VoiceStylePrompt.observations(turns, true)
        assertEquals(3, observed.getInt("written_messages"))
        assertEquals(3.0, observed.getDouble("median_characters"), 0.001)
        assertEquals(2, observed.getInt("unpunctuated_endings"))
        assertEquals(1, observed.getInt("multi_bubble_runs"))
        assertEquals(2, observed.getJSONObject("recurring_endings").getInt("呀"))
    }

    @Test fun legacySamplesHaveNoInventedTurnTakingEvidence() {
        val observed = VoiceStylePrompt.observations(listOf(LessonTurn("我", "行")), false)
        assertFalse(observed.has("multi_bubble_runs"))
        assertEquals(1, observed.getInt("written_messages"))
        assertTrue(observed.getJSONObject("recurring_endings").length() == 0)
    }

    @Test fun learningAndReplyExamplesDoNotJoinMessagesHoursApartOrLearnAShortAiBubble() {
        val page = ReplyContext("friend", listOf(
            ReplyMessage(1, "对方", 1_000, "到了吗"),
            ReplyMessage(2, "我", 2_000, "还没呀", ownPlainText = true),
            ReplyMessage(3, "我", 4_000, "快了", ownPlainText = true),
            ReplyMessage(4, "我", 3_604_000, "我还在外面", ownPlainText = true),
            ReplyMessage(5, "我", 3_605_000, "行", ownPlainText = true)
        ), generatedMessageIds = setOf(5L))
        val samples = VoiceTurns.examples(page)
        assertEquals(2, samples.length())
        assertEquals(2, samples.getJSONObject(0).getJSONArray("my_bubbles").length())
        assertEquals(1, samples.getJSONObject(1).getJSONArray("my_bubbles").length())
        val config = ReplySettings.fromInput("https://example.com", "key", "model")
        val lesson = VoiceLesson.create(page, config) { false }
        val restored = VoiceLesson.decode(lesson.encode())
        assertEquals(lesson, restored)
        assertEquals("我（AI候选）", restored.turns.last().speaker)
        val observed = VoiceStylePrompt.observations(restored.turns, true)
        assertEquals(3, observed.getInt("written_messages"))
        assertEquals(1, observed.getInt("multi_bubble_runs"))
        assertEquals(1, observed.getJSONObject("bubbles_per_turn").getInt("1"))
        assertEquals(1, observed.getJSONObject("bubbles_per_turn").getInt("2"))
        val oldQueueEntry = lesson.encode()
        val oldTurns = oldQueueEntry.getJSONArray("turns")
        for (index in 0 until oldTurns.length()) oldTurns.getJSONObject(index).remove("time")
        assertEquals(lesson.turns.map { it.copy(time = 0) }, VoiceLesson.decode(oldQueueEntry).turns)
    }

    @Test fun contrastingWritersProduceDifferentEvidenceWithoutBorrowingTheOtherPersonsHabits() {
        val terse = listOf(LessonTurn("对方", "哈哈哈哈！"), LessonTurn("我", "行"), LessonTurn("我", "到啦🙂"))
        val detailed = listOf(LessonTurn("我", "我把东西都整理好了，等你方便的时候再过来。"),
            LessonTurn("对方", "行"), LessonTurn("我", "你是打算明天过来，还是等周末一起？"))
        val short = VoiceStylePrompt.observations(terse, true)
        val long = VoiceStylePrompt.observations(detailed, true)
        assertEquals(2.0, short.getDouble("median_characters"), 0.0)
        assertTrue(long.getDouble("median_characters") > short.getDouble("median_characters"))
        assertEquals(0, short.getInt("with_laughter"))
        assertEquals(2, short.getInt("unpunctuated_endings"))
        assertEquals(1, short.getInt("multi_bubble_runs"))
        assertEquals(0, long.getInt("multi_bubble_runs"))
        assertEquals(1, long.getInt("question_endings"))
    }

    @Test fun savedStyleReplacesTheDefaultLengthLimitInTheActualReplyRequest() {
        val config = ReplySettings.fromInput("https://example.com", "key", "model")
        val page = ReplyContext("friend", listOf(ReplyMessage(1, "对方", 1, "你怎么看？")))
        fun instruction(context: ReplyContext) = ReplyProtocol.payload(config, context, "", "", "")
            .getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(instruction(page).contains("30 个字"))
        val personalized = page.copy(personalStyle = "谈到安排时通常先给理由，再说明时间")
        assertFalse(instruction(personalized).contains("30 个字"))
        assertTrue(instruction(personalized).contains(personalized.personalStyle))
        assertFalse(ReplyProtocol.evidence(personalized, "", "").has("personal_style"))
    }
}
