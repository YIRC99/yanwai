package dev.jev.wechatmood.preview

import android.content.Context
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.*

/** Both Binder calls from the visible chat and Android notifications arrive in the app process. */
internal object PreviewGeneration {
    private val queue = PreviewQueue(CoroutineScope(SupervisorJob() + Dispatchers.IO))
    val drafts get() = queue.drafts

    @Synchronized fun submit(context: Context, key: String, notice: Notice, messageId: Long? = null, voiceAccount: String? = null) {
        val app = context.applicationContext
        if (PreviewContacts.prefs(app).getString(key, null) != notice.title) return
        queue.submit(key, notice, messageId) {
            check(PreviewContacts.prefs(app).getString(key, null) == notice.title)
            val prefs = app.getSharedPreferences(ModulePrefs.FILE_NAME, 0)
            val config = ReplySettings.fromInput(prefs.getString(ReplySettings.KEY_ENDPOINT, "").orEmpty(),
                prefs.getString(ReplySettings.KEY_API_KEY, "").orEmpty(), prefs.getString(ReplySettings.KEY_MODEL, "").orEmpty())
            check(config.isConfigured)
            // Notification titles alone cannot authorize using a particular person's stored facts.
            val memory = voiceAccount?.let { dev.jev.wechatmood.memory.MemoryStorage.previewContext(app, key, notice.text, notice.time) }
            val style = voiceAccount?.let { dev.jev.wechatmood.core.MyVoiceTasks.read(app, it).writingStyle() }.orEmpty()
            val page = ReplyContext("preview", listOf(ReplyMessage(messageId ?: 1, "对方", notice.time, notice.text)), personalStyle = style)
            ReplyHttpClient(memory = memory).generate(config, page, "", "根据这条来信，每个候选给一句可直接回复的短话。", "")
        }
    }
    @Synchronized fun remove(key: String) = queue.remove(key)
}

internal class PreviewQueue(private val scope: CoroutineScope, private val quietMs: Long = 1400L) {
    val drafts = NoticeDrafts()
    private val jobs = mutableMapOf<String, Job>()
    private class Pending(val fromNotification: Boolean, var generate: suspend () -> ReplySuggestion)
    private val pending = mutableMapOf<String, Pending>()

    @Synchronized fun submit(key: String, notice: Notice, messageId: Long?, generate: suspend () -> ReplySuggestion): Job? {
        val now = System.currentTimeMillis()
        if (!drafts.begin(key, notice, now, messageId)) {
            if (messageId != null && drafts.match(key, notice.digest, notice.time, now, messageId) != null) {
                pending[key]?.takeIf { it.fromNotification }?.generate = generate
            }
            return null
        }
        jobs.remove(key)?.cancel()
        val ticket = Pending(messageId == null, generate)
        pending[key] = ticket
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                delay(quietMs)
                val request = synchronized(this@PreviewQueue) {
                    if (pending[key] !== ticket) return@launch
                    pending.remove(key)
                    ticket.generate
                }
                drafts.finish(key, notice, request())
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { drafts.finish(key, notice, null) }
        }
        jobs[key] = task
        task.invokeOnCompletion { synchronized(this) {
            if (jobs[key] === task) jobs.remove(key)
            if (pending[key] === ticket) pending.remove(key)
        } }
        task.start()
        return task
    }

    @Synchronized fun remove(key: String) {
        pending.remove(key)
        jobs.remove(key)?.cancel()
        drafts.remove(key)
    }
}
