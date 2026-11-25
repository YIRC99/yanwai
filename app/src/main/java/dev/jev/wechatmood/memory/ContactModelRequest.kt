package dev.jev.wechatmood.memory

import dev.jev.wechatmood.reply.ReplySettings
import org.json.JSONObject

/** The actual escaped API payload, including previous profiles and examples, must fit this budget. */
internal data class ContactModelRequest(val batch: ContactBatch, val messages: List<MemoryMessage>,
    val known: List<MemoryFact>, val payload: JSONObject) {
    companion object {
        const val MAX_CHARS = 16_000
        fun prepare(config: ReplySettings, candidates: ContactBatch, facts: List<MemoryFact>,
            own: String, peer: String): ContactModelRequest {
            val relevant = MemoryTurn.relevant(facts, candidates.messages())
            val ordered = (relevant + facts.sortedByDescending { it.time }).distinctBy { it.key }
            var left = 2000
            val known = ordered.filter { fact ->
                val size = fact.json().toString().length
                if (size > left) false else { left -= size; true }
            }.take(12)
            fun payload(batch: ContactBatch, messages: List<MemoryMessage>) =
                ConversationBatchProtocol.request(config, messages, batch.authoredOwn, known, own, peer)
            val batch = candidates.fitting { payload(it, it.messages()).toString().length <= MAX_CHARS }
            var messages = batch.messages()
            var request = payload(batch, messages)
            // One row with many escaped characters can itself be oversized.
            while (request.toString().length > MAX_CHARS) {
                val longest = messages.maxOf { it.text.length }
                check(longest > 1) { "模型配置过长" }
                val limit = longest / 2
                messages = messages.map { if (it.text.length > limit) it.copy(text = it.text.take(limit), complete = false) else it }
                request = payload(batch, messages)
            }
            return ContactModelRequest(batch, messages, known, request)
        }
    }
}
