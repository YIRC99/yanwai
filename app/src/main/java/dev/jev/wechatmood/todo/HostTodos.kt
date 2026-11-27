package dev.jev.wechatmood.todo

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.SettingsTransport

/** Host-side bridge reporting detected actionable items to the Yanwai app process. */
object HostTodos {
    private var host: Context? = null

    fun init(ctx: Context) {
        host = ctx.applicationContext
    }

    fun report(input: AnalysisInput, draft: TodoDraft?, contactName: String) {
        if (draft == null || input.messageId <= 0 || input.talker == "sample" || input.speaker == "我") return
        val ctx = host ?: return
        runCatching {
            val args = Bundle().apply {
                putString("talker", input.talker)
                putString("contactName", contactName.take(64))
                putString("speaker", input.speaker.take(64))
                putLong("messageId", input.messageId)
                putLong("messageTime", input.createdAt)
                putString("title", draft.title)
                putString("detail", draft.detail)
                putString("quote", draft.quote.ifBlank { input.text.take(160) })
                draft.dueAt?.let { putLong("dueAt", it) }
                putString("dueHint", draft.dueHint)
                putInt("reminderMinutes", draft.reminderMinutes)
            }
            SettingsTransport.call(ctx, "todo_report", input.accountScope, args)
        }.onFailure {
            MoodLog.w("TODO_REPORT_FAILED " + it.javaClass.simpleName)
        }
    }
}
