package dev.jev.wechatmood.ui

import android.view.LayoutInflater
import android.os.Bundle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.core.view.isVisible
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.databinding.TokenUsageCallBinding
import dev.jev.wechatmood.databinding.TokenUsageMetricBinding
import dev.jev.wechatmood.databinding.TokenUsagePanelBinding
import dev.jev.wechatmood.usage.TokenUsageMonitor
import dev.jev.wechatmood.usage.UsageSnapshot
import dev.jev.wechatmood.usage.ChatKind
import dev.jev.wechatmood.usage.UsageChat
import dev.jev.wechatmood.usage.UsageFilter
import dev.jev.wechatmood.usage.UsagePeriod
import dev.jev.wechatmood.usage.UsageQuery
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
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private data class DashboardSelection(val period: UsagePeriod = UsagePeriod.TODAY, val day: LocalDate? = null,
    val month: YearMonth? = null, val filter: UsageFilter = UsageFilter(), val chatName: String? = null)

internal class TokenUsageUi(private val view: TokenUsagePanelBinding, private val scope: CoroutineScope, state: Bundle?) {
    private val selected = MutableStateFlow(DashboardSelection(
        UsagePeriod.entries.firstOrNull { it.name == state?.getString("usage_period") } ?: UsagePeriod.TODAY,
        state?.getString("usage_day")?.let(LocalDate::parse), state?.getString("usage_month")?.let(YearMonth::parse),
        UsageFilter(state?.getString("usage_kind")?.let(ChatKind::read), state?.getString("usage_chat")),
        state?.getString("usage_label")))
    private val visuals = UsageVisuals(view) { date ->
        selected.value = selected.value.copy(period = UsagePeriod.DATE, day = date, month = YearMonth.from(date))
    }
    private var chats: List<UsageChat> = emptyList()
    private val numbers = NumberFormat.getIntegerInstance(Locale.CHINA)
    private val percent = NumberFormat.getPercentInstance(Locale.CHINA).apply { maximumFractionDigits = 1 }
    private val time = DateTimeFormatter.ofPattern("yyyy-MM-dd  HH:mm:ss", Locale.CHINA)
    private var watch: Job? = null

    init {
        view.ranges.isSaveEnabled = false
        listOf(view.today to UsagePeriod.TODAY, view.week to UsagePeriod.WEEK, view.all to UsagePeriod.ALL).forEach { (button, period) ->
            button.isSaveEnabled = false
            button.setOnClickListener {
                view.ranges.check(button.id)
                selected.value = selected.value.copy(period = period, day = null, month = null)
            }
        }
        view.previousMonth.setOnClickListener { moveMonth(-1) }
        view.nextMonth.setOnClickListener { moveMonth(1) }
        view.kindFilter.setOnClickListener {
            val kinds = listOf(null) + ChatKind.entries
            val labels = kinds.map { it?.title ?: "全部类型" }.toTypedArray()
            MaterialAlertDialogBuilder(view.root.context).setTitle("对话分类")
                .setSingleChoiceItems(labels, kinds.indexOf(selected.value.filter.kind)) { dialog, index ->
                    selected.value = selected.value.copy(filter = UsageFilter(kinds[index]), chatName = null)
                    dialog.dismiss()
                }.show()
        }
        view.chatFilter.setOnClickListener { chooseChat() }
        view.moreChats.setOnClickListener { chooseChat() }
    }

    private fun moveMonth(delta: Long) {
        val month = (selected.value.month ?: YearMonth.now()).plusMonths(delta)
        if (month <= YearMonth.now()) selected.value = selected.value.copy(month = month)
    }

    private fun chooseChat() {
        val options = chats
        val rows = listOf("全部对话") + options.map {
            "${it.label} · ${it.kind.title}\n${it.calls} 次调用 · " + (it.total?.let { n -> "${numbers.format(n)} Token" } ?: "总量未上报")
        }
        val filter = selected.value.filter
        val checked = if (filter.chat == null) 0 else options.indexOfFirst { it.kind == filter.kind && it.key == filter.chat }
            .let { if (it < 0) -1 else it + 1 }
        MaterialAlertDialogBuilder(view.root.context).setTitle("按对话查看")
            .setSingleChoiceItems(rows.toTypedArray(), checked) { dialog, index ->
                val chat = options.getOrNull(index - 1)
                selected.value = selected.value.copy(filter = if (chat == null) filter.copy(chat = null)
                    else UsageFilter(chat.kind, chat.key), chatName = chat?.label)
                dialog.dismiss()
            }.show()
    }

    fun save(out: Bundle) = with(selected.value) {
        out.putString("usage_period", period.name)
        out.putString("usage_day", day?.toString())
        out.putString("usage_month", month?.toString())
        out.putString("usage_kind", filter.kind?.name)
        out.putString("usage_chat", filter.chat)
        out.putString("usage_label", chatName)
    }

