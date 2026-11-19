package dev.jev.wechatmood.hook

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.style.ReplacementSpan
import dev.jev.wechatmood.core.EmotionIndicator
import kotlin.math.ceil
import kotlin.math.max

/** One atomic inline chip, so Android can wrap between emotions, never inside a ring. */
class EmotionRingSpan(private val emotion: EmotionIndicator, private val density: Float, private val track: Int) : ReplacementSpan() {
    private fun labelPaint(paint: Paint) = Paint(paint).apply { textSize *= 0.88f; isFakeBoldText = true }
    private fun numberPaint(paint: Paint) = Paint(paint).apply { textSize *= 0.75f }
    private fun diameter(paint: Paint): Float {
        val label = labelPaint(paint)
        val number = numberPaint(paint)
        val contentWidth = max(label.measureText(emotion.label), number.measureText(emotion.percent))
        return max(44f * density, max(contentWidth, label.fontSpacing + number.fontSpacing) + 12f * density)
    }
    private fun height(paint: Paint) = diameter(paint) + 8f * density

    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        val height = height(paint)
        val center = (paint.fontMetrics.ascent + paint.fontMetrics.descent) / 2f
        fm?.apply {
            ascent = kotlin.math.floor(center - height / 2f).toInt()
            descent = ceil(center + height / 2f).toInt()
            top = ascent; bottom = descent; leading = 0
        }
        return ceil(diameter(paint)).toInt()
    }

    override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float,
        top: Int, y: Int, bottom: Int, paint: Paint) {
        val diameter = diameter(paint)
        val centerY = y + (paint.fontMetrics.ascent + paint.fontMetrics.descent) / 2f
        val centerX = x + diameter / 2f
        val stroke = 3f * density
        val rect = RectF(x + stroke / 2, centerY - diameter / 2 + stroke / 2,
            x + diameter - stroke / 2, centerY + diameter / 2 - stroke / 2)
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = stroke; color = track; strokeCap = Paint.Cap.ROUND
        }
        canvas.drawOval(rect, ring)
        ring.color = emotion.color
        // No animation: this is a model probability, not elapsed analysis progress.
        if (emotion.probability > 0) canvas.drawArc(rect, -90f, (emotion.probability * 360).toFloat(), false, ring)
        val label = labelPaint(paint)
        val number = numberPaint(paint)
        val blockTop = centerY - (label.fontSpacing + number.fontSpacing) / 2
        canvas.drawText(emotion.label, centerX - label.measureText(emotion.label) / 2,
            blockTop - label.ascent(), label)
        canvas.drawText(emotion.percent, centerX - number.measureText(emotion.percent) / 2,
            blockTop + label.fontSpacing - number.ascent(), number)
    }
}
