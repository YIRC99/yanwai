package dev.jev.wechatmood.hook

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Toast
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.preview.NoticeDrafts
import dev.jev.wechatmood.preview.PreviewContacts
import dev.jev.wechatmood.reply.ReplyContactKey
import dev.jev.wechatmood.reply.ReplyContext
import kotlinx.coroutines.*

internal class ChatReplyPreview(private val activity: Activity, private val scope: CoroutineScope,
    private val editor: () -> EditText?) {
    private data class Target(val talker: String, val epoch: String, val id: Long, val revision: Long)
    private data class Query(val key: String, val digest: String, val time: Long, val id: Long, val account: String, val talker: String)
    private val bubbles = ReplyPreviewBubbles(activity)
    private var target: Target? = null
    private var query: Query? = null
    private var checked = false
    private var lookup: Job? = null
    private var suppressed = false
    private var anchor: View? = null

    private fun current(t: Target) = target == t && t.epoch == ReplyDatabaseHistory.pendingAccountScope() &&
        t.revision == ModulePrefs.analysisSettings()?.revision && ModulePrefs.canGenerateReply &&
        MessageSniffer.currentReplyTalker() == t.talker && MessageSniffer.replyBoundary() == t.id

    fun update(talker: String, footer: View?) {
        val settings = ModulePrefs.analysisSettings()
        if (settings?.noticePreviews != true || !ModulePrefs.canGenerateReply ||
            footer == null || talker.endsWith("@chatroom")) { clear(); return }
        val id = MessageSniffer.replyBoundary() ?: run { clear(); return }
        val t = Target(talker, ReplyDatabaseHistory.pendingAccountScope(), id, settings.revision)
        if (target != t) { clear(); target = t }
        anchor = footer
        if (suppressed || lookup?.isActive == true) return
        val page = if (!checked) runCatching {
            MessageSniffer.replyContext(requireBottom = !MessageSniffer.replyRowVisible(talker, id))
        }.getOrNull() ?: return else null
        if (page != null && !eligible(page, id)) { checked = true; return }
        if (checked && query == null) return
        if (query?.let { System.currentTimeMillis() - it.time > NoticeDrafts.TTL + 90_000L } == true) {
            query = null; bubbles.clear(); return
        }
        lookup = scope.launch {
            try {
                val result = if (page != null) {
                    val account = withContext(Dispatchers.IO) { ReplyDatabaseHistory.replyAccount(page) } ?: return@launch
                    if (!current(t)) return@launch
                    val q = query(page, account)
                    val response = q?.let { read(it, page.messages.last().text.trim()) }
                    if (!current(t)) return@launch
                    query = q
                    checked = true
                    response
                } else query?.let { read(it) }
                if (current(t)) render(result, t)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (target == t) bubbles.clear() }
        }
    }

    private fun eligible(page: ReplyContext, id: Long): Boolean {
        val msg = page.messages.lastOrNull() ?: return false
        return page.latestLoadedId == id && msg.id == id && msg.text.isNotBlank() && msg.text.length <= 2000 &&
            page.historyAnchor?.let { it.id == id && it.sent == 0 && it.type == 1 } == true &&
            System.currentTimeMillis() - msg.time in -60_000L..NoticeDrafts.TTL
    }

    private fun query(page: ReplyContext, account: String?): Query? {
        val key = ReplyContactKey.of(account, page.talker) ?: return null
        if (PreviewContacts.scopedKey(android.os.Process.myUid(), key) !in ModulePrefs.analysisSettings()?.previewContacts.orEmpty()) return null
        val msg = page.messages.last()
        return Query(key.value, AnalysisCacheKey.digest(msg.text.trim()), msg.time, msg.id, requireNotNull(account), page.talker)
    }
    private suspend fun read(q: Query, incomingText: String? = null): Bundle? = withContext(Dispatchers.IO) {
        SettingsTransport.call(activity, if (incomingText == null) "preview_read" else "preview_prepare", q.key, Bundle().apply {
            putString("digest", q.digest); putLong("time", q.time); putLong("messageId", q.id)
            if (incomingText != null) {
                putString("body", incomingText)
                putString("account", q.account)
                putString("talker", q.talker)
            }
        })?.takeIf { it.getBoolean("matched") }
    }

    /** An explicit tap can reveal the same suggestions without starting another model request. */
    suspend fun openExisting(page: ReplyContext, account: String?, footer: View?): Boolean {
        if (ModulePrefs.analysisSettings()?.noticePreviews != true || !eligible(page, page.latestLoadedId) || footer == null) return false
        val q = query(page, account) ?: return false
        val t = Target(page.talker, ReplyDatabaseHistory.pendingAccountScope(), page.latestLoadedId,
            ModulePrefs.analysisSettings()?.revision ?: return false)
        val result = read(q, page.messages.last().text.trim()) ?: return false
        if (result.getBoolean("used") || MessageSniffer.currentReplyTalker() != t.talker ||
            MessageSniffer.replyBoundary() != t.id || ReplyDatabaseHistory.pendingAccountScope() != t.epoch) return false
        if (target != t) { clear(); target = t }
        if (!current(t)) return false
        anchor = footer; query = q; checked = true; suppressed = false
        render(result, t)
        return true
    }

    private fun render(result: Bundle?, t: Target) {
        if (result == null || suppressed || result.getBoolean("used")) { bubbles.clear(); return }
        val groups = (0 until result.getInt("count")).map { result.getStringArrayList("option_$it").orEmpty() }
        val inline = inlineReplyOptions(groups)
        bubbles.show(anchor, t.talker, t.id, inline.map { it.text }, { index ->
            inline.getOrNull(index)?.let { fill(t, it.text, result.getLong("noticeTime")) }
        }, { suppressed = true })
    }
    private fun fill(t: Target, reply: String, noticeTime: Long) {
        if (!current(t)) { clear(); return }
        val input = editor()
        if (input == null || !input.text.isNullOrEmpty()) {
            Toast.makeText(activity, if (input == null) "请先切换到文字输入" else "请先处理输入框里的草稿", Toast.LENGTH_SHORT).show()
            return
        }
        input.requestFocus()
        if (input.onCreateInputConnection(EditorInfo())?.commitText(reply, 1) != true) input.setText(reply)
        input.setSelection(input.length())
        query?.let { MyVoiceBridge.remember(activity, it.account, t.talker, reply) }
        suppressed = true; bubbles.clear()
        val q = query ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { SettingsTransport.call(activity, "preview_used", q.key, Bundle().apply {
                putString("digest", q.digest); putLong("noticeTime", noticeTime)
            }) }
        }
    }
    fun clear() {
        lookup?.cancel(); lookup = null; target = null; checked = false; query = null
        suppressed = false; anchor = null; bubbles.clear()
    }
}
