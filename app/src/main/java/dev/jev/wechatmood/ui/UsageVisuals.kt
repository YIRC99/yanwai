package dev.jev.wechatmood.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import dev.jev.wechatmood.R
import dev.jev.wechatmood.databinding.TokenUsagePanelBinding
import dev.jev.wechatmood.usage.UsagePeriod
import dev.jev.wechatmood.usage.UsagePoint
import dev.jev.wechatmood.usage.UsageQuery
import java.text.NumberFormat
import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToInt

internal class UsageVisuals(private val view: TokenUsagePanelBinding, private val pickDay: (LocalDate) -> Unit) {
    private val ctx = view.root.context
    private val numbers = NumberFormat.getIntegerInstance(Locale.CHINA)
    private var selectedBin: Long? = null
    private var previousTrend: List<UsagePoint> = emptyList()

    fun chart(points: List<UsagePoint>) {
        if (points == previousTrend) return
        previousTrend = points
        view.bars.removeAllViews()
        val max = points.maxOf { maxOf(it.input ?: 0, it.output ?: 0, it.cached ?: 0) }
        val hasData = points.any { it.calls > 0 }
        view.scale.text = when {
            max > 0 -> "纵轴 0 – ${numbers.format(max)} Token"
            hasData -> "暂无正数用量"
            else -> "所选范围暂无调用"
        }
        var current = points.indexOfFirst { it.bin.start == selectedBin }
        if (current == -1) current = points.indexOfLast { it.calls > 0 }.coerceAtLeast(0)
        fun select(index: Int) {
            val point = points[index]
            selectedBin = point.bin.start
            for (i in 0 until view.bars.childCount) {
                view.bars.getChildAt(i).apply {
                    isSelected = i == index
                    background = GradientDrawable().apply {
                        cornerRadius = dp(10).toFloat()
                        setColor(ctx.getColor(if (isSelected) R.color.surface_container_low else R.color.panel_surface))
                    }
                }
            }
            view.pointDetail.text = describe(point)
        }
        points.forEachIndexed { i, point ->
            val column = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                isFocusable = true
                contentDescription = describe(point)
                addView(BarGlyph(ctx, point, max), LinearLayout.LayoutParams(-1, dp(94)))
                addView(text(point.bin.label, 12f), LinearLayout.LayoutParams(-1, -2))
                setOnClickListener { select(i) }
            }
            view.bars.addView(column, weight())
        }
        select(current)
    }

    private fun describe(point: UsagePoint): String {
        if (point.calls == 0L) return "${point.bin.title} · 无调用"
        fun number(n: Long?) = n?.let(numbers::format) ?: "未上报"
        return "${point.bin.title} · ${point.calls} 次调用\n输入 ${number(point.input)}   输出 ${number(point.output)}   命中 ${number(point.cached)}"
    }

    fun calendar(query: UsageQuery, days: List<UsagePoint>) {
        view.monthLabel.text = "${query.month.year} 年 ${query.month.monthValue} 月"
        val selectedDate = when (query.period) {
            UsagePeriod.DATE -> query.day
            UsagePeriod.TODAY -> query.today
            else -> null
        }
        val activeDay = selectedDate?.takeIf { it.year == query.month.year && it.month == query.month.month }
        view.daySummary.isVisible = activeDay != null
        if (activeDay != null) {
            val point = days[activeDay.dayOfMonth - 1]
            view.daySummary.text = "$activeDay · ${point.calls} 次调用" +
                (point.total?.let { " · ${numbers.format(it)} Token" } ?: if (point.calls > 0) " · 总量未上报" else "")
        }
        view.nextMonth.isEnabled = query.month.atEndOfMonth() < query.today
        view.nextMonth.alpha = if (view.nextMonth.isEnabled) 1f else .32f
        view.calendarGrid.removeAllViews()
        val week = listOf("一", "二", "三", "四", "五", "六", "日")
        val headings = LinearLayout(ctx)
        for (d in week) headings.addView(text(d, 12f), weight())
        view.calendarGrid.addView(headings)
        val offset = query.month.atDay(1).dayOfWeek.value - 1
        val rows = (offset + days.size + 6) / 7
        for (row in 0 until rows) {
            val line = LinearLayout(ctx)
            for (col in 0..6) {
                val index = row * 7 + col - offset
                if (index !in days.indices) {
                    line.addView(View(ctx), weight())
                    continue
                }
                val date = query.month.atDay(index + 1)
                val point = days[index]
                val selected = date == selectedDate
                val future = date > query.today
                val day = text(date.dayOfMonth.toString(), 15f)
                val ink = ctx.getColor(if (selected) R.color.brand_on_primary else R.color.text_primary)
                day.setTextColor(ink)
                val marker = View(ctx).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(if (selected) ink else ctx.getColor(R.color.brand_primary))
                    }
                    visibility = if (point.calls > 0) View.VISIBLE else View.INVISIBLE
                }
                val cell = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    isSelected = selected
                    isFocusable = !future
                    val surface = GradientDrawable().apply {
                        cornerRadius = dp(10).toFloat()
                        setColor(ctx.getColor(if (selected) R.color.brand_primary else R.color.panel_surface))
                        if (!selected && date == query.today) setStroke(dp(1), ctx.getColor(R.color.brand_primary))
                    }
                    background = RippleDrawable(ColorStateList.valueOf(ctx.getColor(R.color.outline_subtle)), surface, null)
                    contentDescription = "$date，${point.calls} 次调用" + (point.total?.let { "，${numbers.format(it)} Token" } ?: "")
                    addView(day)
                    addView(marker, LinearLayout.LayoutParams(dp(4), dp(4)))
                    setOnClickListener { pickDay(date) }
                    isEnabled = !future
                    if (future) alpha = .4f
                }
                line.addView(cell, LinearLayout.LayoutParams(0, dp(48), 1f))
            }
            view.calendarGrid.addView(line)
        }
    }

    fun clear() {
        previousTrend = emptyList()
        view.bars.removeAllViews()
        view.pointDetail.text = ""
        view.scale.text = "用量暂时无法读取"
        view.calendarGrid.removeAllViews()
        view.daySummary.isVisible = false
    }

    private fun text(value: String, sp: Float) = TextView(ctx).apply {
        text = value
        textSize = sp
        gravity = Gravity.CENTER
        setTextColor(ctx.getColor(R.color.text_secondary))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private fun weight() = LinearLayout.LayoutParams(0, -2, 1f)
    private fun dp(value: Int) = (value * ctx.resources.displayMetrics.density).roundToInt()
}

private class BarGlyph(context: Context, private val point: UsagePoint, private val max: Long) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val colors = listOf(R.color.brand_primary, R.color.usage_output, R.color.usage_cache).map(context::getColor)
    private val density = resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bottom = height - 3 * density
        val plot = bottom - 6 * density
        paint.color = context.getColor(R.color.outline_soft)
        for (i in 0..2) {
            val y = bottom - i * plot / 2
            canvas.drawLine(0f, y, width.toFloat(), y, paint)
        }
        if (max <= 0L) return
        val bar = minOf(width * .21f, 12 * density)
        val gap = bar * .18f
        val start = (width - (3 * bar + 2 * gap)) / 2
        val radius = 3f * density
        listOf(point.input, point.output, point.cached).forEachIndexed { index, n ->
            if (n != null && n > 0) {
                val left = start + index * (bar + gap)
                val h = (plot * (n.toDouble() / max)).toFloat().coerceAtLeast(2f * density)
                paint.color = colors[index]
                canvas.drawRoundRect(left, bottom - h, left + bar, bottom, radius, radius, paint)
            }
        }
    }
}
