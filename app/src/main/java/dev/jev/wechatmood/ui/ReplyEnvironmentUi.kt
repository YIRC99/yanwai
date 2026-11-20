package dev.jev.wechatmood.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import dev.jev.wechatmood.core.ReplyEnvironment
import dev.jev.wechatmood.databinding.ActivityMainBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class ReplyEnvironmentUi(private val activity: AppCompatActivity, private val ui: ActivityMainBinding,
    private val scope: CoroutineScope) {
    private val permission = Manifest.permission.ACCESS_COARSE_LOCATION
    private val prefs = activity.getSharedPreferences("reply_location_prompt", Context.MODE_PRIVATE)
    private var foreground = false
    private var onReplyPage = false
    private var refreshing: Job? = null
    private val launcher = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && foreground) startRefresh() else render()
    }

    init {
        ui.environmentAction.setOnClickListener {
            if (ReplyEnvironment.permitted(activity)) startRefresh()
            else if (prefs.getBoolean("asked", false) && !activity.shouldShowRequestPermissionRationale(permission))
                activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + activity.packageName)))
            else ask()
        }
        ui.weatherCredit.setOnClickListener {
            com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
                .setTitle("天气数据来源")
                .setMessage("天气由 Open-Meteo 提供，按 CC BY 4.0 许可使用。言外将天气代码译为中文，并在界面中将温度取整。")
                .setPositiveButton("数据来源") { _, _ -> open("https://open-meteo.com/") }
                .setNeutralButton("查看许可") { _, _ -> open("https://creativecommons.org/licenses/by/4.0/") }
                .setNegativeButton("关闭", null).show()
        }
        render()
    }

    private fun open(url: String) {
        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    fun onPage(replyPage: Boolean) {
        onReplyPage = replyPage
        if (replyPage) render()
        requestWhenRelevant()
    }

    fun onStart() {
        foreground = true
        if (ReplyEnvironment.permitted(activity)) startRefresh() else render()
        requestWhenRelevant()
    }

    fun onStop() {
        foreground = false
        refreshing?.cancel()
    }

    private fun requestWhenRelevant() {
        if (foreground && onReplyPage && !ReplyEnvironment.permitted(activity) && !prefs.getBoolean("asked", false)) ask()
    }

    private fun ask() {
        prefs.edit().putBoolean("asked", true).apply()
        launcher.launch(permission)
    }

    private fun startRefresh() {
        if (!foreground) return
        refreshing?.cancel()
        refreshing = scope.launch {
            while (isActive && ReplyEnvironment.permitted(activity)) {
                ui.environmentAction.isEnabled = false
                ui.environmentAction.text = "更新中…"
                val updated = try { ReplyEnvironment.refresh(activity) }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { false }
                render(updated)
                delay(15 * 60_000L)
            }
        }
    }

    private fun render(updated: Boolean? = null) {
        val allowed = ReplyEnvironment.permitted(activity)
        val data = ReplyEnvironment.snapshot(activity)
        ui.environmentAction.isEnabled = true
        ui.environmentAction.text = if (allowed) "刷新" else "启用"
        val place = listOfNotNull(data.city.ifBlank { null },
            data.weather?.description ?: "暂无天气".takeIf { data.city.isNotBlank() }).joinToString(" · ")
        val time = if (data.locatedAt > 0) Instant.ofEpochMilli(data.locatedAt).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("HH:mm")) else ""
        ui.environmentStatus.text = when {
            !allowed -> "仅使用手机时间"
            place.isNotBlank() -> listOfNotNull(place, "定位 $time", if (updated == false) "未能更新" else null).joinToString(" · ")
            time.isNotBlank() -> "定位 $time · 暂无城市和天气"
            updated == false -> "暂时无法定位，回复使用手机时间"
            else -> "等待更新附近天气"
        }
    }
}
