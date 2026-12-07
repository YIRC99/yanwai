package dev.jev.wechatmood.memory

import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyRequestFailure
import org.json.JSONObject

/** Text and encoded thumbnails have separate budgets; a queued sample always stays together. */
internal data class ContactModelRequest(val batch: ContactBatch, val messages: List<MemoryMessage>,
    val known: List<MemoryFact>, val payload: JSONObject) {
    companion object {
        const val MAX_CHARS = 16_000
        private const val MAX_IMAGES = 4
        private const val MAX_IMAGE_CHARS = 200_000
        private const val MAX_BATCH_IMAGE_CHARS = 600_000
        private val imageHeaders = setOf("data:image/jpeg;base64", "data:image/png;base64", "data:image/webp;base64")
        fun prepare(config: ReplySettings, candidates: ContactBatch, facts: List<MemoryFact>,
            own: String, includeImages: Boolean = true,
            track: LearningTrack? = null,
            imageLoader: (String) -> String? = { null }): ContactModelRequest {
            val known = if (track == LearningTrack.STYLE) emptyList() else {
                val chosen = if (facts.size <= MemoryTurn.STABLE_FACT_LIMIT) {
                    facts
                } else {
                    val relevant = MemoryTurn.relevant(facts, candidates.messages())
                    (relevant + facts.sortedByDescending { it.time }).distinctBy { it.key }.take(MemoryTurn.STABLE_FACT_LIMIT)
                }
                val stable = chosen.sortedWith(compareBy({ it.speaker }, { it.topic.trim().lowercase() }, { it.messageId }))
                var left = 2400
                stable.filter { fact ->
                    // Compact wire format drops raw quote, so estimate by topic + text + metadata.
                    val size = fact.topic.length + fact.text.length + 48
                    if (size > left) false else { left -= size; true }
                }
            }
            val images = mutableMapOf<String, String?>()
            fun load(token: String): String? {
                if (token !in images) images[token] = imageLoader(token)?.takeIf { uri ->
                    val comma = uri.indexOf(',')
                    uri.length <= MAX_IMAGE_CHARS && comma in 1 until uri.lastIndex && uri.substring(0, comma) in imageHeaders
                }
                return images[token]
            }
            fun payload(batch: ContactBatch, messages: List<MemoryMessage>, imageData: (String) -> String) =
                ConversationBatchProtocol.request(config, messages, batch.authoredOwn, known, own, track, imageData)
            fun submitted(batch: ContactBatch): List<MemoryMessage> {
                val messages = batch.messages()
                if (includeImages) return messages
                val texts = messages.filter { it.image == null }
                val ids = texts.map { it.id }.toSet()
                return texts.map { if (it.previousId in ids) it else it.copy(previousId = 0) }
            }
            // Empty image_url values measure the actual escaped JSON overhead without charging pixels as text.
            val batch = candidates.fitting { candidate ->
                val messages = submitted(candidate)
                val tokens = messages.mapNotNull { it.image }
                tokens.size <= MAX_IMAGES && payload(candidate, messages) { "" }.toString().length <= MAX_CHARS &&
                    tokens.sumOf { load(it)?.length ?: return@fitting false } <= MAX_BATCH_IMAGE_CHARS
            }
            var messages = submitted(batch)
            // One row with many escaped characters can itself be oversized.
            while (payload(batch, messages) { "" }.toString().length > MAX_CHARS) {
                val longest = messages.maxOf { it.text.length }
                check(longest > 1) { "模型配置过长" }
                val limit = longest / 2
                messages = messages.map { if (it.text.length > limit) it.copy(text = it.text.take(limit), complete = false) else it }
            }
            val request = payload(batch, messages) { load(it) ?: throw ReplyRequestFailure(ReplyFailureKind.IMAGE_UNAVAILABLE) }
            return ContactModelRequest(batch, messages, known, request)
        }
    }
}
