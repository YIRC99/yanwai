package dev.jev.wechatmood.preview

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.SettingsProvider
import dev.jev.wechatmood.reply.ReplyContactKey

internal object PreviewContacts {
    const val CONTACTS = "notice_preview_keys"
    fun prefs(ctx: Context) = ctx.getSharedPreferences("notice_preview_contacts", 0)
    fun contacts(ctx: Context) = prefs(ctx).all.mapValues { it.value as String }
    fun scopedKey(caller: Int, contact: ReplyContactKey) = AnalysisCacheKey.digest(caller.toString(), contact.value)
    @Synchronized fun remove(ctx: Context, key: String) {
        check(prefs(ctx).edit().remove(key).commit())
        PreviewGeneration.remove(key)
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
                "preview_used" -> if (extras != null) PreviewGeneration.drafts.markUsed(key, extras.getString("digest").orEmpty(), extras.getLong("noticeTime"))
                "preview_prepare", "preview_read" -> if (store.contains(key)) {
                    val query = requireNotNull(extras)
                    val id = query.getLong("messageId").takeIf { it > 0 }
                    val time = query.getLong("time")
                    val digest = query.getString("digest").orEmpty()
                    if (method == "preview_prepare" && id != null) {
                        val body = query.getString("body").orEmpty()
                        if (body.isNotBlank() && body.length <= 2000 && AnalysisCacheKey.digest(body) == digest) {
                            val label = requireNotNull(store.getString(key, null))
                            val account = query.getString("account")?.takeIf {
                                ReplyContactKey.of(it, query.getString("talker"))?.value == arg
                            }
                            PreviewGeneration.submit(ctx, key, Notice(label, body, time), id,
                                account?.let { dev.jev.wechatmood.reply.MyVoice.accountKey(caller, it) })
                        }
                    }
                    val draft = PreviewGeneration.drafts.match(key, digest, time, System.currentTimeMillis(), id)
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
