package dev.jev.wechatmood.hook

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.VoiceSample
import dev.jev.wechatmood.reply.VoiceTurns
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray

internal object AutoVoiceCollector {
    private const val FIELDS = "msgId, type, isSend, content, talker, createTime, imgPath, msgSvrId"
    private const val BATCH = 32
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "yanwai-voice-collector") }

    fun start(context: Context) {
        worker.scheduleWithFixedDelay({
            runCatching {
                for ((account, query) in ReplyDatabaseHistory.voiceSources()) {
                    runCatching { collect(context, account, query) }
                        .onFailure { MoodLog.w("VOICE_COLLECT_FAILED " + it.javaClass.simpleName) }
                }
            }
        }, 3, 30, TimeUnit.SECONDS)
    }

    private fun collect(ctx: Context, account: String, history: ReplyDatabaseHistory.VoiceHistory) {
        val state = SettingsTransport.call(ctx, "my_voice_auto_state", account, null) ?: return
        val since = state.getLong("since")
        if (since <= 0) return
        val from = state.getLong("from")
        // Snapshot an upper boundary before reading, so new arrivals survive this checkpoint.
        val source = history.rows
        val upper = history.newestId()
        if (upper <= from) return
        val outgoing = source.query("SELECT $FIELDS FROM message WHERE msgId > ? AND msgId <= ? " +
            "AND createTime >= ? AND type = 1 AND isSend = 1 ORDER BY msgId LIMIT $BATCH",
            arrayOf(from.toString(), upper.toString(), since.toString()))
        val samples = related(outgoing, since, { own ->
            source.query("SELECT $FIELDS FROM message WHERE talker = ? AND msgId < ? ORDER BY msgId DESC LIMIT 1",
                arrayOf(own.talker, own.messageId.toString())).singleOrNull()
        }, { page -> MyVoiceBridge.markFilled(ctx, account, page) })
        val data = Bundle().apply {
            putLong("since", since)
            putLong("from", from)
            putLong("until", if (outgoing.size == BATCH) outgoing.last().messageId else upper)
            putString("rows", JSONArray(samples.map { it.encode() }).toString())
        }
        SettingsTransport.call(ctx, "my_voice_auto_collect", account, data)
    }

    internal fun related(rows: List<MessageMetadata>, since: Long,
        preceding: (MessageMetadata) -> MessageMetadata?, markFilled: (ReplyContext) -> ReplyContext): List<VoiceSample> {
        val samples = mutableListOf<VoiceSample>()
        val eligible = rows.filter { it.messageId > 0 && it.talker.isNotBlank() && it.type == 1 &&
            it.isSend == 1 && it.createdAt >= since && it.content.isNotBlank() && it.content.length <= 500 }
        for ((talker, group) in eligible.groupBy { it.talker }) {
            val page = markFilled(ReplyContext(talker, group.map {
                ReplyMessage(it.messageId, "我", it.createdAt, it.content, ownPlainText = true)
            }))
            val authored = page.messages.filter { VoiceTurns.isAuthored(page, it) }.mapTo(mutableSetOf()) { it.id }
            for (own in group) {
                if (own.messageId !in authored) continue
                val prev = preceding(own)?.takeIf { it.talker == talker && it.type == 1 &&
                    it.createdAt in since..own.createdAt && VoiceTurns.adjacent(it.createdAt, own.createdAt) }
                val incoming = prev?.takeIf { it.isSend == 0 }?.let {
                    ReplyContext.collect(talker, listOf(it)).messages.singleOrNull()?.text?.take(240)
                }.orEmpty()
                val previousOwn = prev?.takeIf { it.isSend == 1 }
                samples += VoiceSample(own.messageId, previousOwn?.messageId ?: 0, own.createdAt,
                    own.content, incoming, prev?.createdAt?.takeIf { incoming.isNotEmpty() } ?: 0)
            }
        }
        return samples.sortedBy { it.id }
    }
}
