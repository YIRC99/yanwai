package dev.jev.wechatmood.hook

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import dev.jev.wechatmood.BuildConfig
import dev.jev.wechatmood.analysis.SignalAnalyzer
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.CardDisplaySettings
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.Mood
import dev.jev.wechatmood.core.MoodStore
import java.lang.ref.WeakReference

/** Automatic updates are brief. Only a user's request opens the scrollable analysis. */
internal object AnalysisPopup {
    private var presentation = AnalysisPopupState()
    private var owner = WeakReference<Activity>(null)
    private var anchor = WeakReference<View>(null)
    private var notice: BottomAnalysisNotice? = null
    private var detail: AlertDialog? = null
    private var detailBody: TextView? = null

    fun bind(activity: Activity, footer: View) {
        if (owner.get() === activity && anchor.get() === footer) return
        clearAll()
        owner = WeakReference(activity)
        anchor = WeakReference(footer)
    }

    fun feedback(text: String) {
        val activity = owner.get() ?: return
        val footer = anchor.get() ?: return
        clearAll()
        notice = BottomAnalysisNotice.show(activity, footer, text, null) { notice = null }
    }

    fun request(message: AnalysisInput) {
        clearAll()
        presentation.request(message, ReplyDatabaseHistory.pendingAccountScope())
    }

    fun show(row: View, message: AnalysisInput?, errorOnly: Boolean = false): Boolean {
        message ?: return false
        if (!ModulePrefs.shouldDisplay(message)) {
            if (presentation.activeKey == message.key) clearAll()
            return false
        }
        val activity = owner.get() ?: return false
        val footer = anchor.get() ?: return false
        if (!row.isAttachedToWindow || row.rootView !== footer.rootView || activity.isFinishing || activity.isDestroyed) return false

        val key = message.key
        val result = MoodStore.get(key)
        val failure = SignalAnalyzer.failure(key) ?: if (errorOnly || result?.intentFailed == true) "意图解读未完成" else null
        val display = ModulePrefs.analysisSettings()?.cardDisplay ?: CardDisplaySettings()
        if (presentation.activeKey == key && presentation.detailsRequested) {
            showDetail(activity, message, result ?: SignalAnalyzer.partialMood(key), failure, display)
            return true
        }
        if (notice != null && presentation.activeKey == null) return true // Show the switch confirmation first.
        val availability = failure == null && result == null
        if (presentation.alreadyOffered(key, availability)) return true
        val summary = when {
            failure != null -> "分析未完成 · 查看原因"
            result != null -> {
                if (AnalysisCardContent.lines(result, display).isEmpty()) return true
                "分析完成 · 查看结果"
            }
            !ModulePrefs.bridgeAvailable -> "分析设置未同步 · 查看"
            ModulePrefs.analysisSettings()?.canAnalyze == false -> "分析模型未配置 · 查看"
            else -> return true
        }
        if (!presentation.offer(key, availability) || notice != null) return true
        notice = BottomAnalysisNotice.show(activity, footer, summary, {
            if (MessageSniffer.isCurrentConversation(message.talker) && ModulePrefs.shouldDisplay(message)) {
                request(message)
                showDetail(activity, message, MoodStore.get(key) ?: SignalAnalyzer.partialMood(key),
                    SignalAnalyzer.failure(key) ?: failure, display)
            } else clearAll()
        }) {
            notice = null
            presentation.dismiss()
        }
        if (notice == null) presentation.forget(key)
        return notice != null
    }

    private fun showDetail(activity: Activity, message: AnalysisInput, mood: Mood?, failure: String?,
                           display: CardDisplaySettings) {
        val theme = ReplyTheme(activity)
        val body = detailBody ?: theme.label("", color = theme.ink).apply {
            setBackgroundColor(theme.surface)
            setPadding(theme.dp(20), theme.dp(12), theme.dp(20), theme.dp(16))
            setLineSpacing(theme.dp(4).toFloat(), 1f)
        }.also { view ->
            val scroll = ScrollView(activity).apply { addView(view) }
            val dialog = AlertDialog.Builder(activity)
                .setTitle("言外 · 意图解读  v${BuildConfig.VERSION_NAME}")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .setPositiveButton("重试") { _, _ ->
                    val current = presentation.requestedInput ?: return@setPositiveButton
                    if (MessageSniffer.isCurrentConversation(current.talker) && ModulePrefs.shouldDisplay(current)) {
                        SignalAnalyzer.retryFailure(current.key)
                        if (!ModulePrefs.bridgeAvailable) ModulePrefs.requestReload(force = true)
                        clearMessage(current.key)
                        MessageSniffer.refresh()
                    }
                }.create()
            dialog.setOnDismissListener {
                if (detail === dialog) {
                    detail = null
                    detailBody = null
                    presentation.dismiss()
                }
            }
            dialog.show()
            detail = dialog
            detailBody = view
        }
        val width = (body.width.takeIf { it > 0 } ?: activity.window.decorView.width) - body.paddingLeft - body.paddingRight
        val formatted = mood?.let { AnalysisCardText(theme, popup = true).format(it, width, body.paint, display) }
        val value = when {
            failure != null && !formatted.isNullOrEmpty() -> android.text.SpannableStringBuilder(formatted).append("\n\n").append(failure)
            failure != null -> "分析未完成：$failure"
            formatted != null -> formatted.ifEmpty { "当前展示设置下无分析内容" }
            !ModulePrefs.bridgeAvailable -> "分析设置未同步，可点击重试。"
            ModulePrefs.canAnalyze(message) -> SignalAnalyzer.progress(message.key) ?: "正在分析…"
            !message.backgroundReady -> "正在读取对方背景…"
            else -> "请在言外中配置分析模型。"
        }
        if (body.text.toString() != value.toString()) body.text = value
        detail?.getButton(AlertDialog.BUTTON_POSITIVE)?.visibility =
            if (failure != null || !ModulePrefs.bridgeAvailable) View.VISIBLE else View.GONE
    }

    fun clearMessage(key: String) {
        if (presentation.activeKey == key) clearAll()
        presentation.forget(key)
    }

    fun reset() {
        clearAll()
        presentation = AnalysisPopupState()
    }

    fun clearAll() {
        notice?.dismiss()
        detail?.dismiss()
        detail = null
        detailBody = null
        presentation.dismiss()
    }

    fun prune(messages: List<AnalysisInput>, visibleKeys: Set<String>) {
        if (anchor.get()?.isAttachedToWindow != true ||
            !presentation.keepVisible(messages, visibleKeys, ReplyDatabaseHistory.pendingAccountScope())) clearAll()
    }
}
