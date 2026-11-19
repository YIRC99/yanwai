package dev.jev.wechatmood.ui

import android.graphics.Typeface
import android.text.TextUtils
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
            container.addView(label("尚无应用记录", 14f, R.color.text_secondary))
            return
        }
        for (i in matches.indices.reversed()) {
            val match = matches[i]
            val start = match.groups[3]?.range?.first ?: continue
            val end = matches.getOrNull(i + 1)?.range?.first ?: journal.length
            val body = journal.substring(start, end).trim()
            val time = match.groupValues[1]
            val level = when (match.groupValues[2]) {
                "E" -> "错误"
                "W" -> "提醒"
                "D" -> "调试"
                else -> "信息"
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
            row.addView(label("$time  ·  $level", 14f, R.color.text_primary).apply {
                setTypeface(typeface, Typeface.BOLD)
            })
            val content = label(body, 13f, R.color.text_secondary)
            val key = match.value
            fun expand(open: Boolean) {
                content.maxLines = if (open) Int.MAX_VALUE else 1
                content.ellipsize = if (open) null else TextUtils.TruncateAt.END
                androidx.core.view.ViewCompat.setStateDescription(row, if (open) "已展开" else "已收起")
            }
            expand(key == expanded)
            row.addView(content)
            row.setOnClickListener {
                val open = content.maxLines == 1
                expanded = if (open) key else null
                expand(open)
            }
            container.addView(row)
            container.addView(View(container.context).apply {
                setBackgroundColor(context.getColor(R.color.outline_subtle))
            }, LinearLayout.LayoutParams(-1, dp(1)))
        }
    }

    private fun label(value: String, size: Float, color: Int) = TextView(container.context).apply {
        text = value
        textSize = size
        setTextColor(context.getColor(color))
    }

    private fun dp(value: Int) = (value * container.resources.displayMetrics.density).toInt()
}
