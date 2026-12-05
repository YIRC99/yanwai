package dev.jev.wechatmood.usage

import android.os.Process
import dev.jev.wechatmood.hook.ReplyDatabaseHistory
import dev.jev.wechatmood.memory.MemoryStorage

internal enum class ChatKind(val title: String) {
    PRIVATE("私聊"), GROUP("群聊"), APP("应用内调用"), UNKNOWN("未分类");

    companion object {
        fun read(value: String?) = entries.firstOrNull { it.name == value } ?: UNKNOWN
    }
}

internal data class UsageScope(val kind: ChatKind, val key: String, val label: String, val action: String) {
    fun recorder(): (String, TokenUsage) -> Unit = { model, usage -> TokenUsageMonitor.record(model, usage, this) }

    companion object {
        val unknown = UsageScope(ChatKind.UNKNOWN, "", "未分类", "")
        fun app(action: String) = UsageScope(ChatKind.APP, "", "应用内调用", action)
        fun chat(key: String, talker: String, name: String?, action: String): UsageScope {
            val kind = if (talker.endsWith("@chatroom")) ChatKind.GROUP else ChatKind.PRIVATE
            val label = name?.trim()?.takeIf { it.isNotEmpty() } ?: talker
            return UsageScope(kind, key, label.take(80), action)
        }

        /** The same verified contact key is used by the host and background learning jobs. */
        fun host(account: String?, talker: String, action: String): UsageScope {
            val key = runCatching { MemoryStorage.key(Process.myUid(), account, talker) }.getOrNull()
            val name = account?.let { ReplyDatabaseHistory.contactLabel(it, talker) }
            if (key != null) return chat(key, talker, name, action)
            val kind = if (talker.endsWith("@chatroom")) ChatKind.GROUP else ChatKind.PRIVATE
            return UsageScope(kind, "", "账号待确认的${kind.title}", action)
        }
    }
}
