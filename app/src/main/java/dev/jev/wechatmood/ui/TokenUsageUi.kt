package dev.jev.wechatmood.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.databinding.TokenUsageBarRowBinding
import dev.jev.wechatmood.databinding.TokenUsageCalendarDialogBinding
import dev.jev.wechatmood.databinding.TokenUsageCallBinding
import dev.jev.wechatmood.databinding.TokenUsagePanelBinding
import dev.jev.wechatmood.usage.BudgetLevel
import dev.jev.wechatmood.usage.BudgetMeter
import dev.jev.wechatmood.usage.ChatKind
import dev.jev.wechatmood.usage.CostTotals
import dev.jev.wechatmood.usage.ModelPrice
import dev.jev.wechatmood.usage.PriceFormatter
import dev.jev.wechatmood.usage.PricingStorage
import dev.jev.wechatmood.usage.TokenUsageMonitor
import dev.jev.wechatmood.usage.UsageAction
import dev.jev.wechatmood.usage.UsageChat
import dev.jev.wechatmood.usage.UsageFilter
import dev.jev.wechatmood.usage.UsageModel
import dev.jev.wechatmood.usage.UsagePeriod
import dev.jev.wechatmood.usage.UsageQuery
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
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private data class DashboardSelection(
    val period: UsagePeriod = UsagePeriod.TODAY,
    val day: LocalDate? = null,
    val month: YearMonth? = null,
    val filter: UsageFilter = UsageFilter(),
    val chatName: String? = null,
)

