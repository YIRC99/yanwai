package dev.jev.wechatmood.reply

data class RememberedReply(val context: ReplyContext, val suggestion: ReplySuggestion,
    val direction: String = "", val focusMessageId: Long? = null,
    val relationship: ReplyRelationship = ReplyRelationship.UNSPECIFIED, val selectedPart: Int = 0,
    val topics: TopicBatch? = null, val customRelationship: String = "",
    val selectedBubble: Int = 0, val filledAt: Long? = null, val continuedAt: Long? = null)

/** Successful replies only. Never persisted, logged, or shared across conversations. */
class ReplyHistory(private val capacity: Int = 12) {
    init { require(capacity > 0) }
    private val replies = LinkedHashMap<Pair<String, String>, RememberedReply>(capacity, 0.75f, true)
    fun remember(reply: RememberedReply, accountScope: String = "") {
        replies[accountScope to reply.context.talker] = reply
        while (replies.size > capacity) replies.remove(replies.keys.first())
    }
    fun recall(talker: String, focusMessageId: Long? = null, accountScope: String = ""): RememberedReply? =
        replies[accountScope to talker]?.takeIf { focusMessageId == null || it.focusMessageId == focusMessageId }
    fun clear() { replies.clear() }
    companion object { val process = ReplyHistory() }
}
