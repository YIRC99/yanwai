package dev.jev.wechatmood.preview

import android.app.Notification
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class ReplyNotificationListener : NotificationListenerService() {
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
        PreviewGeneration.submit(this, key, notice)
    }
}
