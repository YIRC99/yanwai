package dev.jev.wechatmood.hook

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.ImageSpan
import android.text.style.LeadingMarginSpan
import android.text.style.LineBackgroundSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import dev.jev.wechatmood.BuildConfig
import dev.jev.wechatmood.core.CardDisplaySettings
import dev.jev.wechatmood.core.EmotionIndicator
import dev.jev.wechatmood.core.Mood

/** Only projected analysis labels receive layout styling. Transcribed evidence remains plain text. */
internal class AnalysisCardText(private val theme: ReplyTheme, private val popup: Boolean = false) {
    private val brand = "言外   v${BuildConfig.VERSION_NAME}"
    private val mark = HostChatMark(theme.ink, theme.card, theme.dp(24))

    private fun SpannableStringBuilder.style(span: Any, start: Int, end: Int = length) {
        if (start < end) setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun SpannableStringBuilder.header() {
        val start = length
        append("  ")
        style(ImageSpan(mark, ImageSpan.ALIGN_BASELINE), start, start + 1)
        append(brand)
        style(StyleSpan(Typeface.BOLD), start)
    }

    fun status(body: String): CharSequence = SpannableStringBuilder().apply {
        if (!popup) { header(); append("\n") }
        append(body)
    }

    fun format(mood: Mood, availableWidth: Int, paint: Paint, display: CardDisplaySettings): CharSequence {
        val emotions = EmotionIndicator.from(mood.emotions)
        val text = SpannableStringBuilder()
        val lines = AnalysisCardContent.lines(mood, display)
        if (lines.isNotEmpty() && !popup) text.header()
        for (line in lines) {
            if (line.header) continue
            if (text.isNotEmpty()) text.append("\n")
            val start = text.length
            val label = line.label
            when {
                line.emotion && emotions.isNotEmpty() -> emotions.forEachIndexed { index, emotion ->
                    if (index > 0) text.append("  ")
                    val chip = text.length
                    text.append("${emotion.label} ${emotion.percent}")
                    val span = EmotionRingSpan(emotion, theme.density, theme.border)
                    if (span.getSize(paint, text, chip, text.length, null) <= availableWidth) text.style(span, chip)
                }
                label == "意图解析：" || label == "可能在意：" || label == "情绪倾向：" -> {
                    val intent = label == "意图解析："
                    text.append(when (label) { "意图解析：" -> "◎  "; "可能在意：" -> "♡  "; else -> "∿  " })
                    text.append(label.removeSuffix("："))
                    text.style(StyleSpan(Typeface.BOLD), start)
                    text.style(ForegroundColorSpan(if (intent) theme.accent else theme.palette.warmInk), start)
                    val end = text.length
                    val content = line.text.removePrefix(label).trimStart()
                    if (content.isNotEmpty()) text.append("\n").append(content)
                    if (popup) {
                        text.style(HeadingBand(if (intent) theme.soft else theme.replySurface, theme.dp(5).toFloat()), start, end)
                        text.style(LeadingMarginSpan.Standard(theme.dp(8)), start, end)
                    }
                }
                else -> {
                    text.append(line.text)
                    if (line.readingDecoration) {
                        text.style(ForegroundColorSpan(theme.muted), start)
                        text.style(RelativeSizeSpan(0.86f), start)
                    } else if (label != null) {
                        text.style(StyleSpan(Typeface.BOLD), start, start + label.length)
                        text.style(ForegroundColorSpan(theme.accent), start, start + label.length)
                    }
                }
            }
        }
        return text
    }

    private class HeadingBand(private val fill: Int, private val radius: Float) : LineBackgroundSpan {
        private val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
        override fun drawBackground(canvas: Canvas, paint: Paint, left: Int, right: Int, top: Int,
            baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int, lineNumber: Int) {
            canvas.drawRoundRect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), radius, radius, brush)
        }
    }
}
