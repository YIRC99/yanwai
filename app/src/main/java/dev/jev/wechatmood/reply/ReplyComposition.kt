package dev.jev.wechatmood.reply

/** Local editor state. Opening, selecting and changing roles never initiate a request. */
class ReplyComposition(remembered: RememberedReply? = null, identity: ReplyIdentitySetting = ReplyIdentitySetting(),
    preferredLimit: Int = ReplyHistoryLimit.DEFAULT, var background: ContactBackground = ContactBackground()) {
    var relationship = identity.relationship
    var customRelationship = identity.customText
    val activeCustomRelationship: String get() = relationship.customValue(customRelationship)
    val hasValidRelationship: Boolean get() = relationship != ReplyRelationship.OTHER || activeCustomRelationship.isNotBlank()
    var historyLimit = preferredLimit.also { require(ReplyHistoryLimit.valid(it)) }
        set(value) { require(ReplyHistoryLimit.valid(value)); field = value }
    var result: RememberedReply? = remembered?.copy(selectedPart = remembered.selectedPart.coerceIn(0, remembered.suggestion.parts.lastIndex))
        private set
    val selectedPart: Int get() = result?.selectedPart ?: 0
    val canUse: Boolean get() = hasValidRelationship && result?.context?.background == background && result?.relationship == relationship &&
        result?.customRelationship == activeCustomRelationship && result?.context?.requestedMessages == historyLimit
    val bubbles: List<String> get() = result?.suggestion?.bubbles(selectedPart).orEmpty()
    val selectedBubble: Int get() = result?.selectedBubble ?: 0
    val selectedText: String? get() = if (canUse) bubbles.getOrNull(selectedBubble) else null
    val fillBoundary: Long? get() = result?.let { it.continuedAt ?: it.context.latestLoadedId }
    val previousText: String get() = result?.takeIf { canUse }?.suggestion?.text.orEmpty()

    fun select(index: Int, bubble: Int = 0) {
        val current = requireNotNull(result)
        require(index in current.suggestion.parts.indices)
        require(bubble in current.suggestion.bubbles(index).indices)
        if (current.selectedPart == index && current.selectedBubble == bubble) return
        result = current.copy(selectedPart = index, selectedBubble = bubble, filledAt = null)
    }

    fun markFilled(boundary: Long) {
        val current = result ?: return
        if (bubbles.size > 1 && selectedText != null) result = current.copy(filledAt = boundary)
    }

    /** Filling the editor does not prove a send. Advance only after seeing the outgoing bubble in this chat. */
    fun resumeBubbles(page: ReplyContext, editorText: String) {
        val current = result ?: return
        val anchor = current.filledAt ?: return
        if (editorText.isNotEmpty() || page.talker != current.context.talker || !canUse) return
        val sent = page.messages.filter { it.id > anchor }.singleOrNull() ?: return
        if (sent.id != page.latestLoadedId || !sent.ownPlainText || sent.speaker != "我") return
        // A different outgoing text may be the user's edit. Let them choose what (if anything) follows.
        val next = if (sent.text == selectedText) selectedBubble + 1 else -1
        result = current.copy(selectedBubble = next, filledAt = null, continuedAt = sent.id)
    }

    fun accept(context: ReplyContext, suggestion: ReplySuggestion, direction: String, focusMessageId: Long?,
        requestedRelationship: ReplyRelationship, requestedCustomRelationship: String = ""): Boolean {
        if (!hasValidRelationship || context.background != background || requestedRelationship != relationship || context.requestedMessages != historyLimit ||
            requestedRelationship.customValue(requestedCustomRelationship) != activeCustomRelationship) return false
        result = RememberedReply(context, suggestion, direction, focusMessageId, requestedRelationship, customRelationship = activeCustomRelationship)
        return true
    }

    fun acceptTopics(context: ReplyContext, topics: List<TopicSuggestion>, key: TopicKey, focusMessageId: Long?): Boolean {
        if (!hasValidRelationship || context.background != background || key.fingerprint != context.fingerprint || key.limit != historyLimit || context.requestedMessages != historyLimit ||
            key.relationship != relationship || key.customRelationship != activeCustomRelationship) return false
        val batch = TopicBatch(key, topics.toList())
        result = RememberedReply(context, batch.current.asReply(), key.notes, focusMessageId, relationship, topics = batch,
            customRelationship = activeCustomRelationship)
        return true
    }

    fun nextTopic(key: TopicKey): Boolean {
        val current = result ?: return false
        val batch = current.topics?.takeIf { canUse && it.key == key }?.next() ?: return false
        result = current.copy(suggestion = batch.current.asReply(), selectedPart = 0, topics = batch)
        return true
    }
}
