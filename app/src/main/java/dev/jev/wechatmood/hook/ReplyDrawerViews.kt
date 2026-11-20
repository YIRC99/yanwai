package dev.jev.wechatmood.hook

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/** Draw the drawer controls with host-safe primitives, including in WeChat's night theme. */
internal class ReplyDrawerViews(private val context: Context, private val theme: ReplyTheme) {
    private fun dp(value: Int) = theme.dp(value)
    private fun ripple(fill: Int, radius: Int, stroke: Int? = null) = RippleDrawable(
        ColorStateList.valueOf((theme.accent and 0x00ffffff) or 0x22000000),
        theme.shape(fill, radius, stroke), theme.shape(theme.ink, radius)
    )

    fun secondary(button: TextView) {
        button.background = ripple(theme.surface, 10, theme.border)
        button.setPadding(dp(6), dp(6), dp(6), dp(6))
    }

    inner class Selector(label: String) : LinearLayout(context) {
        val value = theme.label("", 15f, theme.muted).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        init {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(4), dp(4), dp(6), dp(4))
            isFocusable = true
            background = ripple(android.graphics.Color.TRANSPARENT, 6)
            addView(theme.label(label, 15f, bold = true))
            addView(value, LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
            addView(object : View(context) {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = theme.muted
                    style = Paint.Style.STROKE
                    strokeWidth = dp(2).coerceAtLeast(1).toFloat()
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }
                val chevron = Path()
                override fun onDraw(canvas: Canvas) {
                    chevron.rewind()
                    chevron.moveTo(width * .16f, height * .36f)
                    chevron.lineTo(width * .5f, height * .68f)
                    chevron.lineTo(width * .84f, height * .36f)
                    canvas.drawPath(chevron, paint)
                }
            }, LayoutParams(dp(14), dp(14)).apply { marginStart = dp(9) })
        }
    }

    inner class Modes : LinearLayout(context) {
        val reply = tab("回复")
        val topic = tab("找话题")
        init {
            background = theme.shape(theme.border, 10)
            setPadding(dp(2), dp(2), dp(2), dp(2))
            listOf(reply, topic).forEach { addView(it, LayoutParams(0, -2, 1f)) }
        }
        private fun tab(text: String) = theme.label(text, 15f).apply {
            gravity = Gravity.CENTER
            minHeight = dp(44)
            isFocusable = true
        }
        fun update(topics: Boolean, enabled: Boolean) {
            listOf(reply to !topics, topic to topics).forEach { (tab, active) ->
                tab.isEnabled = enabled
                if (tab.background == null || tab.isSelected != active) {
                    tab.isSelected = active
                    tab.setTypeface(Typeface.DEFAULT, if (active) Typeface.BOLD else Typeface.NORMAL)
                    tab.setTextColor(if (active) theme.onAccent else theme.ink)
                    tab.background = ripple(if (active) theme.accent else android.graphics.Color.TRANSPARENT, 8)
                }
            }
        }
    }

    fun candidate(bubbles: List<String>, index: Int, count: Int, selected: Boolean, activeBubble: Int, choose: (Int) -> Unit) =
        LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(58)
            setPadding(dp(14), dp(12), dp(12), dp(12))
            isSelected = selected
            isFocusable = true
            background = ripple(if (selected) theme.soft else theme.surface, 8)
            contentDescription = "候选 ${index + 1}，共 $count 组${if (selected) "，已选" else ""}，" + bubbles.joinToString("。")
            val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            if (bubbles.size == 1) {
                column.addView(theme.label(bubbles.first(), 16f))
            } else if (!selected) {
                column.addView(theme.label("分 ${bubbles.size} 条", 12f, theme.muted))
                column.addView(theme.label(bubbles.joinToString("　"), 16f).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
            } else {
                val guide = when {
                    activeBubble < 0 -> " · 点选要继续填入的那条"
                    activeBubble == 0 -> " · 发完可再打开续填"
                    activeBubble == bubbles.size -> " · 已发完"
                    else -> " · 接着填第 ${activeBubble + 1} 条"
                }
                column.addView(theme.label("分 ${bubbles.size} 条$guide", 12f, theme.muted))
                bubbles.forEachIndexed { position, text ->
                    val active = position == activeBubble
                    val bubble = theme.label(text, 16f).apply {
                        minHeight = dp(44)
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(12), dp(5), dp(12), dp(5))
                        background = ripple(theme.replySurface, 10, if (active) theme.accent else theme.border)
                        contentDescription = "第 ${position + 1} 条，$text${if (active) "，当前选中" else ""}"
                        isFocusable = true
                        setOnClickListener { choose(position) }
                    }
                    column.addView(bubble, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })
                }
            }
            addView(column, LinearLayout.LayoutParams(0, -2, 1f))
            addView(object : View(context) {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                val check = Path()
                override fun onDraw(canvas: Canvas) {
                    val radius = minOf(width, height) * .44f
                    paint.color = if (selected) theme.accent else theme.muted
                    paint.style = if (selected) Paint.Style.FILL else Paint.Style.STROKE
                    paint.strokeWidth = dp(1).coerceAtLeast(1).toFloat()
                    canvas.drawCircle(width * .5f, height * .5f, radius, paint)
                    if (selected) {
                        paint.style = Paint.Style.STROKE
                        paint.color = theme.onAccent
                        paint.strokeWidth = dp(2).coerceAtLeast(1).toFloat()
                        paint.strokeCap = Paint.Cap.ROUND
                        paint.strokeJoin = Paint.Join.ROUND
                        check.rewind()
                        check.moveTo(width * .27f, height * .50f)
                        check.lineTo(width * .43f, height * .66f)
                        check.lineTo(width * .74f, height * .34f)
                        canvas.drawPath(check, paint)
                    }
                }
            }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(12) })
            if (!selected) setOnClickListener { choose(0) }
        }
}
