package dev.jev.wechatmood.reply

import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.memory.MemoryTurn
import org.json.JSONArray
import org.json.JSONObject

/**
 * Maintains short-lived multi-turn sessions for reply suggestions and topic generation.
 *
 * When the user clicks "regenerate", adds a direction, asks for another topic batch, or gets a few
 * new chat messages within the active window, we append a compact follow-up user turn on top of
 * the exact previous messages array so provider KV prefix caches hit 85%-95%+.
 */
class ReplyConversationCache(
    private val maxSessions: Int = MAX_SESSIONS,
    private val maxTurns: Int = MAX_TURNS,
    private val ttlMs: Long = SESSION_TTL_MS,
) {
    internal data class Key(
        val endpoint: String,
        val model: String,
        val mode: String,
        val talker: String,
        val relationship: ReplyRelationship,
        val customRelationship: String,
        val backgroundRevision: String,
        val memoryFingerprint: String,
        val personalStyleHash: String,
        val requestedMessages: Int,
    )

    internal data class MessageEntry(val role: String, val content: String)

    private data class Session(
        val messages: List<MessageEntry>,
        val sentIds: Set<Long>,
        val lastMessageId: Long,
        val turns: Int,
        val updatedAtMs: Long,
    )

    internal data class Continuation(
        val payload: JSONObject,
        val baseMessages: List<MessageEntry>,
        val userContent: String,
        val newMessageIds: Set<Long>,
        val latestMessageId: Long,
    )

    private val lock = Any()
    private val sessions = LinkedHashMap<Key, Session>(maxSessions + 1, 0.75f, true)

    internal fun keyFor(
        settings: ReplySettings,
        mode: String,
        context: ReplyContext,
        relationship: ReplyRelationship,
        customRelationship: String,
        memory: MemoryTurn?,
    ): Key = Key(
        endpoint = settings.endpoint,
        model = settings.model,
        mode = mode,
        talker = context.talker,
        relationship = relationship,
        customRelationship = relationship.customValue(customRelationship),
        backgroundRevision = context.background.revision,
        memoryFingerprint = memory?.fingerprint().orEmpty(),
        personalStyleHash = AnalysisCacheKey.digest(context.personalStyle.take(2000)),
        requestedMessages = context.requestedMessages,
    )

    internal fun tryContinuation(
        key: Key,
        settings: ReplySettings,
        context: ReplyContext,
        stream: Boolean,
        maxTokens: Int,
        buildFollowUp: (List<ReplyMessage>) -> String,
        nowMs: Long = System.currentTimeMillis(),
    ): Continuation? {
        if (context.targetImageDataUri != null) return null
        val session = synchronized(lock) {
            sessions[key]?.takeIf { nowMs - it.updatedAtMs <= ttlMs && it.turns < maxTurns }
        } ?: return null

        val newMessages = incrementalMessages(session, context.messages) ?: return null
        val userContent = buildFollowUp(newMessages)
        val messages = JSONArray()
        for (entry in session.messages) {
            messages.put(JSONObject().put("role", entry.role).put("content", entry.content))
        }
        messages.put(JSONObject().put("role", "user").put("content", userContent))
        val payload = dev.jev.wechatmood.analysis.AnalysisThinking.apply(
            settings,
            JSONObject()
                .put("model", settings.model)
                .put("stream", stream)
                .put("max_tokens", maxTokens)
                .put("temperature", 0.7)
                .put("messages", messages),
        )
        return Continuation(
            payload = payload,
            baseMessages = session.messages,
            userContent = userContent,
            newMessageIds = newMessages.mapNotNull { it.id.takeIf { id -> id > 0 } }.toSet(),
            latestMessageId = maxOf(session.lastMessageId, newMessages.maxOfOrNull { it.id } ?: 0L),
        )
    }

    internal fun recordInitial(
        key: Key,
        sentPayload: JSONObject,
        context: ReplyContext,
        assistantContent: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (context.targetImageDataUri != null || assistantContent.isBlank()) return
        val arr = sentPayload.optJSONArray("messages") ?: return
        if (arr.length() < 2) return
        val system = arr.optJSONObject(0)?.optString("content")?.takeIf { it.isNotBlank() } ?: return
        val userObj = arr.optJSONObject(1) ?: return
        val user = userObj.opt("content") as? String ?: return
        val ids = context.messages.mapNotNull { it.id.takeIf { id -> id > 0 } }.toSet()
        if (ids.isEmpty()) return
        synchronized(lock) {
            sessions[key] = Session(
                messages = listOf(
                    MessageEntry("system", system),
                    MessageEntry("user", user),
                    MessageEntry("assistant", assistantContent),
                ),
                sentIds = ids,
                lastMessageId = context.messages.maxOfOrNull { it.id } ?: 0L,
                turns = 1,
                updatedAtMs = nowMs,
            )
            trim()
        }
    }

    internal fun recordContinuation(
        key: Key,
        continuation: Continuation,
        assistantContent: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (assistantContent.isBlank()) return
        synchronized(lock) {
            val prev = sessions[key] ?: return
            sessions[key] = Session(
                messages = continuation.baseMessages +
                    MessageEntry("user", continuation.userContent) +
                    MessageEntry("assistant", assistantContent),
                sentIds = prev.sentIds + continuation.newMessageIds,
                lastMessageId = maxOf(prev.lastMessageId, continuation.latestMessageId),
                turns = prev.turns + 1,
                updatedAtMs = nowMs,
            )
            trim()
        }
    }

    internal fun invalidate(key: Key) { synchronized(lock) { sessions.remove(key) } }

    fun invalidateConversation(talker: String) = synchronized(lock) {
        sessions.keys.removeAll { it.talker == talker }
    }

    fun clear() = synchronized(lock) { sessions.clear() }

    private fun incrementalMessages(session: Session, current: List<ReplyMessage>): List<ReplyMessage>? {
        if (current.isEmpty() || session.sentIds.isEmpty()) return null
        val currentIds = current.mapNotNull { it.id.takeIf { id -> id > 0 } }
        if (currentIds.size != current.size) return null
        // Must overlap with prior conversation so we never continue across a history jump.
        if (currentIds.none { it in session.sentIds }) return null
        val added = current.filter { it.id !in session.sentIds }
        // Only allow strictly forward additions (and bounded count).
        if (added.any { it.id <= session.lastMessageId }) return null
        if (added.size > MAX_INCREMENTAL_MESSAGES) return null
        return added
    }

    private fun trim() {
        while (sessions.size > maxSessions) {
            val oldest = sessions.keys.firstOrNull() ?: break
            sessions.remove(oldest)
        }
    }

    companion object {
        const val MAX_SESSIONS = 4
        const val MAX_TURNS = 6
        const val MAX_INCREMENTAL_MESSAGES = 12
        const val SESSION_TTL_MS = 15 * 60_000L
    }
}
