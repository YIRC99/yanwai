package dev.jev.wechatmood.hook

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import android.widget.TextView

/** A small child of the activity decor. The rest of the chat keeps its focus and touch handling. */
internal class BottomAnalysisNotice private constructor(
    private val host: FrameLayout,
    private val footer: View,
    private val label: TextView,
    private val onDismiss: () -> Unit,
) : View.OnAttachStateChangeListener, ViewTreeObserver.OnGlobalLayoutListener {
    private val timeout = Runnable { dismiss() }
    private val gap = ReplyTheme(host.context).dp(8)
    private val frame = Rect()
    private val position = IntArray(2)
    private var dismissed = false

    override fun onGlobalLayout() {
        if (!footer.isShown || !footer.isAttachedToWindow) { dismiss(); return }
        host.getWindowVisibleDisplayFrame(frame)
        host.getLocationOnScreen(position)
        val hostBottom = position[1] + host.height - host.paddingBottom
        footer.getLocationOnScreen(position)
        val bottom = minOf(frame.bottom, position[1])
        val margin = (hostBottom - bottom + gap).coerceAtLeast(gap)
        val params = label.layoutParams as FrameLayout.LayoutParams
        if (params.bottomMargin != margin) {
            params.bottomMargin = margin
            label.layoutParams = params
        }
    }

    override fun onViewAttachedToWindow(v: View) = Unit
    override fun onViewDetachedFromWindow(v: View) = dismiss()

    fun dismiss() {
        if (dismissed) return
        dismissed = true
        host.removeCallbacks(timeout)
        footer.removeOnAttachStateChangeListener(this)
        if (host.viewTreeObserver.isAlive) host.viewTreeObserver.removeOnGlobalLayoutListener(this)
        host.removeView(label)
        onDismiss()
    }

    companion object {
        fun show(activity: Activity, footer: View, text: String, action: (() -> Unit)?,
                 onDismiss: () -> Unit): BottomAnalysisNotice? {
            val host = activity.window.decorView as? FrameLayout ?: return null
            if (!footer.isAttachedToWindow || !footer.isShown || footer.rootView !== host || host.width <= 0) return null
            val theme = ReplyTheme(activity)
            val charcoal = Color.rgb(43, 48, 49)
            val label = TextView(activity).apply {
                this.text = text
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = theme.shape(charcoal, 18)
                elevation = theme.dp(4).toFloat()
                maxWidth = (host.width - theme.dp(32)).coerceAtLeast(1)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                minHeight = theme.dp(if (action == null) 40 else 48)
                setPadding(theme.dp(14), theme.dp(6), theme.dp(14), theme.dp(6))
                setCompoundDrawablesRelative(HostChatMark(Color.WHITE, charcoal, theme.dp(20)), null, null, null)
                compoundDrawablePadding = theme.dp(8)
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                if (action != null) setOnClickListener { action() }
            }
            val notice = BottomAnalysisNotice(host, footer, label, onDismiss)
            val params = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            host.addView(label, params)
            notice.onGlobalLayout()
            host.viewTreeObserver.addOnGlobalLayoutListener(notice)
            footer.addOnAttachStateChangeListener(notice)
            val duration = if (action == null) 2200 else 3500
            val timeout = if (Build.VERSION.SDK_INT >= 29) {
                val manager = activity.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
                val flags = AccessibilityManager.FLAG_CONTENT_TEXT or
                    (if (action == null) 0 else AccessibilityManager.FLAG_CONTENT_CONTROLS)
                manager.getRecommendedTimeoutMillis(duration, flags)
            } else duration
            host.postDelayed(notice.timeout, timeout.toLong())
            return notice
        }
    }
}
