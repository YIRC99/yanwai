package dev.jev.wechatmood.core

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.reply.MyVoice
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.reply.VoiceLesson
import org.json.JSONObject
import org.json.JSONArray
import dev.jev.wechatmood.reply.AutomaticVoice
import dev.jev.wechatmood.reply.VoiceSample
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Runs in the app process. Pending tickets survive process death and resume when the module opens. */
object MyVoiceTasks {
    const val FILE = "personal_voice_v1"
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = mutableSetOf<String>()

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

    fun submit(ctx: Context, account: String, words: List<String>, endpoint: String, model: String) {
        val config = settings(ctx)
        check(config.isConfigured && config.endpoint == endpoint && config.model == model) { "回复模型已改变或未配置，请重新确认" }
        change(ctx, account) { it.submit(words, endpoint, model) }
        start(ctx.applicationContext, account)
    }

    fun resubmit(ctx: Context, account: String, words: List<String>, selected: ReplySettings, previous: List<String>?) {
        val config = settings(ctx)
        check(config.isConfigured && config.endpoint == selected.endpoint && config.model == selected.model) {
            "回复模型已改变，请重新确认"
        }
        change(ctx, account) { old ->
            check(old != MyVoice()) { "这份口吻已清除" }
            if (previous == null) old.submit(words, config.endpoint, config.model)
            else {
                check(old.samples == previous) { "样本已更新，请重新选择" }
                old.copy(samples = emptyList()).submit(words, config.endpoint, config.model)
            }
        }
        start(ctx.applicationContext, account)
    }

    @Synchronized private fun register(ctx: Context, account: String) {
        val prefs = ctx.getSharedPreferences(FILE, 0)
        if (!prefs.contains(account)) check(prefs.edit().putString(account, MyVoice().encode()).commit())
    }

    fun toggleAuto(ctx: Context, account: String, enabled: Boolean) = change(ctx, account) { voice ->
        if (enabled == (voice.automatic.since > 0)) voice else voice.copy(
            automatic = AutomaticVoice(since = if (enabled) System.currentTimeMillis() else 0),
            lessons = voice.lessons.filterNot { it.pending && it.autoUntil > 0 })
    }

    fun dispatch(ctx: Context, caller: Int, method: String, account: String?, extras: Bundle?): Bundle {
        val key = MyVoice.accountKey(caller, account)
        if (method == "my_voice_auto_state" || method == "my_voice_auto_collect") {
            if (method == "my_voice_auto_state") register(ctx, key)
            val now = System.currentTimeMillis()
            change(ctx, key) { voice ->
                if (voice.automatic.since == 0L) return@change voice
                val updated = if (method == "my_voice_auto_collect" && extras != null &&
                    extras.getLong("since") == voice.automatic.since) {
                    val rows = JSONArray(extras.getString("rows"))
                    voice.copy(automatic = voice.automatic.append(extras.getLong("from"), extras.getLong("until"),
                        (0 until rows.length()).map { VoiceSample.decode(rows.getJSONArray(it)) }))
                } else voice
                if (updated.automatic.ready(now)) updated.scheduleAutomatic(settings(ctx), now) else updated
            }
            val state = read(ctx, key)
            if (state.nextLesson != null) start(ctx.applicationContext, key)
            return Bundle().apply { putLong("since", state.automatic.since); putLong("from", state.automatic.cursor) }
        }
        if (method == "my_voice_get") return Bundle().apply { putString("style", read(ctx, key).writingStyle()) }
        val data = requireNotNull(extras)
        if (method == "my_voice_learn") {
            val lesson = VoiceLesson.decode(JSONObject(requireNotNull(data.getString("lesson"))))
            val config = settings(ctx)
            check(config.isConfigured && config.endpoint == lesson.endpoint && config.model == lesson.model) {
                "回复模型已变更，请重新提交"
            }
            change(ctx, key) { it.enqueue(lesson) }
            start(ctx.applicationContext, key)
            return Bundle().apply { putBoolean("submitted", true) }
        }
        submit(ctx, key, requireNotNull(data.getStringArrayList("words")),
            requireNotNull(data.getString("endpoint")), requireNotNull(data.getString("model")))
        return Bundle().apply { putBoolean("submitted", true) }
    }

    fun resume(ctx: Context) {
        accounts(ctx).forEach { start(ctx.applicationContext, it) }
    }

    @Synchronized private fun start(ctx: Context, account: String) {
        val state = read(ctx, account)
        if ((state.ticket.isEmpty() && state.nextLesson == null) || !running.add(account)) return
        worker.launch {
            try {
                while (true) {
                    val task = read(ctx, account)
                    val lesson = if (task.ticket.isEmpty()) task.nextLesson else null
                    if (task.ticket.isEmpty() && lesson == null) break
                    val result = runCatching {
                        val config = settings(ctx)
                        check(config.isConfigured && config.endpoint == (lesson?.endpoint ?: task.endpoint) &&
                            config.model == (lesson?.model ?: task.model)) {
                            "回复模型已改变，请确认模型后重试"
                        }
                        val prior = task.writingStyle(task.draft.ifBlank { task.active })
                        val payload = lesson?.request(config, prior) ?: MyVoice.request(config, task.samples, prior)
                        val authored = lesson?.turns?.filter { it.speaker == "我" && !it.text.startsWith("【引用") }?.map { it.text } ?: task.samples
                        ReplyHttpClient().request(config, payload, { body ->
                            MyVoice.parse(body) to MyVoice.learnedWords(body, authored)
                        })
                    }
                    change(ctx, account) {
                        val style = result.map { learned -> learned.first }
                        val words = result.getOrNull()?.second.orEmpty()
                        if (lesson == null) it.finish(task.ticket, style, words) else it.finishLesson(lesson.id, style, words)
                    }
                }
            } catch (e: Exception) {
                MoodLog.w("MY_VOICE_SAVE_FAILED " + e.javaClass.simpleName)
                synchronized(this@MyVoiceTasks) { running.remove(account) }
                return@launch
            }
            synchronized(this@MyVoiceTasks) {
                running.remove(account)
                start(ctx, account)
            }
        }
    }
}
