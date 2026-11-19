package dev.jev.wechatmood.ui

import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.reply.*
import org.junit.Assert.*
import org.junit.Test

class AnalysisModelChoiceTest {
    @Test fun oldRoutesResolveWithoutMigrationOrCredentialChanges() {
        val prefs = mutableMapOf(IntentSettings.KEY_ROUTE to IntentRoute.LLM.id)
        assertEquals(AnalysisModelChoice.Jev, AnalysisModelChoice.load(prefs::get))
        prefs[EmotionSettings.KEY_SOURCE] = EmotionSource.LLM.id
        prefs[IntentSettings.KEY_ENDPOINT] = ReplyProvider.KIMI.endpoint
        assertEquals(AnalysisModelChoice.LanguageModel(ReplyProvider.KIMI), AnalysisModelChoice.load(prefs::get))
        prefs[EmotionSettings.KEY_REUSE_REPLY] = "true"
        assertEquals(AnalysisModelChoice.SharedReply, AnalysisModelChoice.load(prefs::get))
    }

    @Test fun selectingAServiceActivatesOnlyItsOwnSavedProfile() {
        val prefs = mutableMapOf(
            IntentSettings.KEY_ENDPOINT to ReplyProvider.DEEPSEEK.endpoint,
            IntentSettings.KEY_API_KEY to "test-deepseek",
            IntentSettings.KEY_MODEL to "deepseek-chat",
            IntentSettings.KEY_ROUTE to IntentRoute.LLM.id,
            ReplySettings.KEY_API_KEY to "reply-only"
        )
        fun select(choice: AnalysisModelChoice) {
            prefs.putAll(choice.settings(prefs::get))
            assertEquals(choice, AnalysisModelChoice.load(prefs::get))
        }
        select(AnalysisModelChoice.LanguageModel(ReplyProvider.OPENAI))
        assertFalse(IntentSettings.load(prefs::get).llm.isConfigured)
        assertEquals("", prefs[IntentSettings.KEY_API_KEY])
        select(AnalysisModelChoice.LanguageModel(ReplyProvider.DEEPSEEK))
        assertEquals("test-deepseek", IntentSettings.load(prefs::get).llm.apiKey)
        select(AnalysisModelChoice.SharedReply)
        select(AnalysisModelChoice.Jev)
        assertEquals(IntentRoute.LLM.id, prefs[IntentSettings.KEY_ROUTE])
        assertEquals("reply-only", prefs[ReplySettings.KEY_API_KEY])
        assertEquals("test-deepseek", IntentSettings.load(prefs::get).llm.apiKey)
        select(AnalysisModelChoice.LanguageModel(ReplyProvider.CUSTOM))
        assertEquals(ReplySettings.empty().endpoint, prefs[IntentSettings.KEY_ENDPOINT])
    }
}
