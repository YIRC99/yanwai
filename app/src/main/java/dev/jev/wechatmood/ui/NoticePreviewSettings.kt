package dev.jev.wechatmood.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import dev.jev.wechatmood.preview.PreviewContacts
import dev.jev.wechatmood.preview.ReplyNotificationListener

internal fun showNoticePreviewSettings(activity: Activity) {
    val contacts = PreviewContacts.contacts(activity).entries.sortedBy { it.value }
    val component = ComponentName(activity, ReplyNotificationListener::class.java)
    val granted = activity.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(component)
    val builder = AlertDialog.Builder(activity).setTitle("通知回复预览")
        .setNeutralButton(if (granted) "管理通知使用权" else "开启通知使用权") { _, _ ->
            runCatching { activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                .onFailure { Toast.makeText(activity, "请在系统设置中打开「通知使用权」", Toast.LENGTH_LONG).show() }
        }.setNegativeButton("关闭", null)
    if (contacts.isEmpty()) {
        builder.setMessage("长按微信私聊「＋」横条里的「分析」，选择「当前联系人的回复预览」。已选联系人的新文字通知会交给回复模型，草稿显示在聊天右侧。")
    } else {
        builder.setItems(contacts.map { it.value }.toTypedArray()) { _, index ->
            val contact = contacts[index]
            AlertDialog.Builder(activity).setTitle(contact.value).setMessage("关闭这个联系人的自动起草？")
                .setNegativeButton("返回", null).setPositiveButton("关闭预览") { _, _ ->
                    PreviewContacts.remove(activity, contact.key)
                    showNoticePreviewSettings(activity)
                }.show()
        }
    }
    builder.show()
}
