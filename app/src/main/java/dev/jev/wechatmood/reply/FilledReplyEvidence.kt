package dev.jev.wechatmood.reply

import dev.jev.wechatmood.core.AnalysisCacheKey

/** A filled draft is only evidence for a later matching outgoing message in the same chat. */
internal object FilledReplyEvidence {
    private const val SEND_WINDOW_MS = 15 * 60 * 1000L
    private fun hash(talker: String, text: String) = AnalysisCacheKey.digest("filled", talker, text.trim())

    fun append(records: String, talker: String, text: String, time: Long): String =
        (records.lineSequence().filter(String::isNotBlank).toList() + "$time:${hash(talker, text)}")
            .takeLast(256).joinToString("\n")

    fun match(records: String, page: ReplyContext): Set<Long> {
        val timestamps = mutableMapOf<String, MutableList<Long>>()
        for (record in records.lineSequence()) {
            val time = record.substringBefore(':').toLongOrNull() ?: continue
            timestamps.getOrPut(record.substringAfter(':')) { mutableListOf() }.add(time)
        }
        return buildSet {
            for (message in page.messages) {
                if (!message.ownPlainText || message.speaker != "我" || message.id <= 0) continue
                val times = timestamps[hash(page.talker, message.text)] ?: continue
                val match = times.indexOfLast { message.time - it in 0..SEND_WINDOW_MS }
                if (match >= 0) {
                    add(message.id)
                    times.removeAt(match)
                }
            }
        }
    }
}
