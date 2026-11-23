package dev.jev.wechatmood.hook

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.Toast
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.reply.ReplyContactKey
import dev.jev.wechatmood.reply.ReplyContext
import kotlinx.coroutines.*

internal class ChatReplyPreview(private val activity: Activity, private val scope: CoroutineScope,
    private val editor: () -> EditText?, private val customize: () -> Unit) {
    private data class Target(val talker: String, val epoch: String, val id: Long, val revision: Long)
    private data class Query(val key: String, val digest: String, val time: Long)
    private val bubbles = ReplyPreviewBubbles(activity)
    private var target: Target? = null
    private var query: Query? = null
    private var checked = false
    private var lookup: Job? = null
    private var chooser: AlertDialog? = null
    private var suppressed = false
    private var anchor: View? = null
    private data class Choice(val label: String, val text: String)
    private var choices: List<Choice> = emptyList()
    private var noticeTime = 0L

    private fun current(t: Target) = target == t && t.epoch == ReplyDatabaseHistory.pendingAccountScope() &&
        t.revision == ModulePrefs.analysisSettings()?.revision && ModulePrefs.canGenerateReply &&
        MessageSniffer.currentReplyTalker() == t.talker && MessageSniffer.replyBoundary() == t.id

    fun update(talker: String, footer: View?) {
        if (ModulePrefs.analysisSettings()?.noticePreviews != true || !ModulePrefs.canGenerateReply ||
            footer == null || talker.endsWith("@chatroom")) { clear(); return }
        val id = MessageSniffer.replyBoundary() ?: run { clear(); return }
        val t = Target(talker, ReplyDatabaseHistory.pendingAccountScope(), id, ModulePrefs.analysisSettings()?.revision ?: return)
        if (target != t) { clear(); target = t }
        anchor = footer
        if (suppressed || lookup?.isActive == true) return
        val page = if (!checked) runCatching { MessageSniffer.replyContext() }.getOrNull() ?: return else null
        if (page != null && (!incoming(page, id) || System.currentTimeMillis() - page.messages.last().time >
                dev.jev.wechatmood.preview.NoticeDrafts.TTL + 90_000L)) { checked = true; return }
        if (checked && query == null) return
        if (query?.let { System.currentTimeMillis() - it.time > dev.jev.wechatmood.preview.NoticeDrafts.TTL + 90_000L } == true) {
            query = null; removeChip(); chooser?.dismiss(); return
        }
        lookup = scope.launch {
            try {
                if (page != null) {
                    val account = withContext(Dispatchers.IO) { ReplyDatabaseHistory.replyAccount(page) } ?: return@launch
                    if (target != t) return@launch
                    query = query(page, account)
                    checked = true
                }
                val result = query?.let { read(it) }
                if (!current(t)) return@launch
                render(result, t)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (target == t) removeChip() }
        }
    }

    private fun incoming(page: ReplyContext, id: Long) = page.latestLoadedId == id &&
        page.historyAnchor?.let { it.id == id && it.sent == 0 && it.type == 1 } == true &&
        page.messages.lastOrNull()?.id == id
    private fun query(page: ReplyContext, account: String?): Query? {
        val key = ReplyContactKey.of(account, page.talker) ?: return null
        val scopedKey = dev.jev.wechatmood.preview.PreviewContacts.scopedKey(android.os.Process.myUid(), key)
        if (scopedKey !in ModulePrefs.analysisSettings()?.previewContacts.orEmpty()) return null
        val msg = page.messages.last()
        return Query(key.value, AnalysisCacheKey.digest(msg.text.trim()), msg.time)
    }
    private suspend fun read(q: Query): Bundle? = withContext(Dispatchers.IO) {
        SettingsTransport.call(activity, "preview_read", q.key, Bundle().apply {
            putString("digest", q.digest); putLong("time", q.time)
        })?.takeIf { it.getBoolean("matched") }
    }

    /** The manual entry also checks the provider, including on the first frame before a polling tick. */
    suspend fun openExisting(page: ReplyContext, account: String?, footer: View?): Boolean {
        if (ModulePrefs.analysisSettings()?.noticePreviews != true || !incoming(page, page.latestLoadedId) || footer == null) return false
        val q = query(page, account) ?: return false
        val epoch = ReplyDatabaseHistory.pendingAccountScope()
        val result = read(q) ?: return false
        val t = Target(page.talker, epoch, page.latestLoadedId, ModulePrefs.analysisSettings()?.revision ?: return false)
        if (MessageSniffer.currentReplyTalker() != t.talker || MessageSniffer.replyBoundary() != t.id ||
            ReplyDatabaseHistory.pendingAccountScope() != t.epoch) return false
        if (target != t) { clear(); target = t }
        anchor = footer; query = q; checked = true; suppressed = false
        render(result, t)
        showChoices(t)
        return true
    }
    private fun render(result: Bundle?, t: Target) {
        if (result == null || suppressed) { choices = emptyList(); removeChip(); chooser?.dismiss(); return }
        noticeTime = result.getLong("noticeTime")
        val groups = (0 until result.getInt("count")).map { result.getStringArrayList("option_$it").orEmpty() }
        val options = buildList {
            for ((i, parts) in groups.withIndex()) {
                for ((j, part) in parts.withIndex()) {
                    val label = if (parts.size > 1) "方案 ${i + 1} · 第 ${j + 1} 条\n$part" else part
                    add(Choice(label, part))
                }
            }
        }
        val changed = choices != options
        choices = options
        val inline = inlineReplyOptions(groups)
        if (result.getBoolean("used")) removeChip() else {
            bubbles.show(anchor, t.talker, inline.map { it.text }, { index ->
                inline.getOrNull(index)?.let { fill(t, it.text) }
            }, { suppressed = true })
        }
        if (changed && chooser?.isShowing == true) {
            chooser?.dismiss()
            showChoices(t)
        }
    }
    private fun showChoices(t: Target) {
        if (!current(t) || chooser?.isShowing == true) return
        val options = choices
        var selected = 0
        val builder = AlertDialog.Builder(activity).setTitle("回复预览")
            .setPositiveButton("填入微信", null).setNegativeButton("收起", null)
            .setNeutralButton("自定义回复") { _, _ -> if (current(t)) customize() }
        if (options.size <= 1) builder.setMessage(options.firstOrNull()?.text ?: "正在起草…")
        else builder.setSingleChoiceItems(options.map { it.label }.toTypedArray(), 0) { _, index -> selected = index }
        val dialog = builder.create()
        chooser = dialog
        dialog.setOnDismissListener { if (chooser === dialog) chooser = null }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            isEnabled = options.isNotEmpty()
            setOnClickListener {
                val reply = options.getOrNull(selected)?.text ?: return@setOnClickListener
                fill(t, reply)
            }
        }
    }
    private fun fill(t: Target, reply: String) {
        if (!current(t)) { clear(); return }
        val input = editor()
        if (input == null || !input.text.isNullOrEmpty()) {
            Toast.makeText(activity, if (input == null) "请先切换到文字输入" else "请先处理输入框里的草稿", Toast.LENGTH_SHORT).show()
            return
        }
        input.requestFocus()
        val connection = input.onCreateInputConnection(android.view.inputmethod.EditorInfo())
        if (connection?.commitText(reply, 1) != true) input.setText(reply)
        input.setSelection(input.length())
        suppressed = true; removeChip(); chooser?.dismiss()
        val q = query ?: return
        val at = noticeTime
        scope.launch(Dispatchers.IO) {
            runCatching { SettingsTransport.call(activity, "preview_used", q.key, Bundle().apply {
                putString("digest", q.digest); putLong("noticeTime", at)
            }) }
        }
    }
    private fun removeChip() = bubbles.clear()
    fun clear() {
        lookup?.cancel(); lookup = null; target = null; checked = false; query = null; suppressed = false
        anchor = null; choices = emptyList(); removeChip(); chooser?.dismiss(); chooser = null
    }
}
