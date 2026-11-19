package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.ManualAnalysis

/** Main-thread presentation state, independent of Android views and the analysis cache. */
internal class AnalysisPopupState(private val retention: Int = 256) {
    init { require(retention > 0) }
    private val seen = linkedSetOf<Pair<String, Boolean>>()
    private var activeAvailability = false
    var activeKey: String? = null
        private set
    var detailsRequested = false
        private set
    var requestedInput: AnalysisInput? = null
        private set
    private var requestEpoch: String? = null

    fun alreadyOffered(key: String, availability: Boolean) = activeKey == key || (key to availability) in seen

    fun offer(key: String, availability: Boolean = false): Boolean {
        if (activeKey == key) return true
        if ((key to availability) in seen) return false
        remember(key, availability)
        if (activeKey != null) return false
        activeKey = key
        activeAvailability = availability
        return true
    }

    /** Explicit message-menu requests may reopen a dismissed result or replace the current one. */
    fun request(key: String) {
        dismiss()
        activeKey = key
        activeAvailability = false
        detailsRequested = true
    }

    fun request(message: AnalysisInput, epoch: String) {
        request(message.key)
        requestedInput = message
        requestEpoch = epoch
    }

    /** A manual message survives background/settings refreshes and same-session account resolution. */
    fun keepVisible(messages: List<AnalysisInput>, visibleKeys: Set<String>, epoch: String): Boolean {
        val key = activeKey ?: return true
        val previous = requestedInput ?: return key in visibleKeys
        if (epoch != requestEpoch || previous.key != key) return false
        if (key in visibleKeys) return true
        val identity = ManualAnalysis.identity(previous) ?: return false
        val memoryScope = epoch.replaceFirst("pending:", "memory:")
        val resolving = previous.accountScope == epoch || previous.accountScope == memoryScope
        val current = messages.singleOrNull { candidate ->
            candidate.messageId == previous.messageId && candidate.talker == previous.talker &&
                candidate.createdAt == previous.createdAt &&
                (candidate.accountScope == previous.accountScope || resolving &&
                    (candidate.accountScope == epoch || candidate.accountScope == memoryScope ||
                        candidate.accountScope.matches(Regex("[0-9a-f]{64}")))) &&
                ManualAnalysis.identity(candidate.copy(accountScope = previous.accountScope)) == identity &&
                (candidate.key in visibleKeys || candidate.accountScope == epoch)
        } ?: return false
        remember(key, false)
        activeKey = current.key
        requestedInput = current
        return true
    }

    fun dismiss() {
        activeKey?.let { remember(it, activeAvailability) }
        activeKey = null
        detailsRequested = false
        requestedInput = null
        requestEpoch = null
    }

    fun forget(key: String) {
        if (activeKey == key) dismiss()
        seen.remove(key to false)
        seen.remove(key to true)
    }

    private fun remember(key: String, availability: Boolean) {
        seen.add(key to availability)
        while (seen.size > retention) seen.remove(seen.first())
    }
}
