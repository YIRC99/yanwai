package dev.jev.wechatmood.hook

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable

/** A resource-independent mark for views inflated inside WeChat. */
internal class HostChatMark(private val ink: Int, private val paper: Int, size: Int) : Drawable() {
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.35f
        strokeJoin = Paint.Join.ROUND
    }
    private val back = Path().apply {
        moveTo(11f, 3f)
        cubicTo(0f, 3f, -1f, 14f, 6f, 17f)
        lineTo(5f, 20f)
        lineTo(10f, 17.5f)
        cubicTo(24f, 18f, 23f, 3f, 11f, 3f)
        close()
    }
    private val front = Path().apply {
        moveTo(21f, 9f)
        cubicTo(9f, 9f, 9f, 24f, 21f, 24f)
        lineTo(26f, 26f)
        lineTo(25f, 23f)
        cubicTo(34f, 19f, 31f, 9f, 21f, 9f)
        close()
    }
    init { setBounds(0, 0, size, size) }

    override fun draw(canvas: Canvas) {
        val checkpoint = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(bounds.width() / 32f, bounds.height() / 32f)
        fun bubble(path: Path) {
            pen.style = Paint.Style.FILL
            pen.color = paper
            canvas.drawPath(path, pen)
            pen.style = Paint.Style.STROKE
            pen.color = ink
            canvas.drawPath(path, pen)
        }
        bubble(back)
        pen.style = Paint.Style.FILL
        canvas.drawCircle(8f, 9.5f, 1f, pen)
        canvas.drawCircle(11.5f, 9.5f, 1f, pen)
        bubble(front)
        pen.style = Paint.Style.FILL
        for (x in listOf(17.5f, 21f, 24.5f)) canvas.drawCircle(x, 16.5f, 0.85f, pen)
        canvas.restoreToCount(checkpoint)
    }

    override fun setAlpha(alpha: Int) { pen.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { pen.colorFilter = colorFilter }
    @Deprecated("Deprecated in Android")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
