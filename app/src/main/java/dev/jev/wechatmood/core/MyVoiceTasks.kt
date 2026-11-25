package dev.jev.wechatmood.core

import android.content.Context
import dev.jev.wechatmood.reply.MyVoice
import dev.jev.wechatmood.reply.ReplySettings

object MyVoiceTasks {
    const val FILE = "personal_voice_v1"

    fun accounts(ctx: Context) = ctx.getSharedPreferences(FILE, 0).all.keys.sorted()
    fun read(ctx: Context, account: String) =
        ctx.getSharedPreferences(FILE, 0).getString(account, null)?.let(MyVoice::decode) ?: MyVoice()

    fun settings(ctx: Context): ReplySettings {
        val prefs = ctx.getSharedPreferences(ModulePrefs.FILE_NAME, 0)
        return ReplySettings.fromInput(prefs.getString(ReplySettings.KEY_ENDPOINT, "").orEmpty(),
            prefs.getString(ReplySettings.KEY_API_KEY, "").orEmpty(), prefs.getString(ReplySettings.KEY_MODEL, "").orEmpty())
    }

    @Synchronized fun change(ctx: Context, account: String, edit: (MyVoice) -> MyVoice) {
        val old = read(ctx, account)
        val next = edit(old)
        if (old == next) return
        check(ctx.getSharedPreferences(FILE, 0).edit().putString(account, next.encode()).commit()) { "保存失败，请重试" }
    }

    @Synchronized fun delete(ctx: Context, account: String) {
        check(ctx.getSharedPreferences(FILE, 0).edit().remove(account).commit()) { "清除失败，请重试" }
    }

    @Synchronized fun register(ctx: Context, account: String) {
        val prefs = ctx.getSharedPreferences(FILE, 0)
        if (!prefs.contains(account)) check(prefs.edit().putString(account, MyVoice().encode()).commit())
    }

    fun retireLegacyJobs(ctx: Context) {
        accounts(ctx).forEach { account -> change(ctx, account) { it.retireLegacyJobs() } }
    }
}
