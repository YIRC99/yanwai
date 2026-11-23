package dev.jev.wechatmood.preview

import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.reply.ReplySuggestion

/** Only notification text is used for pre-drafting. The host checks the last incoming message before display. */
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
    data class Draft(val notice: Notice, val reply: ReplySuggestion? = null, val failed: Boolean = false, val used: Boolean = false)
    private val drafts = mutableMapOf<String, Draft>()

    @Synchronized fun begin(key: String, notice: Notice, now: Long): Boolean {
        drafts.entries.removeAll { now - it.value.notice.time > TTL }
        if (now - notice.time !in -60_000L..TTL) return false
        val previous = drafts[key]?.notice
        if (previous != null && (notice.time < previous.time ||
                (previous.digest == notice.digest && notice.time - previous.time < 8_000L))) return false
        drafts[key] = Draft(notice)
        return true
    }
    @Synchronized fun finish(key: String, notice: Notice, reply: ReplySuggestion?) {
        if (drafts[key]?.notice == notice) drafts[key] = Draft(notice, reply, reply == null)
    }
    @Synchronized fun match(key: String, digest: String, messageTime: Long, now: Long): Draft? =
        drafts[key]?.takeIf { !it.failed && it.notice.digest == digest && now - it.notice.time <= TTL &&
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
