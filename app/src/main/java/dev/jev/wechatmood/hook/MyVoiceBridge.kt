package dev.jev.wechatmood.hook

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.reply.VoiceLesson
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplySettings

internal object MyVoiceBridge {
    private const val FINGERPRINTS = "yanwai_voice_exclusions"
    private fun fingerprint(text: String) = AnalysisCacheKey.digest("suggestion", text.trim())

    fun remember(ctx: Context, account: String?, text: String) {
        if (account == null || text.trim().length < 8) return
        val prefs = ctx.getSharedPreferences(FINGERPRINTS, 0)
        val old = prefs.getString(account, "").orEmpty().lines().filter(String::isNotBlank)
        val hash = fingerprint(text)
        prefs.edit().putString(account, ((old - hash) + hash).takeLast(256).joinToString("\n")).apply()
    }

    fun submit(ctx: Context, account: String, page: ReplyContext, config: ReplySettings) {
        val hashes = ctx.getSharedPreferences(FINGERPRINTS, 0).getString(account, "").orEmpty().lines().toSet()
        val lesson = VoiceLesson.create(page, config) { it.length >= 8 && fingerprint(it) in hashes }
        val data = Bundle().apply { putString("lesson", lesson.encode().toString()) }
        check(SettingsTransport.call(ctx, "my_voice_learn", account, data)?.getBoolean("submitted") == true) {
            "提交失败，请重试"
        }
    }

    fun active(ctx: Context, account: String?): String {
        if (account == null) return ""
        return SettingsTransport.call(ctx, "my_voice_get", account, null)?.getString("style").orEmpty()
    }
}
