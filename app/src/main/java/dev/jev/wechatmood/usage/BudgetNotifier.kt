package dev.jev.wechatmood.usage

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import dev.jev.wechatmood.MainActivity
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.todo.TodoNotifier
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.concurrent.Executors

internal object BudgetNotifier {
    const val CHANNEL_ID = "yanwai_budget_alert"
    const val EXTRA_OPEN_USAGE = "open_token_usage"
    private const val DAILY_NOTIFICATION_ID = 42001
    private const val MONTHLY_NOTIFICATION_ID = 42002
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "yanwai-budget-check") }

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, "费用预算提醒", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "当模型估算费用达到日预算或月预算时提醒"
        }
        manager.createNotificationChannel(channel)
    }

    fun checkAsync(context: Context) {
        val app = context.applicationContext
        worker.execute {
            runCatching { checkNow(app) }
                .onFailure { MoodLog.w("BUDGET_CHECK_FAILED ${it.javaClass.simpleName}") }
        }
    }

    private fun checkNow(context: Context) {
        val budget = PricingStorage.budget(context)
        if (!budget.notifyOnExceed || !budget.hasAnyLimit) return
        if (!TodoNotifier.hasPermission(context)) return
        val prices = PricingStorage.prices(context)
        if (prices.isEmpty()) return

        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val month = YearMonth.from(today)
        val meters = TokenUsageMonitor.budgetMeters(context, prices, budget, today, month, zone)

        val dayKey = today.toString()
        val daily = meters.firstOrNull { it.label == "今日预算" }
        if (daily != null && daily.level == BudgetLevel.EXCEEDED && PricingStorage.alertedDay(context) != dayKey) {
            PricingStorage.markDayAlerted(context, dayKey)
            notifyUser(
                context,
                DAILY_NOTIFICATION_ID,
                "今日模型费用已达预算",
                "今日估算 ${PriceFormatter.format(daily.currency, daily.spent)}，已超过设定的日预算 ${PriceFormatter.format(daily.currency, daily.limit)}。",
            )
        }

        val monthKey = month.toString()
        val monthly = meters.firstOrNull { it.label == "本月预算" }
        if (monthly != null && monthly.level == BudgetLevel.EXCEEDED && PricingStorage.alertedMonth(context) != monthKey) {
            PricingStorage.markMonthAlerted(context, monthKey)
            notifyUser(
                context,
                MONTHLY_NOTIFICATION_ID,
                "本月模型费用已达预算",
                "本月估算 ${PriceFormatter.format(monthly.currency, monthly.spent)}，已超过设定的月预算 ${PriceFormatter.format(monthly.currency, monthly.limit)}。",
            )
        }
    }

    private fun notifyUser(context: Context, id: Int, title: String, body: String) {
        ensureChannel(context)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_USAGE, true)
        }
        val pending = PendingIntent.getActivity(
            context,
            id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_todo_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        manager.notify(id, notification)
    }
}
