package dev.jev.wechatmood.ui

import android.view.LayoutInflater
import androidx.core.view.isVisible
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.databinding.TokenUsageCallBinding
import dev.jev.wechatmood.databinding.TokenUsageMetricBinding
import dev.jev.wechatmood.databinding.TokenUsagePanelBinding
import dev.jev.wechatmood.usage.TokenUsageMonitor
import dev.jev.wechatmood.usage.UsageSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

internal class TokenUsageUi(private val view: TokenUsagePanelBinding, private val scope: CoroutineScope) {
    private val selected = MutableStateFlow(view.ranges.checkedButtonId)
    private val numbers = NumberFormat.getIntegerInstance(Locale.CHINA)
    private val percent = NumberFormat.getPercentInstance(Locale.CHINA).apply { maximumFractionDigits = 1 }
    private val time = DateTimeFormatter.ofPattern("yyyy-MM-dd  HH:mm:ss", Locale.CHINA)
    private var watch: Job? = null

    init {
        view.ranges.addOnButtonCheckedListener { _, id, checked -> if (checked) selected.value = id }
    }

    fun show(visible: Boolean) {
        if (!visible) {
            watch?.cancel()
            watch = null
            return
        }
        if (watch != null) return
        watch = scope.launch {
            combine(selected, TokenUsageMonitor.changes) { id, _ -> id }.collectLatest { id ->
                while (isActive) {
                    val zone = ZoneId.systemDefault()
                    val day = LocalDate.now(zone)
                    val from = when (id) {
                        R.id.today -> day.atStartOfDay(zone).toInstant().toEpochMilli()
                        R.id.week -> day.minusDays(6).atStartOfDay(zone).toInstant().toEpochMilli()
                        else -> 0L
                    }
                    try {
                        render(withContext(Dispatchers.IO) { TokenUsageMonitor.snapshot(from) }, zone)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        MoodLog.w("TOKEN_USAGE_READ_FAILED ${e.javaClass.simpleName}")
                        view.total.text = "—"
                        view.coverage.text = "用量暂时无法读取"
                        view.breakdown.isVisible = false
                        view.recent.removeAllViews()
                        view.notice.isVisible = true
                        view.notice.text = "请重新打开面板或切换时间范围重试。"
                    }
                    val midnight = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                    delay((midnight - System.currentTimeMillis()).coerceAtLeast(1))
                }
            }
        }
    }

    private fun render(snapshot: UsageSnapshot, zone: ZoneId) {
        val data = snapshot.summary
        val empty = data.responses == 0L
        fun quantity(value: Long?) = value?.let(numbers::format) ?: if (empty) "0" else "未上报"
        fun coverage(reports: Long) = if (reports in 1 until data.responses)
            "${numbers.format(reports)} / ${numbers.format(data.responses)} 次上报" else ""
        view.total.text = quantity(data.total)
        view.coverage.text = if (empty) "0 次调用" else
            "${numbers.format(data.responses)} 次调用 · ${numbers.format(data.totalReports)} 次上报总量"
        view.breakdown.isVisible = true
        metric(view.input, "输入", quantity(data.input), coverage(data.inputReports))
        metric(view.output, "输出", quantity(data.output), coverage(data.outputReports))
        metric(view.cached, "缓存命中", quantity(data.cached),
            listOf("已包含在输入中", coverage(data.cacheReports)).filter(String::isNotEmpty).joinToString(" · "))
        val rate = data.pairedInput?.takeIf { it > 0 }?.let { (data.pairedHits ?: 0).toDouble() / it }
        metric(view.hitRate, "缓存命中率", rate?.let(percent::format) ?: "—", "按同时上报输入和命中量的调用计算")
        view.rateBar.isVisible = rate != null
        if (rate != null) view.rateBar.progress = (rate * 1000).roundToInt()

        view.notice.isVisible = empty || data.responses > snapshot.recent.size
        view.notice.text = if (empty) "这段时间还没有模型调用。使用一次意图分析或帮忙回复后，可在这里查看用量。" else "显示最近 ${snapshot.recent.size} 次"
        val inflater = LayoutInflater.from(view.root.context)
        view.recent.removeAllViews()
        for (event in snapshot.recent) {
            val row = TokenUsageCallBinding.inflate(inflater, view.recent, false)
            val usage = event.usage
            row.time.text = time.format(Instant.ofEpochMilli(event.at).atZone(zone))
            row.model.text = event.model
            row.counts.text = "输入 ${quantity(usage.input)}   ·   输出 ${quantity(usage.output)}\n" +
                "缓存命中 ${quantity(usage.cached)}   ·   总量 ${quantity(usage.total)}"
            view.recent.addView(row.root)
        }
    }

    private fun metric(row: TokenUsageMetricBinding, label: String, value: String, detail: String) {
        row.label.text = label
        row.value.text = value
        row.detail.text = detail
        row.detail.isVisible = detail.isNotEmpty()
    }
}
