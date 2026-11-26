package dev.jev.wechatmood.hook

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyHistoryAnchor
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.VoiceTurns
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Uses the ordinary foreground chat scan. Only already displayed, confirmed sent bubbles count. */
internal object VisibleConversationLearning {
    data class Row(val position: Int, val message: MessageMetadata)

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "yanwai-visible-conversation") }
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var lastPage = emptyList<Row>()
    private var lastAttempt = 0L
    private var pageVersion = 0L
    private var stillVisible: (() -> Boolean)? = null

    fun observe(context: Context, talker: String, rows: List<Row>, verifyVisible: () -> Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (rows.none { visibleText(it.message, talker) }) {
            leave()
            return
        }
        stillVisible = verifyVisible
        // A stable page needs occasional retry for a setting change or a failed bridge call.
        if (rows == lastPage && now - lastAttempt < 15_000) return
        lastPage = rows
        lastAttempt = now
        val version = ++pageVersion
        val app = context.applicationContext
        worker.execute {
            runCatching { if (isCurrentPage(version)) collect(app, talker, rows, version) }
                .onFailure { MoodLog.w("CONVERSATION_COLLECT_FAILED " + it.javaClass.simpleName) }
        }
    }

    fun leave() {
        pageVersion++
        stillVisible = null
        lastPage = emptyList()
    }

    /** View geometry and recycler bindings belong to the UI thread. A busy UI skips this attempt. */
    private fun isCurrentPage(version: Long): Boolean {
        val check = FutureTask { pageVersion == version && stillVisible?.invoke() == true }
        if (!main.post(check)) return false
        return try {
            check.get(1, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            false
        } finally {
            main.removeCallbacks(check)
            check.cancel(false)
        }
    }

    private fun visibleText(message: MessageMetadata, talker: String) =
        message.talker == talker && message.type == 1 && message.messageId > 0 && message.content.isNotBlank() &&
            (message.isSend == 0 || (message.isSend == 1 && message.serverId != 0L))

    private fun sentText(message: MessageMetadata, talker: String) =
        message.isSend == 1 && visibleText(message, talker)

    private fun collect(ctx: Context, talker: String, rows: List<Row>, version: Long) {
        val anchor = rows.lastOrNull { visibleText(it.message, talker) }?.message ?: return
        val account = ReplyDatabaseHistory.replyAccount(ReplyContext(talker, emptyList(),
            historyAnchor = ReplyHistoryAnchor.from(anchor))) ?: return
        val name = ReplyDatabaseHistory.contactLabel(account, talker).orEmpty()
        val args = Bundle().apply { putString("talker", talker); putString("name", name) }
        val state = SettingsTransport.call(ctx, "conversation_state", account, args) ?: return
        val since = state.getLong("since")
        if (since <= 0) return
        val from = state.getLong("from")
        val eligible = rows.filter { sentText(it.message, talker) && it.message.createdAt >= since }
        if (eligible.isEmpty()) return
        val page = MyVoiceBridge.markFilled(ctx, account, ReplyContext(talker, eligible.map { (_, m) ->
            ReplyMessage(m.messageId, "我", m.createdAt, m.content, ownPlainText = true)
        }))
        val authored = page.messages.filter { VoiceTurns.isAuthored(page, it) }.map { it.id }.toSet()
        val data = encode(talker, name, rows, since, authored)
        args.putLong("since", since)
        args.putLong("from", from)
        args.putLong("until", maxOf(from, eligible.maxOf { it.message.messageId }))
        args.putString("rows", data.toString())
        if (isCurrentPage(version)) SettingsTransport.call(ctx, "conversation_collect", account, args)
    }

    internal fun encode(talker: String, name: String, rows: List<Row>, since: Long, authored: Set<Long>): JSONArray {
        val positions = rows.filter { it.message.talker == talker }.associate { it.position to it.message }
        fun peerAt(position: Int): JSONObject? {
            val m = positions[position] ?: return null
            if (m.isSend != 0 || m.type != 1 || m.messageId <= 0 || m.createdAt < since || m.content.isBlank()) return null
            return JSONObject().put("id", m.messageId).put("time", m.createdAt).put("speaker", "对方")
                .put("text", m.content.take(2000)).put("complete", m.content.length <= 2000)
        }
        return JSONArray(rows.filter { sentText(it.message, talker) && it.message.createdAt >= since }
            .distinctBy { it.message.messageId }.sortedBy { it.message.messageId }.map { (position, m) ->
                JSONObject().put("talker", talker).put("name", name).put("id", m.messageId)
                    .put("time", m.createdAt).put("text", m.content.take(2000)).put("complete", m.content.length <= 2000)
                    .put("authored", m.messageId in authored)
                    .put("before", peerAt(position - 1)).put("after", peerAt(position + 1))
            })
    }
}