internal class TokenUsageUi(
    private val view: TokenUsagePanelBinding,
    private val scope: CoroutineScope,
    state: Bundle?,
) {
    private val selected = MutableStateFlow(
        DashboardSelection(
            UsagePeriod.entries.firstOrNull { it.name == state?.getString("usage_period") } ?: UsagePeriod.TODAY,
            state?.getString("usage_day")?.let(LocalDate::parse),
            state?.getString("usage_month")?.let(YearMonth::parse),
            UsageFilter(
                state?.getString("usage_kind")?.let(ChatKind::read),
                state?.getString("usage_chat"),
                state?.getString("usage_action"),
            ),
            state?.getString("usage_label"),
        )
    )
    private val visuals = UsageVisuals(view) { date ->
        selected.value = selected.value.copy(period = UsagePeriod.DATE, day = date, month = YearMonth.from(date))
    }
    private var chats: List<UsageChat> = emptyList()
    private var lastSnapshot: UsageSnapshot? = null
    private var lastQuery: UsageQuery? = null
    private var recentExpanded = false
    private var calendarDialog: AlertDialog? = null
    private var calendarDialogBinding: TokenUsageCalendarDialogBinding? = null
    private val numbers = NumberFormat.getIntegerInstance(Locale.CHINA)
    private val percent = NumberFormat.getPercentInstance(Locale.CHINA).apply { maximumFractionDigits = 1 }
    private val timeShort = DateTimeFormatter.ofPattern("HH:mm", Locale.CHINA)
    private val dateTimeShort = DateTimeFormatter.ofPattern("M/d HH:mm", Locale.CHINA)
    private val dateShort = DateTimeFormatter.ofPattern("M月d日", Locale.CHINA)
    private var watch: Job? = null

    init {
        view.ranges.isSaveEnabled = false
        listOf(view.today to UsagePeriod.TODAY, view.week to UsagePeriod.WEEK, view.all to UsagePeriod.ALL).forEach { (button, period) ->
            button.isSaveEnabled = false
            button.setOnClickListener {
                view.ranges.check(button.id)
                recentExpanded = false
                selected.value = selected.value.copy(period = period, day = null, month = null)
            }
        }
        view.configurePricing.setOnClickListener {
            ModelPricingUi.openHub(view.root.context, lastSnapshot?.knownModels.orEmpty())
        }
        view.budgetCard.setOnClickListener {
            ModelPricingUi.openBudgetEditor(view.root.context)
        }
        view.pickDate.setOnClickListener { openCalendarPicker() }
        view.clearFilter.setOnClickListener {
            recentExpanded = false
            val cur = selected.value
            selected.value = DashboardSelection(
                period = if (cur.period == UsagePeriod.DATE) UsagePeriod.TODAY else cur.period,
            )
        }
        view.kindFilter.setOnClickListener {
            val kinds = listOf(null) + ChatKind.entries
            val labels = kinds.map { it?.title ?: "全部类型" }.toTypedArray()
            MaterialAlertDialogBuilder(view.root.context).setTitle("筛选聊天类型")
                .setSingleChoiceItems(labels, kinds.indexOf(selected.value.filter.kind)) { dialog, index ->
                    selected.value = selected.value.copy(
                        filter = selected.value.filter.copy(kind = kinds[index], chat = null),
                        chatName = null,
                    )
                    dialog.dismiss()
                }.show()
        }
        view.moreChats.setOnClickListener { chooseChat() }
        view.emptyAction.setOnClickListener {
            val cur = selected.value
            if (hasActiveFilter(cur)) {
                selected.value = DashboardSelection(
                    period = if (cur.period == UsagePeriod.DATE) UsagePeriod.TODAY else cur.period,
                )
            } else {
                selected.value = cur.copy(period = UsagePeriod.WEEK, day = null, month = null)
            }
        }
        view.toggleRecent.setOnClickListener {
            recentExpanded = !recentExpanded
            val snap = lastSnapshot ?: return@setOnClickListener
            val q = lastQuery ?: return@setOnClickListener
            renderRecent(snap, q)
        }
    }

    private fun hasActiveFilter(sel: DashboardSelection): Boolean =
        sel.period == UsagePeriod.DATE || sel.filter.chat != null || sel.filter.action != null || sel.filter.kind != null

    private fun moveMonth(delta: Long) {
        val month = (selected.value.month ?: YearMonth.now()).plusMonths(delta)
        if (month <= YearMonth.now()) selected.value = selected.value.copy(month = month)
    }

    private fun openCalendarPicker() {
        calendarDialog?.dismiss()
        val ctx = view.root.context
        val dialogUi = TokenUsageCalendarDialogBinding.inflate(LayoutInflater.from(ctx))
        calendarDialogBinding = dialogUi
        dialogUi.previousMonth.setOnClickListener { moveMonth(-1) }
        dialogUi.nextMonth.setOnClickListener { moveMonth(1) }
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle("按日期查看")
            .setView(dialogUi.root)
            .setNegativeButton("关闭", null)
            .create()
        dialog.setOnDismissListener {
            if (calendarDialog === dialog) {
                calendarDialog = null
                calendarDialogBinding = null
            }
        }
        calendarDialog = dialog
        lastQuery?.let { q ->
            lastSnapshot?.let { snap ->
                visuals.renderCalendarDialog(dialogUi, q, snap.calendar) { picked ->
                    selected.value = selected.value.copy(period = UsagePeriod.DATE, day = picked, month = YearMonth.from(picked))
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun chooseChat() {
        val options = chats
        val chatCosts = lastSnapshot?.chatCosts.orEmpty()
        val rows = listOf("全部聊天") + options.map {
            val costStr = chatCosts[it.kind to it.key]?.takeIf { c -> c.hasPriced }
                ?.let { c -> " · 约 ${PriceFormatter.formatMap(c.byCurrency)}" } ?: ""
            "${it.label} · ${it.kind.title}\n${it.calls} 次 · " +
                (it.total?.let { n -> "${numbers.format(n)} Token" } ?: "用量未上报") + costStr
        }
        val filter = selected.value.filter
        val checked = if (filter.chat == null) 0 else options.indexOfFirst { it.kind == filter.kind && it.key == filter.chat }
            .let { if (it < 0) -1 else it + 1 }
        MaterialAlertDialogBuilder(view.root.context).setTitle("选择聊天")
            .setSingleChoiceItems(rows.toTypedArray(), checked) { dialog, index ->
                val chat = options.getOrNull(index - 1)
                selected.value = selected.value.copy(
                    filter = if (chat == null) filter.copy(chat = null)
                    else filter.copy(kind = chat.kind, chat = chat.key),
                    chatName = chat?.label,
                )
                dialog.dismiss()
            }.show()
    }

    fun save(out: Bundle) = with(selected.value) {
        out.putString("usage_period", period.name)
        out.putString("usage_day", day?.toString())
        out.putString("usage_month", month?.toString())
        out.putString("usage_kind", filter.kind?.name)
        out.putString("usage_chat", filter.chat)
        out.putString("usage_action", filter.action)
        out.putString("usage_label", chatName)
    }

    fun show(visible: Boolean) {
        if (!visible) {
            watch?.cancel()
            watch = null
            calendarDialog?.dismiss()
            calendarDialog = null
            calendarDialogBinding = null
            return
        }
        if (watch != null) return
        watch = scope.launch {
            combine(selected, TokenUsageMonitor.changes, PricingStorage.changes) { selection, _, _ -> selection }
                .collectLatest { selection ->
                    while (isActive) {
                        val zone = ZoneId.systemDefault()
                        val day = LocalDate.now(zone)
                        val query = UsageQuery(
                            selection.period,
                            selection.day ?: day,
                            selection.month ?: YearMonth.from(day),
                            day,
                            zone,
                            selection.filter,
                        )
                        when (selection.period) {
                            UsagePeriod.TODAY -> view.ranges.check(R.id.today)
                            UsagePeriod.WEEK -> view.ranges.check(R.id.week)
                            UsagePeriod.ALL -> view.ranges.check(R.id.all)
                            UsagePeriod.DATE -> view.ranges.clearChecked()
                        }
                        view.pickDate.text = if (selection.period == UsagePeriod.DATE) dateShort.format(query.day) else "查某天"
                        view.kindFilter.text = "${selection.filter.kind?.title ?: "全部类型"} ▾"
                        renderFilterBar(selection, query)
                        try {
                            val ctx = view.root.context
                            val prices = withContext(Dispatchers.IO) { PricingStorage.prices(ctx) }
                            val budget = withContext(Dispatchers.IO) { PricingStorage.budget(ctx) }
                            val snap = withContext(Dispatchers.IO) { TokenUsageMonitor.snapshot(query, prices, budget) }
                            lastSnapshot = snap
                            lastQuery = query
                            render(snap, query, prices)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            MoodLog.w("TOKEN_USAGE_READ_FAILED ${e.javaClass.simpleName}")
                            showErrorState()
                        }
                        val midnight = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                        delay((midnight - System.currentTimeMillis()).coerceAtLeast(1))
                    }
                }
        }
    }

    private fun showErrorState() {
        view.total.text = "—"
        view.heroSub.isVisible = false
        view.callCountBadge.text = "读取失败"
        view.cacheStrip.isVisible = false
        view.inputVal.text = "—"
        view.outputVal.text = "—"
        view.cachedVal.text = "—"
        view.reportFootnote.isVisible = false
        view.budgetCard.isVisible = false
        view.actionSection.isVisible = false
        view.chatSection.isVisible = false
        view.trendSection.isVisible = false
        view.modelSection.isVisible = false
        view.recentSection.isVisible = false
        view.emptyCard.isVisible = true
        view.emptyText.text = "用量暂时无法读取，请切换时间范围或稍后重试。"
        view.emptyAction.isVisible = false
        visuals.clear()
    }

    private fun renderFilterBar(selection: DashboardSelection, query: UsageQuery) {
        val parts = buildList {
            if (selection.period == UsagePeriod.DATE) add(query.day.toString())
            if (selection.chatName != null) add(selection.chatName)
            else if (selection.filter.kind != null) add(selection.filter.kind.title)
            if (selection.filter.action != null) add(selection.filter.action.ifBlank { "其他功能" })
        }
        view.filterBar.isVisible = parts.isNotEmpty()
        if (parts.isNotEmpty()) {
            view.filterSummary.text = "正在查看：${parts.joinToString(" · ")}"
        }
    }

    private fun render(snapshot: UsageSnapshot, query: UsageQuery, prices: Map<String, ModelPrice>) {
        val ctx = view.root.context
        chats = snapshot.chats
        val data = snapshot.summary
        val cost = snapshot.cost
        val empty = data.responses == 0L
        fun quantity(value: Long?) = value?.let(numbers::format) ?: if (empty) "0" else "—"

        val periodPrefix = when (query.period) {
            UsagePeriod.TODAY -> "今日"
            UsagePeriod.WEEK -> "近 7 天"
            UsagePeriod.ALL -> "累计"
            UsagePeriod.DATE -> "${dateShort.format(query.day)} "
        }
        view.configurePricing.text = if (prices.isEmpty()) "设单价" else "单价"
        view.callCountBadge.text = "${numbers.format(data.responses)} 次调用"

        if (cost.hasPriced) {
            view.periodTitle.text = "${periodPrefix}估算费用"
            view.total.text = PriceFormatter.formatMap(cost.byCurrency)
            view.totalUnit.isVisible = false
            view.heroSub.isVisible = true
            view.heroSub.text = "共 ${quantity(data.total)} Token"
        } else {
            view.periodTitle.text = "${periodPrefix}消耗"
            view.total.text = quantity(data.total)
            view.totalUnit.isVisible = data.total != null || empty
            view.heroSub.isVisible = false
        }

        view.inputVal.text = quantity(data.input)
        view.outputVal.text = quantity(data.output)
        view.cachedVal.text = quantity(data.cached)

        val rate = data.pairedInput?.takeIf { it > 0 }?.let { (data.pairedHits ?: 0).toDouble() / it }
        val showCache = (rate != null && (data.pairedHits ?: 0L) > 0L) || cost.hasTimeAdjustment
        view.cacheStrip.isVisible = showCache
        if (showCache) {
            val summaryParts = buildList {
                if (cost.hasCacheSavings && rate != null) {
                    add("缓存省下 ${PriceFormatter.formatMap(cost.cacheSavedByCurrency)}（命中 ${percent.format(rate)}）")
                } else if (rate != null && (data.pairedHits ?: 0L) > 0L) {
                    add("缓存命中 ${percent.format(rate)} · 省下 ${numbers.format(data.pairedHits ?: 0L)} 输入 Token")
                }
                if (cost.hasTimeAdjustment) {
                    val savedMap = cost.timeDeltaByCurrency.filterValues { it > 1e-9 }
                    val extraMap = cost.timeDeltaByCurrency.filterValues { it < -1e-9 }.mapValues { -it.value }
                    if (savedMap.isNotEmpty()) add("分时段省下 ${PriceFormatter.formatMap(savedMap)}")
                    if (extraMap.isNotEmpty()) add("分时段上浮 ${PriceFormatter.formatMap(extraMap)}")
                }
            }
            view.cacheSummary.text = summaryParts.joinToString(" · ")
            view.rateBar.isVisible = rate != null && (data.pairedHits ?: 0L) > 0L
            if (rate != null) view.rateBar.progress = (rate * 1000).roundToInt().coerceIn(0, 1000)
        }

        val unreported = data.responses - data.totalReports
        when {
            !empty && prices.isEmpty() -> {
                view.reportFootnote.isVisible = true
                view.reportFootnote.text = "设置模型单价后，可查看估算费用与预算监控 →"
                view.reportFootnote.setTextColor(ctx.getColor(R.color.brand_primary))
                view.reportFootnote.setOnClickListener {
                    ModelPricingUi.openHub(ctx, snapshot.knownModels)
                }
            }
            !empty && cost.unpricedModelCalls > 0 -> {
                view.reportFootnote.isVisible = true
                view.reportFootnote.text = "另有 ${numbers.format(cost.unpricedModelCalls)} 次调用未设单价 · 点此补全"
                view.reportFootnote.setTextColor(ctx.getColor(R.color.brand_primary))
                view.reportFootnote.setOnClickListener {
                    ModelPricingUi.openHub(ctx, snapshot.knownModels)
                }
            }
            !empty && (unreported > 0 || cost.missingSplitCalls > 0) -> {
                view.reportFootnote.isVisible = true
                val missing = maxOf(unreported, cost.missingSplitCalls)
                view.reportFootnote.text = "其中 ${numbers.format(missing)} 次服务商未返回完整明细"
                view.reportFootnote.setTextColor(ctx.getColor(R.color.text_secondary))
                view.reportFootnote.setOnClickListener(null)
            }
            else -> {
                view.reportFootnote.isVisible = false
                view.reportFootnote.setOnClickListener(null)
            }
        }

        renderBudgets(snapshot.budgetMeters)

        // Update live calendar dialog if currently open
        calendarDialogBinding?.let { dialogUi ->
            val dialog = calendarDialog
            visuals.renderCalendarDialog(dialogUi, query, snapshot.calendar) { picked ->
                selected.value = selected.value.copy(period = UsagePeriod.DATE, day = picked, month = YearMonth.from(picked))
                dialog?.dismiss()
            }
        }

        view.emptyCard.isVisible = empty
        if (empty) {
            val cur = selected.value
            val filtered = hasActiveFilter(cur)
            view.emptyText.text = when {
                filtered -> "当前筛选条件下没有调用记录"
                query.period == UsagePeriod.TODAY -> "今天还没有模型调用记录"
                else -> "这一段时间还没有模型调用记录"
            }
            view.emptyAction.isVisible = filtered || query.period == UsagePeriod.TODAY
            view.emptyAction.text = if (filtered) "清除筛选" else "看看近 7 天"
        }

        renderActions(snapshot.actions, snapshot.actionCosts, query.filter.action)
        renderChats(snapshot.chats, snapshot.chatCosts, query.filter.chat)

        val showTrend = !empty
        view.trendSection.isVisible = showTrend
        if (showTrend) {
            visuals.chart(snapshot.trend, query.period)
        } else {
            visuals.clear()
        }

        renderModels(snapshot.models, snapshot.modelCosts, prices)
        renderRecent(snapshot, query)
    }

    private fun renderBudgets(meters: List<BudgetMeter>) {
        view.budgetCard.isVisible = meters.isNotEmpty()
        view.budgetCard.removeAllViews()
        if (meters.isEmpty()) return

        val ctx = view.root.context
        val dp = ctx.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).roundToInt()

        meters.forEachIndexed { idx, meter ->
            if (idx > 0) {
                view.budgetCard.addView(View(ctx).apply {
                    setBackgroundColor(ctx.getColor(R.color.outline_soft))
                }, LinearLayout.LayoutParams(-1, px(1).coerceAtLeast(1)).apply {
                    topMargin = px(10)
                    bottomMargin = px(10)
                })
            }
            val (accentColor, badgeBg, badgeText) = when (meter.level) {
                BudgetLevel.EXCEEDED -> Triple(R.color.status_error, R.color.status_error_bg, "已超预算")
                BudgetLevel.WARNING -> Triple(R.color.status_warning, R.color.status_warning_bg, "接近上限")
                BudgetLevel.OK -> Triple(R.color.brand_primary, R.color.intent_surface, "")
            }

            val top = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(TextView(ctx).apply {
                text = meter.label
                textSize = 13f
                setTextColor(ctx.getColor(R.color.text_primary))
            })
            if (badgeText.isNotEmpty()) {
                top.addView(TextView(ctx).apply {
                    text = badgeText
                    textSize = 11f
                    setTextColor(ctx.getColor(accentColor))
                    setBackgroundResource(R.drawable.badge_pill)
                    backgroundTintList = ColorStateList.valueOf(ctx.getColor(badgeBg))
                    setPadding(px(7), px(2), px(7), px(2))
                }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = px(8) })
            }
            top.addView(View(ctx), LinearLayout.LayoutParams(0, 0, 1f))
            top.addView(TextView(ctx).apply {
                text = "${PriceFormatter.format(meter.currency, meter.spent)} / ${PriceFormatter.format(meter.currency, meter.limit)}"
                textSize = 13f
                fontFeatureSettings = "tnum"
                setTextColor(ctx.getColor(if (meter.level == BudgetLevel.OK) R.color.text_primary else accentColor))
            })
            view.budgetCard.addView(top)

            val bar = LinearProgressIndicator(ctx).apply {
                max = 1000
                progress = (meter.ratio * 1000).roundToInt().coerceIn(0, 1000)
                trackCornerRadius = px(4)
                trackThickness = px(6)
                trackColor = ctx.getColor(R.color.surface_container_low)
                setIndicatorColor(ctx.getColor(accentColor))
            }
            view.budgetCard.addView(bar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(7) })
        }
    }

    private fun renderActions(
        actions: List<UsageAction>,
        actionCosts: Map<String, CostTotals>,
        selectedAction: String?,
    ) {
        val visible = actions.filter { it.calls > 0 }
        view.actionSection.isVisible = visible.isNotEmpty()
        view.actionRows.removeAllViews()
        if (visible.isEmpty()) return

        val ctx = view.root.context
        val inflater = LayoutInflater.from(ctx)
        val sumTotal = visible.sumOf { it.total ?: 0L }.coerceAtLeast(1L)
        val maxVal = visible.maxOf { it.total ?: it.calls }.coerceAtLeast(1L)

        visible.forEachIndexed { idx, item ->
            if (idx > 0) addDivider(view.actionRows)
            val row = TokenUsageBarRowBinding.inflate(inflater, view.actionRows, false)
            val name = item.action.ifBlank { "其他调用" }
            val (accentColor, _) = featureColors(name)
            val isSelected = selectedAction != null && selectedAction == item.action
            val itemCost = actionCosts[item.action]?.takeIf { it.hasPriced }

            row.dot.isVisible = true
            row.dot.backgroundTintList = ColorStateList.valueOf(ctx.getColor(accentColor))
            row.title.text = if (isSelected) "$name · 已筛选" else name
            if (isSelected) row.title.setTextColor(ctx.getColor(R.color.brand_primary))

            if (itemCost != null) {
                row.value.text = PriceFormatter.formatMap(itemCost.byCurrency)
                val tokenPart = item.total?.let { "${numbers.format(it)} Token" } ?: ""
                row.meta.text = listOf("${numbers.format(item.calls)} 次", tokenPart)
                    .filter { it.isNotEmpty() }.joinToString(" · ")
            } else {
                row.value.text = item.total?.let(numbers::format) ?: "未上报"
                val ratio = if (item.total != null && sumTotal > 0) {
                    val pct = (item.total * 100.0 / sumTotal).roundToInt()
                    "${numbers.format(item.calls)} 次 · $pct%"
                } else {
                    "${numbers.format(item.calls)} 次"
                }
                row.meta.text = ratio
            }

            val barValue = item.total ?: item.calls
            row.bar.setIndicatorColor(ctx.getColor(accentColor))
            row.bar.progress = ((barValue.toDouble() / maxVal) * 1000).roundToInt().coerceIn(30, 1000)

            row.root.setOnClickListener {
                val cur = selected.value
                val nextAction = if (cur.filter.action == item.action) null else item.action
                selected.value = cur.copy(filter = cur.filter.copy(action = nextAction))
            }
            view.actionRows.addView(row.root)
        }
    }

    private fun renderChats(
        allChats: List<UsageChat>,
        chatCosts: Map<Pair<ChatKind, String>, CostTotals>,
        selectedKey: String?,
    ) {
        val visible = allChats.filter { selectedKey == null || it.key == selectedKey }
        view.chatSection.isVisible = visible.isNotEmpty()
        view.moreChats.isVisible = selectedKey == null && visible.size > 5
        if (visible.size > 5) view.moreChats.text = "查看全部 ${visible.size} 个聊天"
        view.chatRows.removeAllViews()
        if (visible.isEmpty()) return

        val ctx = view.root.context
        val inflater = LayoutInflater.from(ctx)
        val topChats = visible.take(5)
        val maxVal = topChats.maxOf { it.total ?: it.calls }.coerceAtLeast(1L)

        topChats.forEachIndexed { idx, chat ->
            if (idx > 0) addDivider(view.chatRows)
            val row = TokenUsageBarRowBinding.inflate(inflater, view.chatRows, false)
            val warm = idx % 2 == 1
            row.avatar.isVisible = true
            row.avatar.text = chat.label.take(chat.label.offsetByCodePoints(0, 1))
            row.avatar.backgroundTintList = ColorStateList.valueOf(ctx.getColor(if (warm) R.color.reply_surface else R.color.intent_surface))
            row.avatar.setTextColor(ctx.getColor(if (warm) R.color.reply_ink else R.color.brand_primary))

            row.title.text = chat.label
            val chatCost = chatCosts[chat.kind to chat.key]?.takeIf { it.hasPriced }
            if (chatCost != null) {
                row.value.text = PriceFormatter.formatMap(chatCost.byCurrency)
                val tokenPart = chat.total?.let { "${numbers.format(it)} Token" } ?: ""
                row.meta.text = listOf(chat.kind.title, "${numbers.format(chat.calls)} 次", tokenPart)
                    .filter { it.isNotEmpty() }.joinToString(" · ")
            } else {
                row.value.text = chat.total?.let(numbers::format) ?: "未上报"
                row.meta.text = "${chat.kind.title} · ${numbers.format(chat.calls)} 次"
            }

            val barValue = chat.total ?: chat.calls
            row.bar.setIndicatorColor(ctx.getColor(if (warm) R.color.usage_output else R.color.brand_primary))
            row.bar.progress = ((barValue.toDouble() / maxVal) * 1000).roundToInt().coerceIn(30, 1000)

            row.root.setOnClickListener {
                val cur = selected.value
                val same = cur.filter.chat == chat.key && cur.filter.kind == chat.kind
                selected.value = if (same) {
                    cur.copy(filter = cur.filter.copy(chat = null), chatName = null)
                } else {
                    cur.copy(filter = cur.filter.copy(kind = chat.kind, chat = chat.key), chatName = chat.label)
                }
            }
            view.chatRows.addView(row.root)
        }
    }

    private fun renderModels(
        models: List<UsageModel>,
        modelCosts: Map<String, CostTotals>,
        prices: Map<String, ModelPrice>,
    ) {
        val visible = models.filter { it.model.isNotBlank() && it.calls > 0 }
        view.modelSection.isVisible = visible.isNotEmpty()
        view.modelRows.removeAllViews()
        if (visible.isEmpty()) return

        val ctx = view.root.context
        val inflater = LayoutInflater.from(ctx)
        val maxVal = visible.maxOf { it.total ?: it.calls }.coerceAtLeast(1L)

        visible.forEachIndexed { idx, item ->
            if (idx > 0) addDivider(view.modelRows)
            val row = TokenUsageBarRowBinding.inflate(inflater, view.modelRows, false)
            val price = prices[ModelPrice.normalizeKey(item.model)]
            val cost = modelCosts[item.model]?.takeIf { it.hasPriced }
            row.title.text = item.model
            if (cost != null) {
                row.value.text = PriceFormatter.formatMap(cost.byCurrency)
                val tokenPart = item.total?.let { "${numbers.format(it)} Token" } ?: ""
                row.meta.text = listOf("${numbers.format(item.calls)} 次", tokenPart)
                    .filter { it.isNotEmpty() }.joinToString(" · ")
            } else {
                row.value.text = if (price == null) "未设单价" else (item.total?.let(numbers::format) ?: "未上报")
                if (price == null) row.value.setTextColor(ctx.getColor(R.color.text_secondary))
                val tokenPart = item.total?.let { "${numbers.format(it)} Token" } ?: ""
                row.meta.text = listOf("${numbers.format(item.calls)} 次", tokenPart)
                    .filter { it.isNotEmpty() }.joinToString(" · ")
            }
            val barValue = item.total ?: item.calls
            row.bar.setIndicatorColor(ctx.getColor(R.color.usage_cache))
            row.bar.progress = ((barValue.toDouble() / maxVal) * 1000).roundToInt().coerceIn(30, 1000)
            row.root.setOnClickListener {
                ModelPricingUi.openModelEditor(ctx, item.model)
            }
            view.modelRows.addView(row.root)
        }
    }

    private fun renderRecent(snapshot: UsageSnapshot, query: UsageQuery) {
        val list = snapshot.recent
        view.recentSection.isVisible = list.isNotEmpty()
        view.recent.removeAllViews()
        if (list.isEmpty()) {
            view.toggleRecent.isVisible = false
            return
        }

        val limit = if (recentExpanded) list.size else minOf(5, list.size)
        val showing = list.take(limit)
        view.recentCount.text = if (snapshot.summary.responses > list.size) {
            "近 ${list.size} 条"
        } else {
            "共 ${list.size} 条"
        }

        val ctx = view.root.context
        val inflater = LayoutInflater.from(ctx)
        val sameDay = query.period == UsagePeriod.TODAY || query.period == UsagePeriod.DATE
        showing.forEachIndexed { idx, event ->
            if (idx > 0) addDivider(view.recent, inset = false)
            val row = TokenUsageCallBinding.inflate(inflater, view.recent, false)
            val actionName = event.scope.action.ifBlank { event.scope.kind.title }
            val (fgColor, bgColor) = featureColors(actionName)
            row.actionBadge.text = actionName
            row.actionBadge.setTextColor(ctx.getColor(fgColor))
            row.actionBadge.backgroundTintList = ColorStateList.valueOf(ctx.getColor(bgColor))

            row.target.text = event.scope.label.ifBlank { event.scope.kind.title }

            val callCost = snapshot.recentCosts[event.id]
            row.total.text = if (callCost != null) {
                PriceFormatter.format(callCost.currency, callCost.cost)
            } else {
                event.usage.total?.let(numbers::format) ?: "未上报"
            }

            val whenText = Instant.ofEpochMilli(event.at).atZone(query.zone)
                .format(if (sameDay) timeShort else dateTimeShort)
            val tokenPart = if (callCost != null) event.usage.total?.let { "${numbers.format(it)} Token" } else null
            val hitText = if (event.usage.cached != null && event.usage.cached > 0 &&
                event.usage.input != null && event.usage.input > 0
            ) {
                val pct = (event.usage.cached * 100.0 / event.usage.input).roundToInt().coerceIn(0, 100)
                "命中 $pct%"
            } else null
            val timeRuleTag = callCost?.appliedTimePercent?.let { "${it}%计费" }
            row.sub.text = listOfNotNull(whenText, event.model.ifBlank { null }, tokenPart, hitText, timeRuleTag)
                .joinToString(" · ")
            view.recent.addView(row.root)
        }

        val hasMore = list.size > 5
        view.toggleRecent.isVisible = hasMore
        if (hasMore) {
            view.toggleRecent.text = if (recentExpanded) "收起记录" else "展开其余 ${list.size - 5} 条记录"
        }
    }

    private fun featureColors(action: String): Pair<Int, Int> = when {
        action.contains("意图") -> R.color.brand_primary to R.color.intent_surface
        action.contains("回复") -> R.color.usage_output to R.color.reply_surface
        action.contains("话题") -> R.color.reply_ink to R.color.reply_surface
        action.contains("档案") -> R.color.usage_cache to R.color.todo_surface
        action.contains("口吻") -> R.color.status_info to R.color.voice_surface
        else -> R.color.status_neutral to R.color.status_neutral_bg
    }

    private fun addDivider(container: LinearLayout, inset: Boolean = true) {
        val density = container.resources.displayMetrics.density
        val margin = if (inset) (16 * density).roundToInt() else 0
        container.addView(
            View(container.context).apply {
                setBackgroundColor(context.getColor(R.color.outline_soft))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(-1, density.roundToInt().coerceAtLeast(1)).apply {
                marginStart = margin
                marginEnd = margin
            },
        )
    }
}
