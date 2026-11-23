package dev.jev.wechatmood.preview

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.SettingsProvider
import dev.jev.wechatmood.reply.ReplyContactKey

internal object PreviewContacts {
    const val CONTACTS = "notice_preview_keys"
    val drafts = NoticeDrafts()
    fun prefs(ctx: Context) = ctx.getSharedPreferences("notice_preview_contacts", 0)
    fun contacts(ctx: Context) = prefs(ctx).all.mapValues { it.value as String }
    fun scopedKey(caller: Int, contact: ReplyContactKey) = AnalysisCacheKey.digest(caller.toString(), contact.value)
    @Synchronized fun remove(ctx: Context, key: String) {
        check(prefs(ctx).edit().remove(key).commit())
        drafts.remove(key)
        SettingsProvider.save(ctx) {}
    }
    @Synchronized fun call(ctx: Context, caller: Int, method: String, arg: String?, extras: Bundle?): Bundle {
        val key = scopedKey(caller, ReplyContactKey(requireNotNull(arg)))
        val store = prefs(ctx)
        return Bundle().apply {
            when (method) {
                "preview_set" -> {
                    val label = extras?.getString("label")
                    if (label == null) remove(ctx, key) else {
                        require(label.isNotBlank() && label.length <= 64 && contacts(ctx).none { it.key != key && it.value == label })
                        check(store.edit().putString(key, label).commit())
                        SettingsProvider.save(ctx) {}
                    }
                }
                "preview_status" -> putBoolean("enabled", store.contains(key))
                "preview_used" -> if (extras != null) drafts.markUsed(key, extras.getString("digest").orEmpty(), extras.getLong("noticeTime"))
                "preview_read" -> if (store.contains(key)) {
                    val query = requireNotNull(extras)
                    val draft = drafts.match(key, query.getString("digest").orEmpty(), query.getLong("time"), System.currentTimeMillis())
                    if (draft != null) {
                        putBoolean("matched", true)
                        putBoolean("used", draft.used)
                        putLong("noticeTime", draft.notice.time)
                        draft.reply?.let { reply ->
                            putInt("count", reply.parts.size)
                            for (i in reply.parts.indices) putStringArrayList("option_$i", ArrayList(reply.bubbles(i)))
                        }
                    }
                }
            }
        }
    }
}
