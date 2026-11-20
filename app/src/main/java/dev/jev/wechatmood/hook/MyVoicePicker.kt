package dev.jev.wechatmood.hook

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.reply.MyVoice
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplySettings

internal object MyVoicePicker {
    private const val FINGERPRINTS = "yanwai_voice_exclusions"
    private fun fingerprint(text: String) = AnalysisCacheKey.digest("suggestion", text.trim())

    fun remember(ctx: Context, account: String?, text: String) {
        if (account == null || text.trim().length < 8) return
        val prefs = ctx.getSharedPreferences(FINGERPRINTS, 0)
        val old = prefs.getString(account, "").orEmpty().lines().filter(String::isNotBlank)
        val hash = fingerprint(text)
        prefs.edit().putString(account, ((old - hash) + hash).takeLast(256).joinToString("\n")).apply()
    }

    fun select(activity: Activity, account: String, page: ReplyContext, config: ReplySettings,
        submit: (List<String>) -> Unit): AlertDialog? {
        val hashes = activity.getSharedPreferences(FINGERPRINTS, 0).getString(account, "").orEmpty().lines().toSet()
        val choices = MyVoice.choices(page.messages) { it.length >= 8 && fingerprint(it) in hashes }.reversed()
        if (choices.isEmpty()) return null
        val checked = BooleanArray(choices.size)
        var confirmation: AlertDialog? = null
        val picker = AlertDialog.Builder(activity).setTitle("挑选我的原话 · " + config.model)
            .setMultiChoiceItems(choices.toTypedArray(), checked) { dialog, index, value ->
                checked[index] = value
                val count = checked.count { it }
                (dialog as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).apply {
                    isEnabled = count > 0
                    text = "提交学习（$count）"
                }
            }.setPositiveButton("提交学习", null).setNegativeButton("取消", null).create()
        picker.setOnDismissListener { confirmation?.dismiss() }
        picker.show()
        picker.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            isEnabled = false
            setOnClickListener {
                val selected = choices.filterIndexed { i, _ -> checked[i] }
                confirmation = AlertDialog.Builder(activity).setTitle("提交口吻学习")
                    .setMessage("将所选的 " + selected.size + " 条原话和这个账号此前选过的样本发给 " +
                        config.model + "。总结可在言外「我的口吻」查看。")
                    .setNegativeButton("返回挑选", null).setPositiveButton("提交") { _, _ ->
                        picker.dismiss()
                        submit(selected)
                    }.show()
            }
        }
        return picker
    }

    fun submit(ctx: Context, account: String, words: List<String>, config: ReplySettings) {
        val data = Bundle().apply {
            putStringArrayList("words", ArrayList(words))
            putString("endpoint", config.endpoint)
            putString("model", config.model)
        }
        check(SettingsTransport.call(ctx, "my_voice_submit", account, data)?.getBoolean("submitted") == true) {
            "提交失败，请重试"
        }
    }

    fun active(ctx: Context, account: String?): String {
        if (account == null) return ""
        return SettingsTransport.call(ctx, "my_voice_get", account, null)?.getString("style").orEmpty()
    }
}
