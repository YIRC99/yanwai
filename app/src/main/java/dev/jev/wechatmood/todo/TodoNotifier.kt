package dev.jev.wechatmood.todo

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.jev.wechatmood.R
import dev.jev.wechatmood.ui.TodoActivity
import java.text.DateFormat
import java.util.Date

object TodoNotifier {
    const val CHANNEL_ID = "yanwai_todo_reminders"
    private const val CHANNEL_NAME = "待办提醒"

    fun hasPermission(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun ensureChannel(ctx: Context) {
        val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return
        val channel = NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH).apply {
            description = "识别到聊天中对方托办或约定的待办事项时弹出提醒"
            enableVibration(true)
        }
        manager.createNotificationChannel(channel)
    }

    fun notify(ctx: Context, item: TodoItem) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        ensureChannel(ctx)
        val openIntent = Intent(ctx, TodoActivity::class.java).apply {
            putExtra(TodoActivity.EXTRA_TODO_ID, item.id)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val notificationId = notificationId(item.id)
        val pendingIntent = PendingIntent.getActivity(
            ctx,
            notificationId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val sender = item.contactName.ifBlank { item.speaker }
        val dueText = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(item.dueAt))
        val summary = buildString {
            append("建议时间：").append(dueText)
            if (item.detail.isNotBlank()) append('\n').append(item.detail)
            if (item.quote.isNotBlank()) append("\n「").append(item.quote).append('」')
        }
        val notification = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_todo_notification)
            .setContentTitle("待办 · ${item.title}")
            .setContentText("$sender · $dueText")
            .setStyle(NotificationCompat.BigTextStyle().bigText("$sender\n$summary"))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(notificationId, notification) }
    }

    fun cancel(ctx: Context, id: String) {
        runCatching { NotificationManagerCompat.from(ctx).cancel(notificationId(id)) }
    }

    private fun notificationId(id: String): Int = (id.hashCode() and 0x7fffffff).coerceAtLeast(1)
}
