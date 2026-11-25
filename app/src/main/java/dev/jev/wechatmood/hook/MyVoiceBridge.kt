package dev.jev.wechatmood.hook

import android.content.Context
import android.app.PendingIntent
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.core.ReplyEnvironment
import dev.jev.wechatmood.reply.FilledReplyEvidence
import dev.jev.wechatmood.reply.ReplyContext

internal object MyVoiceBridge {
    private const val FINGERPRINTS = "yanwai_voice_exclusions"
    private fun fingerprint(text: String) = AnalysisCacheKey.digest("suggestion", text.trim())

    fun remember(ctx: Context, account: String?, talker: String, text: String) {
        if (account == null || text.isBlank()) return
        val prefs = ctx.getSharedPreferences(FINGERPRINTS, 0)
        val key = "fills_$account"
        val records = FilledReplyEvidence.append(prefs.getString(key, "").orEmpty(), talker, text, System.currentTimeMillis())
        prefs.edit().putString(key, records).apply()
    }

    internal fun markFilled(ctx: Context, account: String?, page: ReplyContext): ReplyContext {
        if (account == null) return page
        val prefs = ctx.getSharedPreferences(FINGERPRINTS, 0)
        val legacyHashes = prefs.getString(account, "").orEmpty().lineSequence().filter(String::isNotBlank).toSet()
        val legacyTexts = if (legacyHashes.isEmpty()) emptySet() else page.messages.asSequence()
            .filter { it.ownPlainText && it.text.length >= 8 && fingerprint(it.text) in legacyHashes }.map { it.text.trim() }.toSet()
        return page.copy(generatedStyleTexts = legacyTexts,
            generatedMessageIds = FilledReplyEvidence.match(prefs.getString("fills_$account", "").orEmpty(), page))
    }

    fun forReply(ctx: Context, account: String?, page: ReplyContext): ReplyContext {
        val data = runCatching { SettingsTransport.call(ctx, "reply_writing_context", account, null) }.getOrNull()
        return markFilled(ctx, account, page).copy(personalStyle = data?.getString("style").orEmpty(),
            ambient = ReplyEnvironment.fromBundle(data))
    }

    @Suppress("DEPRECATION")
    fun weatherRefresh(ctx: Context): PendingIntent? = runCatching {
        SettingsTransport.call(ctx, "reply_writing_context", null, null)?.getParcelable<PendingIntent>("refresh_weather")
    }.getOrNull()?.takeIf { it.creatorPackage == "dev.jev.wechatmood" }
}
