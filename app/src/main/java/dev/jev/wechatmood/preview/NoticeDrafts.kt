package dev.jev.wechatmood.preview

import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.reply.ReplySuggestion

/** One incoming text, observed in the conversation or delivered by Android. */
internal data class Notice(val title: String, val text: String, val time: Long) {
    val digest = AnalysisCacheKey.digest(text)
    companion object {
        fun recipient(contacts: Map<String, String>, title: String): String? =
            contacts.entries.singleOrNull { it.value == title }?.key
        private val count = Regex("^\\[\\d+条(?:新?消息)?]\\s*")
        private val hidden = Regex("^(?:你)?收到(?:了)?(?:一条|\\d+条)?(?:新的?)?消息[。！!]?$")
        fun parse(title: String, body: String, time: Long): Notice? {
            val name = title.trim()
            val content = body.trim().replaceFirst(count, "").trim()
            val text = content.removePrefix("$name: ").removePrefix("$name：").trim()
            if (name.isEmpty() || name in setOf("微信", "WeChat") || text.length !in 1..2000 ||
                hidden.matches(text) || (text.startsWith("[") && text.endsWith("]")) || time <= 0) return null
            return Notice(name, text, time)
        }
    }
}

internal class NoticeDrafts {
    data class Draft(val notice: Notice, val reply: ReplySuggestion? = null, val failed: Boolean = false,
        val used: Boolean = false, val messageId: Long? = null, val notificationTime: Long? = null)
    private val drafts = mutableMapOf<String, Draft>()

    @Synchronized fun begin(key: String, notice: Notice, now: Long, messageId: Long? = null): Boolean {
        drafts.entries.removeAll { now - it.value.notice.time > TTL }
        if (now - notice.time !in -60_000L..TTL) return false
        val last = drafts[key]
        if (last != null && last.notice.digest == notice.digest) {
            val same = when {
                messageId != null && last.messageId != null -> messageId == last.messageId
                messageId == null && last.notificationTime != null -> kotlin.math.abs(notice.time - last.notificationTime) < 8_000L
                else -> kotlin.math.abs(notice.time - last.notice.time) <= 90_000L
            }
            if (same) {
                drafts[key] = last.copy(messageId = last.messageId ?: messageId,
                    notificationTime = last.notificationTime ?: notice.time.takeIf { messageId == null })
                return false
            }
        }
        if (last != null && notice.time < last.notice.time &&
            !(messageId != null && last.messageId != null && messageId > last.messageId)) return false
        drafts[key] = Draft(notice, messageId = messageId, notificationTime = notice.time.takeIf { messageId == null })
        return true
    }
    @Synchronized fun finish(key: String, notice: Notice, reply: ReplySuggestion?) {
        val last = drafts[key] ?: return
        if (last.notice === notice) drafts[key] = last.copy(reply = reply, failed = reply == null)
    }
    @Synchronized fun match(key: String, digest: String, messageTime: Long, now: Long, messageId: Long? = null): Draft? =
        drafts[key]?.takeIf { !it.failed && it.notice.digest == digest && now - it.notice.time <= TTL &&
            (messageId == null || it.messageId == null || it.messageId == messageId) &&
            kotlin.math.abs(it.notice.time - messageTime) <= 90_000L }
    @Synchronized fun remove(key: String) { drafts.remove(key) }
    @Synchronized fun markUsed(key: String, digest: String, time: Long) {
        val draft = drafts[key] ?: return
        if (draft.reply != null && draft.notice.time == time && draft.notice.digest == digest)
            drafts[key] = draft.copy(used = true)
    }
    @Synchronized fun clear() = drafts.clear()

    companion object { const val TTL = 15 * 60_000L }
}