    fun show(visible: Boolean) {
        if (!visible) {
            watch?.cancel()
            watch = null
            return
        }
        if (watch != null) return
        watch = scope.launch {
            combine(selected, TokenUsageMonitor.changes) { selection, _ -> selection }.collectLatest { selection ->
                while (isActive) {
                    val zone = ZoneId.systemDefault()
                    val day = LocalDate.now(zone)
                    val query = UsageQuery(selection.period, selection.day ?: day, selection.month ?: YearMonth.from(day),
                        day, zone, selection.filter)
                    when (selection.period) {
                        UsagePeriod.TODAY -> view.ranges.check(R.id.today)
                        UsagePeriod.WEEK -> view.ranges.check(R.id.week)
                        UsagePeriod.ALL -> view.ranges.check(R.id.all)
                        UsagePeriod.DATE -> view.ranges.clearChecked()
                    }
                    view.kindFilter.text = "${selection.filter.kind?.title ?: "对话分类"} ▾"
                    view.chatFilter.text = "${selection.chatName ?: "全部对话"} ▾"
                    try {
                        render(withContext(Dispatchers.IO) { TokenUsageMonitor.snapshot(query) }, query)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        MoodLog.w("TOKEN_USAGE_READ_FAILED ${e.javaClass.simpleName}")
                        view.total.text = "—"
                        view.coverage.text = "用量暂时无法读取"
                        view.breakdown.isVisible = false
                        chats = emptyList()
                        renderChats(null)
                        visuals.clear()
                        view.recent.removeAllViews()
                        view.recent.isVisible = false
                        view.notice.isVisible = true
                        view.notice.text = "请重新打开面板或切换时间范围重试。"
                    }
                    val midnight = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                    delay((midnight - System.currentTimeMillis()).coerceAtLeast(1))
                }
            }
        }
    }

    private fun render(snapshot: UsageSnapshot, query: UsageQuery) {
        chats = snapshot.chats
        visuals.chart(snapshot.trend)
        visuals.calendar(query, snapshot.calendar)
        renderChats(query.filter.chat)
        val data = snapshot.summary
        val empty = data.responses == 0L
        fun quantity(value: Long?) = value?.let(numbers::format) ?: if (empty) "0" else "未上报"
        fun coverage(reports: Long) = if (reports in 1 until data.responses)
            "${numbers.format(reports)} / ${numbers.format(data.responses)} 次上报" else ""
        view.total.text = quantity(data.total)
        val period = when (query.period) {
            UsagePeriod.TODAY -> "今天"
            UsagePeriod.WEEK -> "近 7 天"
            UsagePeriod.ALL -> "全部日期"
            UsagePeriod.DATE -> query.day.toString()
        }
        view.coverage.text = "$period · ${numbers.format(data.responses)} 次调用" +
            if (empty) "" else " · ${numbers.format(data.totalReports)} 次上报总量"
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
        view.notice.text = if (empty) "所选日期和对话没有调用记录。" else "显示最近 ${snapshot.recent.size} 次"
        val inflater = LayoutInflater.from(view.root.context)
        view.recent.removeAllViews()
        view.recent.isVisible = snapshot.recent.isNotEmpty()
        snapshot.recent.forEachIndexed { idx, event ->
            if (idx > 0) {
                view.recent.addView(android.view.View(view.root.context).apply {
                    setBackgroundColor(context.getColor(R.color.outline_soft))
                }, android.widget.LinearLayout.LayoutParams(-1, (view.root.resources.displayMetrics.density).toInt().coerceAtLeast(1)))
            }
            val row = TokenUsageCallBinding.inflate(inflater, view.recent, false)
            val usage = event.usage
            row.time.text = time.format(Instant.ofEpochMilli(event.at).atZone(query.zone)) + " · " + event.scope.kind.title
            row.model.text = listOf(event.scope.label, event.scope.action, event.model)
                .filter { it.isNotBlank() }.distinct().joinToString(" · ")
            row.counts.text = "输入 ${quantity(usage.input)}  ·  输出 ${quantity(usage.output)}\n" +
                "缓存命中 ${quantity(usage.cached)}  ·  总量 ${quantity(usage.total)}"
            view.recent.addView(row.root)
        }
    }

    private fun metric(row: TokenUsageMetricBinding, label: String, value: String, detail: String) {
        row.label.text = label
        row.value.text = value
        row.detail.text = detail
        row.detail.isVisible = detail.isNotEmpty()
    }

    private fun renderChats(selectedKey: String?) {
        val visible = chats.filter { selectedKey == null || it.key == selectedKey }
        view.chatHeading.isVisible = visible.isNotEmpty()
        view.chatRows.isVisible = visible.isNotEmpty()
        view.moreChats.isVisible = visible.size > 5
        view.chatRows.removeAllViews()
        val inflater = LayoutInflater.from(view.root.context)
        val topChats = visible.take(5)
        topChats.forEachIndexed { idx, chat ->
            if (idx > 0) {
                view.chatRows.addView(android.view.View(view.root.context).apply {
                    setBackgroundColor(context.getColor(R.color.outline_soft))
                }, android.widget.LinearLayout.LayoutParams(-1, (view.root.resources.displayMetrics.density).toInt().coerceAtLeast(1)))
            }
            val row = TokenUsageMetricBinding.inflate(inflater, view.chatRows, false)
            metric(row, chat.label, chat.total?.let(numbers::format) ?: "未上报",
                "${chat.kind.title} · ${numbers.format(chat.calls)} 次调用")
            row.root.isFocusable = true
            row.root.setOnClickListener {
                selected.value = selected.value.copy(filter = UsageFilter(chat.kind, chat.key), chatName = chat.label)
            }
            view.chatRows.addView(row.root)
        }
    }
}
