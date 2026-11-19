package dev.jev.wechatmood.ui

import dev.jev.wechatmood.reply.ReplyProvider
import dev.jev.wechatmood.reply.ReplySettings
import org.junit.Assert.*
import org.junit.Test

class ModelConnectionDraftStateTest {
    @Test fun switchingAndSavingAnotherProviderKeepsIncompleteInput() {
        val state = ModelConnectionDraftState()
        val active = ReplyProvider.DEEPSEEK
        val custom = ReplyProvider.CUSTOM
        val blank = ReplySettings.empty()
        val unfinished = ModelConnectionDraftState.Input("https:/", "unfinished key", "")
        state.select(custom, active)
        state.edit(custom, unfinished, blank)
        assertEquals(custom, state.provider(active))
        state.select(active, active)
        assertFalse(state.hasChanges(active))
        state.saved(active)
        state.select(custom, active)
        assertSame(unfinished, state.input(custom, blank))
        assertTrue(state.hasChanges(custom))
    }

    @Test fun revertingOrSavingReleasesTheDraftAndReadsTheCurrentProfile() {
        val state = ModelConnectionDraftState()
        val provider = ReplyProvider.OPENAI
        val saved = ReplySettings.fromInput(provider.endpoint, "saved-key", "saved-model")
        val input = ModelConnectionDraftState.Input(saved.endpoint, "", saved.model)
        state.edit(provider, input, saved)
        state.edit(provider, ModelConnectionDraftState.Input(saved.endpoint, saved.apiKey, saved.model), saved)
        assertFalse(state.hasChanges(provider))
        state.edit(provider, input, saved)
        state.saved(provider)
        assertFalse(state.hasChanges(provider))
        assertEquals("saved-key", state.input(provider, saved).apiKey)
    }
}
