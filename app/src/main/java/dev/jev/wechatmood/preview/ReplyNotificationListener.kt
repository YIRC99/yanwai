package dev.jev.wechatmood.preview

import android.app.Notification
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.*

class ReplyNotificationListener : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val tasks = mutableMapOf<String, Job>()
    private val changed = android.content.SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key != null && !prefs.contains(key)) tasks.remove(key)?.cancel()
    }
    override fun onCreate() {
        super.onCreate()
        PreviewContacts.prefs(this).registerOnSharedPreferenceChangeListener(changed)
    }
    private fun settings(): ReplySettings {
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, 0)
        return ReplySettings.fromInput(prefs.getString(ReplySettings.KEY_ENDPOINT, "").orEmpty(),
            prefs.getString(ReplySettings.KEY_API_KEY, "").orEmpty(), prefs.getString(ReplySettings.KEY_MODEL, "").orEmpty())
    }
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName != "com.tencent.mm" || sbn.user != Process.myUserHandle() || sbn.isOngoing) return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val style = androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
        if (style?.isGroupConversation == true) return
        val last = style?.messages?.lastOrNull()
        if (last != null && last.person == null) return
        val title = (last?.person?.name ?: n.extras.getCharSequence(Notification.EXTRA_TITLE))?.toString()?.trim() ?: return
        val key = Notice.recipient(PreviewContacts.contacts(this), title) ?: return
        val body = (last?.text ?: n.extras.getCharSequence(Notification.EXTRA_TEXT))?.toString() ?: return
        val time = last?.timestamp?.takeIf { it > 0 } ?: n.`when`.takeIf { it > 0 } ?: sbn.postTime
        val notice = Notice.parse(title, body, time) ?: return
        if (!PreviewContacts.drafts.begin(key, notice, System.currentTimeMillis())) return
        tasks[key]?.cancel()
        tasks[key] = scope.launch {
            try {
                delay(1400) // Several notifications in one burst should pay for the final request only.
                if (PreviewContacts.contacts(this@ReplyNotificationListener)[key] != title) return@launch
                val reply = withContext(Dispatchers.IO) {
                    val config = settings()
                    check(config.isConfigured)
                    val page = ReplyContext("notice", listOf(ReplyMessage(1, "对方", notice.time, notice.text)))
                    ReplyHttpClient().generate(config, page, "", "只依据这条通知，每个候选给一句可直接回复的短话。", "")
                }
                PreviewContacts.drafts.finish(key, notice, reply)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { PreviewContacts.drafts.finish(key, notice, null) }
            finally { if (tasks[key] === coroutineContext[Job]) tasks.remove(key) }
        }
    }
    override fun onListenerDisconnected() {
        scope.coroutineContext.cancelChildren()
        PreviewContacts.drafts.clear()
        super.onListenerDisconnected()
    }
    override fun onDestroy() {
        PreviewContacts.prefs(this).unregisterOnSharedPreferenceChangeListener(changed)
        scope.cancel()
        PreviewContacts.drafts.clear()
        super.onDestroy()
    }
}
