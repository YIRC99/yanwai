package dev.jev.wechatmood.hook

import android.view.View
import dev.jev.wechatmood.analysis.SignalAnalyzer
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodStore

object BubbleDecorator {
    private var inline = true

    private fun syncPlacement() {
        val selected = ModulePrefs.analysisSettings()?.cardDisplay?.inline ?: true
        if (inline == selected) return
        InlineAnalysisCard.clearAll()
        AnalysisPopup.reset()
        inline = selected
    }

    fun request(message: AnalysisInput) {
        syncPlacement()
        if (!inline || failed(message.key)) AnalysisPopup.request(message)
    }

    private fun failed(key: String) =
        SignalAnalyzer.failure(key) != null || MoodStore.get(key)?.intentFailed == true

    fun show(row: View, message: AnalysisInput?): Boolean {
        syncPlacement()
        if (!inline) return AnalysisPopup.show(row, message)
        if (message != null && failed(message.key)) {
            if (MoodStore.get(message.key)?.intentFailed == true) {
                InlineAnalysisCard.show(row, message)
            } else {
                InlineAnalysisCard.clear(row)
            }
            return AnalysisPopup.show(row, message, errorOnly = true)
        }
        message?.let { AnalysisPopup.clearMessage(it.key) }
        return InlineAnalysisCard.show(row, message)
    }

    fun clear(row: View) = InlineAnalysisCard.clear(row)

    fun clearAll() {
        InlineAnalysisCard.clearAll()
        AnalysisPopup.clearAll()
    }

    fun prune(messages: List<AnalysisInput>, visibleKeys: Set<String>) {
        InlineAnalysisCard.prune()
        AnalysisPopup.prune(messages, visibleKeys)
    }
}
