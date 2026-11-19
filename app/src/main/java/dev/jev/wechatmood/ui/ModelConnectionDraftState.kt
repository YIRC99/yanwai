package dev.jev.wechatmood.ui

import dev.jev.wechatmood.reply.ReplyProvider
import dev.jev.wechatmood.reply.ReplySettings

/** Kept only in the activity's ViewModel. Raw input may be incomplete and can contain a secret. */
class ModelConnectionDraftState {
    internal class Input(val endpoint: String, val apiKey: String, val model: String) {
        fun matches(saved: ReplySettings) =
            endpoint == saved.endpoint && apiKey == saved.apiKey && model == saved.model
    }

    private val edits = mutableMapOf<ReplyProvider, Input>()
    private var selection: ReplyProvider? = null

    internal fun provider(saved: ReplyProvider) = selection ?: saved

    internal fun select(provider: ReplyProvider, saved: ReplyProvider) {
        selection = provider.takeUnless { it == saved }
    }

    internal fun input(provider: ReplyProvider, saved: ReplySettings) =
        edits[provider] ?: Input(saved.endpoint, saved.apiKey, saved.model)

    internal fun edit(provider: ReplyProvider, input: Input, saved: ReplySettings) {
        if (input.matches(saved)) edits.remove(provider) else edits[provider] = input
    }

    internal fun hasChanges(provider: ReplyProvider) = selection != null || edits.containsKey(provider)

    internal fun saved(provider: ReplyProvider) {
        edits.remove(provider)
        selection = null
    }
}
