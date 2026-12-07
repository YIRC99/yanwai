package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.memory.MemoryTurn
import dev.jev.wechatmood.reply.ReplyProtocol
import dev.jev.wechatmood.reply.ReplySettings
import org.json.JSONArray
import org.json.JSONObject

/**
 * Maintains short-lived multi-turn LLM analysis sessions per conversation so consecutive analyses
 * reuse an identical message prefix (KV prefix cache) and only send incremental new messages.
 */
internal class AnalysisSessionStore(
    private val maxSessions: Int = MAX_SESSIONS,
    private val maxTurns: Int = MAX_TURNS,
    private val ttlMs: Long = SESSION_TTL_MS,
) {
    internal data class Key(
        val endpoint: String,
        val model: String,
        val route: String,
        val accountScope: String,
        val talker: String,
        val backgroundRevision: String,
        val memoryFingerprint: String,
    )

    internal data class MessageEntry(val role: String, val content: String)

    private data class Session(
        val messages: List<MessageEntry>,
        val sentIds: Set<Long>,
        val lastTargetId: Long,
        val lastTargetTime: Long,
        val lastTargetSpeaker: String,
        val lastBlock: Int,
        val lastTurn: Int,
        val turns: Int,
        val updatedAtMs: Long,
    )

    internal data class PreparedRequest(
        val key: Key,
        val payload: JSONObject,
        val isContinuation: Boolean,
        val baseMessages: List<MessageEntry>,
        val userContent: String,
        val turn: AnalysisState.PreparedLlmTurn,
    )

    private val lock = Any()
    private val sessions = LinkedHashMap<Key, Session>(maxSessions + 1, 0.75f, true)

    fun keyFor(
        settings: ReplySettings,
        route: String,
        input: AnalysisInput,
        memory: MemoryTurn?,
    ): Key = Key(
        endpoint = settings.endpoint,
        model = settings.model,
        route = route,
        accountScope = input.accountScope.orEmpty(),
        talker = input.talker,
        backgroundRevision = input.background.revision,
        memoryFingerprint = memory?.fingerprint().orEmpty(),
    )

    fun prepare(
        key: Key,
        input: AnalysisInput,
        settings: ReplySettings,
        systemPrompt: String,
        memory: MemoryTurn?,
        nowMs: Long = System.currentTimeMillis(),
        allowContinuation: Boolean = true,
    ): PreparedRequest {
        val existing = if (allowContinuation) synchronized(lock) {
            sessions[key]?.takeIf { session -> canContinue(session, input, nowMs) }
        } else null

        if (existing != null) {
            val delta = AnalysisState.buildDeltaForLlm(
                input = input,
                sentIds = existing.sentIds,
                lastSentTime = existing.lastTargetTime,
                lastSentSpeaker = existing.lastTargetSpeaker,
                startBlock = existing.lastBlock,
                startTurn = existing.lastTurn,
            )
            val userContent = delta.json.toString()
            val messages = JSONArray()
            for (entry in existing.messages) {
                messages.put(JSONObject().put("role", entry.role).put("content", entry.content))
            }
            messages.put(JSONObject().put("role", "user").put("content", userContent))
            val payload = AnalysisThinking.apply(
                settings,
                JSONObject().put("model", settings.model).put("stream", false).put("messages", messages),
            )
            return PreparedRequest(
                key = key,
                payload = payload,
                isContinuation = true,
                baseMessages = existing.messages,
                userContent = userContent,
                turn = delta,
            )
        }

        val fresh = AnalysisState.buildForLlm(input)
        val rawPayload = AnalysisThinking.apply(
            settings,
            JSONObject().put("model", settings.model).put("stream", false).put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", systemPrompt))
                .put(JSONObject().put("role", "user").put("content", fresh.json.toString()))),
        )
        memory?.decorate(rawPayload)
        val userContent = rawPayload.getJSONArray("messages").getJSONObject(1).getString("content")
        val base = listOf(MessageEntry("system", systemPrompt))
        return PreparedRequest(
            key = key,
            payload = rawPayload,
            isContinuation = false,
            baseMessages = base,
            userContent = userContent,
            turn = fresh,
        )
    }

    fun commit(prepared: PreparedRequest, responseBody: String, nowMs: Long = System.currentTimeMillis()) {
        if (prepared.turn.targetId <= 0L) return
        val assistantContent = extractAssistantContent(responseBody) ?: return
        val nextMessages = prepared.baseMessages +
            MessageEntry("user", prepared.userContent) +
            MessageEntry("assistant", assistantContent)
        synchronized(lock) {
            val previous = sessions[prepared.key]
            // Never overwrite a newer message progression with an out-of-order older concurrent result.
            if (previous != null && previous.lastTargetId > prepared.turn.targetId && nowMs - previous.updatedAtMs <= ttlMs) {
                return
            }
            val mergedIds = buildSet {
                if (prepared.isContinuation && previous != null) addAll(previous.sentIds)
                addAll(prepared.turn.contextIds)
                if (prepared.turn.targetId > 0) add(prepared.turn.targetId)
            }
            val nextTurns = if (prepared.isContinuation && previous != null) previous.turns + 1 else 1
            sessions[prepared.key] = Session(
                messages = nextMessages,
                sentIds = mergedIds,
                lastTargetId = prepared.turn.targetId,
                lastTargetTime = prepared.turn.targetTime,
                lastTargetSpeaker = prepared.turn.targetSpeaker,
                lastBlock = prepared.turn.lastBlock,
                lastTurn = prepared.turn.lastTurn,
                turns = nextTurns,
                updatedAtMs = nowMs,
            )
            while (sessions.size > maxSessions) {
                val oldest = sessions.keys.firstOrNull() ?: break
                sessions.remove(oldest)
            }
        }
    }

    fun invalidate(key: Key) { synchronized(lock) { sessions.remove(key) } }

    fun invalidateConversation(talker: String) = synchronized(lock) {
        sessions.keys.removeAll { it.talker == talker }
    }

    fun clear() = synchronized(lock) { sessions.clear() }

    private fun canContinue(session: Session, input: AnalysisInput, nowMs: Long): Boolean {
        if (nowMs - session.updatedAtMs > ttlMs) return false
        if (session.turns >= maxTurns) return false
        if (input.messageId <= 0L || session.lastTargetId <= 0L) return false
        if (input.messageId <= session.lastTargetId) return false
        if (input.createdAt > 0L && session.lastTargetTime > 0L && input.createdAt < session.lastTargetTime) return false
        return true
    }

    companion object {
        const val MAX_SESSIONS = 4
        const val MAX_TURNS = 8
        const val SESSION_TTL_MS = 15 * 60_000L

        internal fun extractAssistantContent(responseBody: String): String? = runCatching {
            ReplyProtocol.responseObject(responseBody).toString()
        }.getOrNull()
    }
}
