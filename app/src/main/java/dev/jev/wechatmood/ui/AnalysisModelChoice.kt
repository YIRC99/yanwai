package dev.jev.wechatmood.ui

import dev.jev.wechatmood.core.EmotionSettings
import dev.jev.wechatmood.core.EmotionSource
import dev.jev.wechatmood.core.IntentProfiles
import dev.jev.wechatmood.core.IntentSettings
import dev.jev.wechatmood.reply.ReplyProvider

/** Each choice uses the existing wire settings understood by running WeChat processes. */
internal sealed class AnalysisModelChoice(val label: String) {
    object Jev : AnalysisModelChoice("JEV")
    data class LanguageModel(val provider: ReplyProvider) : AnalysisModelChoice(provider.label)
    object SharedReply : AnalysisModelChoice("沿用回复模型")

    fun settings(read: (String) -> String?): Map<String, String> = buildMap {
        put(EmotionSettings.KEY_SOURCE, if (this@AnalysisModelChoice == Jev) EmotionSource.JEV.id else EmotionSource.LLM.id)
        if (this@AnalysisModelChoice != Jev) {
            put(EmotionSettings.KEY_REUSE_REPLY, (this@AnalysisModelChoice == SharedReply).toString())
        }
        if (this@AnalysisModelChoice is LanguageModel) {
            // Activate the saved profile atomically with the route; unfinished input stays in memory.
            val profile = IntentProfiles.load(provider, read)
            putAll(IntentProfiles.valuesToSave(provider, profile, read))
        }
    }

    companion object {
        val choices: List<AnalysisModelChoice> get() = listOf(Jev) + ReplyProvider.entries.map(::LanguageModel) + SharedReply

        fun savedProvider(read: (String) -> String?): ReplyProvider {
            val endpoint = read(IntentSettings.KEY_ENDPOINT).orEmpty()
            val id = read(IntentProfiles.KEY_PROVIDER)
            if (endpoint.isBlank() && id.isNullOrBlank()) return ReplyProvider.DEEPSEEK
            return ReplyProvider.resolve(id, endpoint)
        }

        fun load(read: (String) -> String?): AnalysisModelChoice {
            val emotion = EmotionSettings.load(read)
            return when {
                emotion.source == EmotionSource.JEV -> Jev
                emotion.reuseReply -> SharedReply
                else -> LanguageModel(savedProvider(read))
            }
        }
    }
}
