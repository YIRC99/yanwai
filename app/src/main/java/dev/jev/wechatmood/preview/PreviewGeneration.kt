package dev.jev.wechatmood.preview

import android.content.Context
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.*

/** Both Binder calls from the visible chat and Android notifications arrive in the app process. */
internal object PreviewGeneration {
    private val queue = PreviewQueue(CoroutineScope(SupervisorJob() + Dispatchers.IO))
    val drafts get() = queue.drafts

    @Synchronized fun submit(context: Context, key: String, notice: Notice, messageId: Long? = null) {
        val app = context.applicationContext
        if (PreviewContacts.prefs(app).getString(key, null) != notice.title) return
        queue.submit(key, notice, messageId) {
            check(PreviewContacts.prefs(app).getString(key, null) == notice.title)
            val prefs = app.getSharedPreferences(ModulePrefs.FILE_NAME, 0)
            val config = ReplySettings.fromInput(prefs.getString(ReplySettings.KEY_ENDPOINT, "").orEmpty(),
                prefs.getString(ReplySettings.KEY_API_KEY, "").orEmpty(), prefs.getString(ReplySettings.KEY_MODEL, "").orEmpty())
            check(config.isConfigured)
            val page = ReplyContext("preview", listOf(ReplyMessage(1, "对方", notice.time, notice.text)))
            ReplyHttpClient().generate(config, page, "", "只依据这条来信，每个候选给一句可直接回复的短话。", "")
        }
    }
    @Synchronized fun remove(key: String) = queue.remove(key)
}

internal class PreviewQueue(private val scope: CoroutineScope, private val quietMs: Long = 1400L) {
    val drafts = NoticeDrafts()
    private val jobs = mutableMapOf<String, Job>()

    @Synchronized fun submit(key: String, notice: Notice, messageId: Long?, generate: suspend () -> ReplySuggestion): Job? {
        if (!drafts.begin(key, notice, System.currentTimeMillis(), messageId)) return null
        jobs.remove(key)?.cancel()
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                delay(quietMs)
                drafts.finish(key, notice, generate())
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { drafts.finish(key, notice, null) }
        }
        jobs[key] = task
        task.invokeOnCompletion { synchronized(this) { if (jobs[key] === task) jobs.remove(key) } }
        task.start()
        return task
    }

    @Synchronized fun remove(key: String) {
        jobs.remove(key)?.cancel()
        drafts.remove(key)
    }
}
