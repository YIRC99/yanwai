package dev.jev.wechatmood.hook

import android.content.Context
import android.graphics.Bitmap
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

/** Takes snapshots only from the ordinary, focused foreground chat scan. */
internal object VisibleConversationLearning {
    data class Row(val position: Int, val message: MessageMetadata, val image: String? = null,
        val speakerLabel: String = "")
    private data class Scope(val account: String, val talker: String, val since: Long)

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "yanwai-visible-conversation") }
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var lastPage = emptyList<Row>()
    private var lastAttempt = 0L
    private var pageVersion = 0L
    // Worker-owned acknowledgements avoid repeatedly rendering/compressing the same images.
    private val accepted = linkedMapOf<Scope, LinkedHashSet<Long>>()

    fun observe(context: Context, talker: String, rows: List<Row>,
        captureImages: (Set<Long>) -> Map<Long, Bitmap> = { emptyMap() }, verifyVisible: () -> Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (rows.none { recordable(it.message, talker) } || !verifyVisible()) {
            leave()
            return
        }
        // A stable page still polls for consent changes and retries failed bridge calls.
        if (rows == lastPage && now - lastAttempt < 15_000) return
        lastPage = rows.toList()
        lastAttempt = now
        val version = ++pageVersion
        val observedAt = System.currentTimeMillis()
        val app = context.applicationContext
        val snapshot = rows.toList()
        worker.execute {
            runCatching { collect(app, talker, snapshot, observedAt, version, verifyVisible, captureImages) }
                .onFailure { MoodLog.w("CONVERSATION_COLLECT_FAILED " + it.javaClass.simpleName) }
        }
    }

    fun leave() {
        pageVersion++
        lastPage = emptyList()
    }

    /** Consent is known before pixels are copied; bindings and clipping are checked on the UI thread. */
    private fun captureCurrentImages(version: Long, ids: Set<Long>, verifyVisible: () -> Boolean,
        capture: (Set<Long>) -> Map<Long, Bitmap>): Map<Long, Bitmap> {
        if (ids.isEmpty()) return emptyMap()
        // Serialize cancellation with capture so a timed-out task cannot leak captured bitmaps.
        val lock = Any()
        var expired = false
        var captured = emptyMap<Long, Bitmap>()
        val task = FutureTask {
            synchronized(lock) {
                if (!expired && pageVersion == version && verifyVisible()) captured = capture(ids)
            }
        }
        if (!main.post(task)) return emptyMap()
        return try {
            task.get(1, TimeUnit.SECONDS)
            synchronized(lock) { captured }
        } catch (_: TimeoutException) {
            synchronized(lock) {
                expired = true
                captured.values.forEach { it.recycle() }
                emptyMap()
            }
        } finally {
            main.removeCallbacks(task)
            task.cancel(false)
        }
    }

    private fun recordable(message: MessageMetadata, talker: String) =
        message.talker == talker && message.type in setOf(1, 3) && message.messageId > 0 && message.createdAt > 0 &&
            (message.type != 1 || text(message).isNotBlank()) &&
            (message.isSend == 0 || (message.isSend == 1 && message.serverId != 0L))

    private fun text(message: MessageMetadata): String =
        if (message.isSend == 0 && message.talker.endsWith("@chatroom") &&
            message.speaker() != "对方（群成员未知）") message.content.substringAfter(":\n") else message.content

    private fun collect(ctx: Context, talker: String, rows: List<Row>, observedAt: Long, version: Long,
        verifyVisible: () -> Boolean, capture: (Set<Long>) -> Map<Long, Bitmap>) {
        val eligible = rows.filter { recordable(it.message, talker) }
        val anchor = eligible.lastOrNull()?.message ?: return
        val account = ReplyDatabaseHistory.replyAccount(ReplyContext(talker, emptyList(),
            historyAnchor = ReplyHistoryAnchor.from(anchor))) ?: return
        val name = ReplyDatabaseHistory.contactLabel(account, talker).orEmpty()
        val args = Bundle().apply { putString("talker", talker); putString("name", name) }
        val state = SettingsTransport.call(ctx, "conversation_state", account, args) ?: return
        val since = state.getLong("since")
        if (since <= 0 || observedAt < since) return
        val scope = Scope(account, talker, since)
        accepted.keys.removeAll { it.account == account && it.talker == talker && it != scope }
        val known = accepted.getOrPut(scope) { linkedSetOf() }
        while (accepted.size > 8) accepted.remove(accepted.keys.first())
        val pending = eligible.filter { it.message.messageId !in known }
        if (pending.isEmpty()) return
        val imageIds = pending.filter { it.message.type == 3 }.map { it.message.messageId }.toSet()
        val bitmaps = captureCurrentImages(version, imageIds, verifyVisible, capture)
        val images = try { bitmaps.mapValues { MediaImage.encodeVisible(it.value) } }
            finally { bitmaps.values.forEach { it.recycle() } }
        val labels = mutableMapOf<String, String>()
        val capturedRows = eligible.map { row ->
            val m = row.message
            val sender = m.speaker()
            val label = if (talker.endsWith("@chatroom") && m.isSend == 0 && row.speakerLabel.isBlank() &&
                sender != "对方（群成员未知）") labels.getOrPut(sender) {
                ReplyDatabaseHistory.contactLabel(account, sender).orEmpty()
            } else row.speakerLabel
            row.copy(image = images[m.messageId], speakerLabel = label)
        }
        val page = MyVoiceBridge.markFilled(ctx, account, ReplyContext(talker,
            pending.filter { it.message.type == 1 && it.message.isSend == 1 }.map { row ->
                val m = row.message
                ReplyMessage(m.messageId, "我", m.createdAt, text(m), ownPlainText = true)
            }))
        val authored = page.messages.filter { VoiceTurns.isAuthored(page, it) }.map { it.id }.toSet()
        val encoded = encode(talker, name, capturedRows, since, authored, observedAt)
        val data = JSONArray((0 until encoded.length()).map { encoded.getJSONObject(it) }
            .filter { it.getLong("id") !in known })
        args.putLong("since", since)
        args.putLong("from", state.getLong("from"))
        for (chunk in chunks(data)) {
            args.putLong("until", maxOf(state.getLong("from"),
                (0 until chunk.length()).maxOf { chunk.getJSONObject(it).getLong("id") }))
            args.putString("rows", chunk.toString())
            // The visible snapshot remains valid after scrolling. The provider atomically checks consent again.
            val result = SettingsTransport.call(ctx, "conversation_collect", account, args) ?: return
            if (!result.getBoolean("success") || result.getLong("since") != since) return
            known.addAll(result.getLongArray("acceptedIds")?.toList().orEmpty())
            while (known.size > 4096) known.remove(known.first())
        }
    }

    internal fun encode(talker: String, name: String, rows: List<Row>, since: Long, authored: Set<Long>,
        observedAt: Long = System.currentTimeMillis()): JSONArray {
        if (since <= 0 || observedAt < since) return JSONArray()
        val eligible = rows.filter { row -> recordable(row.message, talker) &&
            (row.message.type == 1 || validImage(row.image)) }.distinctBy { it.message.messageId }.sortedBy { it.position }
        val positions = eligible.associate { it.position to it.message }
        return JSONArray(eligible.map { row ->
            val m = row.message
            val isImage = m.type != 1
            val body = if (isImage) "[图片]" else text(m)
            val speaker = when {
                m.isSend == 1 -> "我"
                !talker.endsWith("@chatroom") -> "对方"
                else -> "群成员 · " + row.speakerLabel.trim().ifBlank {
                    m.speaker().takeUnless { it == "对方（群成员未知）" } ?: "未知"
                }.take(64)
            }
            val previous = positions[row.position - 1]?.takeIf { it.messageId < m.messageId && it.createdAt <= m.createdAt }
            JSONObject().put("talker", talker).put("name", name.take(64)).put("id", m.messageId)
                .put("time", m.createdAt).put("observedAt", observedAt).put("speaker", speaker)
                .put("text", body.take(2000)).put("complete", body.length <= 2000)
                .put("previousId", previous?.messageId ?: 0).put("kind", if (isImage) "image" else "text")
                .put("authored", !isImage && m.isSend == 1 && m.messageId in authored)
                .apply { if (isImage) put("image", row.image) }
        })
    }

    private fun validImage(image: String?): Boolean = image != null && image.length <= 200_000 &&
        image.matches(Regex("data:image/jpeg;base64,[A-Za-z0-9+/]+={0,2}"))

    /** Binder carries UTF-16 strings: keep well below its shared transaction limit. */
    internal fun chunks(data: JSONArray): List<JSONArray> {
        val result = mutableListOf<JSONArray>()
        var chunk = JSONArray()
        var chars = 2
        for (index in 0 until data.length()) {
            val row = data.getJSONObject(index)
            val size = row.toString().length
            if (size + 2 > 250_000) continue
            if (chunk.length() > 0 && (chars + size + 1 > 250_000 || chunk.length() >= 100)) {
                result += chunk
                chunk = JSONArray()
                chars = 2
            }
            if (chunk.length() > 0) chars++
            chunk.put(row)
            chars += size
        }
        if (chunk.length() > 0) result += chunk
        return result
    }
}
