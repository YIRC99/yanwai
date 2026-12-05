package dev.jev.wechatmood.ui

import android.content.res.ColorStateList
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import dev.jev.wechatmood.R

/** A preview of the actual application journal. Export and copy still use the full diagnostic report. */
class RecentLogsUi(private val container: LinearLayout) {
    private val header = Regex("""^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2})\.\d{3} \[([IWED])\] (.*)$""", RegexOption.MULTILINE)
    private var rendered = ""
    private var expanded: String? = null

    fun show(journal: String) {
        if (rendered == journal && container.childCount > 0) return
        rendered = journal
        val matches = header.findAll(journal).toList().takeLast(6)
        container.removeAllViews()
        if (matches.isEmpty()) {
            container.addView(label("尚无应用记录", 14f, R.color.text_secondary).apply {
                setPadding(0, dp(14), 0, dp(14))
            })
            return
        }
        val ordered = matches.indices.reversed().toList()
        ordered.forEachIndexed { idx, i ->
            val match = matches[i]
            val start = match.groups[3]?.range?.first ?: return@forEachIndexed
            val end = matches.getOrNull(i + 1)?.range?.first ?: journal.length
            val body = journal.substring(start, end).trim()
            val time = match.groupValues[1]
            val (level, fgColor, bgColor) = when (match.groupValues[2]) {
                "E" -> Triple("错误", R.color.status_error, R.color.status_error_bg)
                "W" -> Triple("提醒", R.color.status_warning, R.color.status_warning_bg)
                "D" -> Triple("调试", R.color.status_info, R.color.status_info_bg)
                else -> Triple("信息", R.color.status_neutral, R.color.status_neutral_bg)
            }
            if (idx > 0) {
                container.addView(View(container.context).apply {
                    setBackgroundColor(context.getColor(R.color.outline_soft))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)))
            }
            val row = LinearLayout(container.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(12), 0, dp(12))
                minimumHeight = dp(56)
                isFocusable = true
                val style = android.util.TypedValue()
                context.theme.resolveAttribute(android.R.attr.selectableItemBackground, style, true)
                setBackgroundResource(style.resourceId)
            }
            val top = LinearLayout(container.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val badge = label(level, 11f, fgColor).apply {
                setBackgroundResource(R.drawable.badge_pill)
                backgroundTintList = ColorStateList.valueOf(context.getColor(bgColor))
                setPadding(dp(8), dp(2), dp(8), dp(2))
            }
            val timeView = label(time, 12f, R.color.text_secondary).apply {
                fontFeatureSettings = "tnum"
            }
            top.addView(badge)
            top.addView(timeView, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            row.addView(top)

            val content = label(body, 13f, R.color.text_primary).apply {
                setLineSpacing(dp(2).toFloat(), 1f)
            }
            val key = match.value
            fun expand(open: Boolean) {
                content.maxLines = if (open) Int.MAX_VALUE else 2
                content.ellipsize = if (open) null else TextUtils.TruncateAt.END
                androidx.core.view.ViewCompat.setStateDescription(row, if (open) "已展开" else "已收起")
            }
            expand(key == expanded)
            row.addView(content, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
            row.setOnClickListener {
                val open = content.maxLines != Int.MAX_VALUE
                expanded = if (open) key else null
                expand(open)
            }
            container.addView(row)
        }
    }

    private fun label(value: String, size: Float, color: Int) = TextView(container.context).apply {
        text = value
        textSize = size
        setTextColor(context.getColor(color))
    }

    private fun dp(value: Int) = (value * container.resources.displayMetrics.density).toInt()
}
