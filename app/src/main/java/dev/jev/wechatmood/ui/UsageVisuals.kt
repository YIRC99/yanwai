package dev.jev.wechatmood.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import androidx.core.view.isVisible
import dev.jev.wechatmood.R
import dev.jev.wechatmood.databinding.TokenUsageCalendarDialogBinding
import dev.jev.wechatmood.databinding.TokenUsagePanelBinding
import dev.jev.wechatmood.usage.UsagePeriod
import dev.jev.wechatmood.usage.UsagePoint
import dev.jev.wechatmood.usage.UsageQuery
import java.text.NumberFormat
import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToInt

internal class UsageVisuals(
    private val view: TokenUsagePanelBinding,
    private val pickDay: (LocalDate) -> Unit,
) {
    private val ctx = view.root.context
    private val numbers = NumberFormat.getIntegerInstance(Locale.CHINA)
    private var selectedBin: Long? = null
    private var previousTrend: List<UsagePoint> = emptyList()
    private var previousPeriod: UsagePeriod? = null

    fun chart(points: List<UsagePoint>, period: UsagePeriod) {
        if (points == previousTrend && period == previousPeriod) return
        previousTrend = points
        previousPeriod = period
        view.bars.removeAllViews()
        val totals = points.map { pointTotal(it) }
        val max = totals.maxOrNull() ?: 0L
        var current = points.indexOfFirst { it.bin.start == selectedBin }
        if (current == -1) current = points.indexOfLast { it.calls > 0 }.coerceAtLeast(0)

        fun select(index: Int) {
            val point = points.getOrNull(index) ?: return
            selectedBin = point.bin.start
            for (i in 0 until view.bars.childCount) {
                val col = view.bars.getChildAt(i) as? LinearLayout ?: continue
                val active = i == index
                col.isSelected = active
                col.background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(ctx.getColor(if (active) R.color.surface_container_low else R.color.panel_surface))
                }
                (col.getChildAt(0) as? StackedBarGlyph)?.setHighlighted(active)
                (col.getChildAt(1) as? TextView)?.setTextColor(
                    ctx.getColor(if (active) R.color.brand_primary else R.color.text_secondary)
                )
            }
            view.pointDetail.text = describe(point)
            val singleDay = if (period == UsagePeriod.WEEK || period == UsagePeriod.ALL) {
                runCatching { LocalDate.parse(point.bin.title) }.getOrNull()
            } else null
            view.pointDrill.isVisible = singleDay != null && point.calls > 0
            if (singleDay != null) {
                view.pointDrill.setOnClickListener { pickDay(singleDay) }
            }
        }

        points.forEachIndexed { i, point ->
            val column = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(2), dp(4), dp(2), dp(4))
                isFocusable = true
                contentDescription = describe(point)
                addView(
                    StackedBarGlyph(ctx, point, pointTotal(point), max),
                    LinearLayout.LayoutParams(-1, dp(104)),
                )
                addView(
                    text(point.bin.label, 11f).apply { setPadding(0, dp(4), 0, 0) },
                    LinearLayout.LayoutParams(-1, -2),
                )
                setOnClickListener { select(i) }
            }
            view.bars.addView(column, weight())
        }
        select(current)
    }

    private fun pointTotal(point: UsagePoint): Long =
        point.total ?: ((point.input ?: 0L) + (point.output ?: 0L))

    private fun describe(point: UsagePoint): String {
        if (point.calls == 0L) return "${point.bin.title} · 无调用"
        val total = point.total
        val totalText = total?.let { "${numbers.format(it)} Token" } ?: "用量未上报"
        val cacheHint = if (point.cached != null && point.cached > 0 && point.input != null && point.input > 0) {
            val pct = (point.cached * 100.0 / point.input).roundToInt().coerceIn(0, 100)
            " · 缓存命中 $pct%"
        } else ""
        return "${point.bin.title} · ${point.calls} 次 · $totalText$cacheHint"
    }

    fun renderCalendarDialog(
        dialogView: TokenUsageCalendarDialogBinding,
        query: UsageQuery,
        days: List<UsagePoint>,
        onPick: (LocalDate) -> Unit,
    ) {
        dialogView.monthLabel.text = "${query.month.year} 年 ${query.month.monthValue} 月"
        val selectedDate = when (query.period) {
            UsagePeriod.DATE -> query.day
            UsagePeriod.TODAY -> query.today
            else -> null
        }
        dialogView.nextMonth.isEnabled = query.month.atEndOfMonth() < query.today
        dialogView.nextMonth.alpha = if (dialogView.nextMonth.isEnabled) 1f else .32f
        dialogView.calendarGrid.removeAllViews()

        val week = listOf("一", "二", "三", "四", "五", "六", "日")
        val rowParams = { LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT) }
        val headings = LinearLayout(ctx).apply { setPadding(0, 0, 0, dp(4)) }
        for (d in week) headings.addView(text(d, 12f), weight())
        dialogView.calendarGrid.addView(headings, rowParams())

        val offset = query.month.atDay(1).dayOfWeek.value - 1
        val rows = (offset + days.size + 6) / 7
        val cellHeight = dp(44)
        for (row in 0 until rows) {
            val line = LinearLayout(ctx)
            for (col in 0..6) {
                val index = row * 7 + col - offset
                if (index !in days.indices) {
                    line.addView(Space(ctx), LinearLayout.LayoutParams(0, cellHeight, 1f))
                    continue
                }
                val date = query.month.atDay(index + 1)
                val point = days[index]
                val selected = date == selectedDate
                val future = date > query.today
                val day = text(date.dayOfMonth.toString(), 14f)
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
                    addView(marker, LinearLayout.LayoutParams(dp(4), dp(4)).apply { topMargin = dp(2) })
                    setOnClickListener { onPick(date) }
                    isEnabled = !future
                    if (future) alpha = .38f
                }
                line.addView(cell, LinearLayout.LayoutParams(0, cellHeight, 1f))
            }
            dialogView.calendarGrid.addView(line, rowParams())
        }
    }

    fun clear() {
        previousTrend = emptyList()
        previousPeriod = null
        view.bars.removeAllViews()
        view.pointDetail.text = ""
        view.pointDrill.isVisible = false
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

private class StackedBarGlyph(
    context: Context,
    private val point: UsagePoint,
    private val total: Long,
    private val max: Long,
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
        color = context.getColor(R.color.brand_primary)
    }
    private val gridColor = context.getColor(R.color.outline_soft)
    private val primaryColor = context.getColor(R.color.brand_primary)
    private val cacheColor = context.getColor(R.color.usage_cache)
    private val neutralColor = context.getColor(R.color.outline_subtle)
    private val density = resources.displayMetrics.density
    private val rect = RectF()
    private var highlighted = false

    fun setHighlighted(active: Boolean) {
        if (highlighted != active) {
            highlighted = active
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bottom = height - 2 * density
        val topLabelSpace = 18 * density
        val plot = (bottom - topLabelSpace).coerceAtLeast(16 * density)

        paint.color = gridColor
        paint.strokeWidth = density
        canvas.drawLine(0f, bottom, width.toFloat(), bottom, paint)
        canvas.drawLine(0f, bottom - plot * 0.5f, width.toFloat(), bottom - plot * 0.5f, paint)

        val barWidth = minOf(width * 0.48f, 18 * density)
        val left = (width - barWidth) / 2f
        val right = left + barWidth
        val radius = 5 * density

        if (max <= 0L || total <= 0L) {
            if (point.calls > 0L) {
                paint.color = neutralColor
                rect.set(left, bottom - 4 * density, right, bottom)
                canvas.drawRoundRect(rect, 2 * density, 2 * density, paint)
            }
            return
        }

        val barHeight = (plot * (total.toDouble() / max)).toFloat().coerceAtLeast(5 * density)
        val top = bottom - barHeight
        val cached = (point.cached ?: 0L).coerceIn(0L, total)

        // Base rounded bar in pine green (new/billed portion)
        paint.color = primaryColor
        paint.alpha = if (highlighted) 255 else 210
        rect.set(left, top, right, bottom)
        canvas.drawRoundRect(rect, radius, radius, paint)

        // Top overlay segment for cached share when present
        if (cached > 0L) {
            val cacheHeight = (barHeight * (cached.toDouble() / total)).toFloat().coerceAtLeast(3 * density)
            paint.color = cacheColor
            paint.alpha = if (highlighted) 245 else 200
            rect.set(left, top, right, minOf(bottom, top + cacheHeight))
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
        paint.alpha = 255

        if (highlighted || total == max) {
            val tag = compactCount(total)
            canvas.drawText(tag, width / 2f, (top - 5 * density).coerceAtLeast(11 * density), labelPaint)
        }
    }

    private fun compactCount(n: Long): String = when {
        n >= 1_000_000L -> String.format(Locale.CHINA, "%.1fM", n / 1_000_000.0)
        n >= 10_000L -> String.format(Locale.CHINA, "%.1fk", n / 1_000.0)
        n >= 1_000L -> String.format(Locale.CHINA, "%.1fk", n / 1_000.0)
        else -> n.toString()
    }
}
