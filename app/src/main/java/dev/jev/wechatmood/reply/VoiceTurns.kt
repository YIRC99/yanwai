package dev.jev.wechatmood.reply

import org.json.JSONArray
import org.json.JSONObject

internal object VoiceTurns {
    // Old lessons have no timestamps. They can supply wording, but adjacency alone is weak
    // evidence of a burst. For dated messages, break a run after a long pause.
    fun adjacent(earlier: Long, later: Long): Boolean =
        earlier <= 0 || later <= 0 || later - earlier in 0L..5 * 60_000L

    fun isAuthored(context: ReplyContext, message: ReplyMessage): Boolean =
        message.speaker == "我" && message.ownPlainText && message.voice == null && message.text.isNotBlank() &&
            !message.text.startsWith("【引用") && message.id !in context.generatedMessageIds &&
            message.text.trim() !in context.generatedStyleTexts

    /** Preserve each observed bubble boundary. Examples point the model to how a thought was
     * actually delivered in this chat; an excluded message must never bridge two runs. */
    fun examples(context: ReplyContext): JSONArray {
        val messages = context.messages
        val examples = mutableListOf<JSONObject>()
        var index = 0
        while (index < messages.size) {
            val first = messages[index]
            if (!isAuthored(context, first)) {
                index++
                continue
            }
            val start = index++
            while (index < messages.size && isAuthored(context, messages[index]) &&
                adjacent(messages[index - 1].time, messages[index].time)) index++
            val run = messages.subList(start, index)
            // Use message IDs for very long turns: the full wording is already in messages.
            val example = JSONObject().put("my_bubble_ids", JSONArray(run.map { it.id }))
            if (run.sumOf { it.text.length } <= 320) example.put("my_bubbles", JSONArray(run.map { it.text }))
            messages.getOrNull(start - 1)?.takeIf { it.speaker != "我" && adjacent(it.time, first.time) }?.let {
                example.put("incoming_id", it.id)
                if (it.text.length <= 140) example.put("incoming", it.text)
            }
            examples.add(example)
        }
        return JSONArray(examples.takeLast(8))
    }
}
