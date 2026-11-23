package dev.jev.wechatmood.hook

import android.app.Activity
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView

/** Attach above the visible footer, including WeChat's embedded chat outside android.R.id.content. */
internal class ReplyPreviewChip(private val activity: Activity) {
    private val theme = ReplyTheme(activity)
    private var label: TextView? = null
    fun show(footer: View?, caption: String, open: () -> Unit, dismiss: () -> Unit) {
        val root = activity.window.decorView as? FrameLayout ?: return
        if (footer == null || !footer.isShown || root.width == 0) { clear(); return }
        val r = IntArray(2); val f = IntArray(2)
        root.getLocationOnScreen(r); footer.getLocationOnScreen(f)
        val bottom = root.height - (f[1] - r[1]) + theme.dp(6)
        if (bottom !in 0 until root.height) { clear(); return }
        val view = label ?: theme.label("", 14f).apply {
            maxLines = 3; ellipsize = TextUtils.TruncateAt.END
            background = theme.shape(theme.replySurface, 14, theme.border)
            elevation = theme.dp(3).toFloat(); minHeight = theme.dp(44); gravity = Gravity.CENTER_VERTICAL
            setPadding(theme.dp(12), theme.dp(6), theme.dp(12), theme.dp(6))
            root.addView(this, FrameLayout.LayoutParams(-2, -2, Gravity.RIGHT or Gravity.BOTTOM))
            label = this
        }
        view.setOnClickListener { open() }
        view.setOnLongClickListener { dismiss(); clear(); true }
        view.maxWidth = (root.width * .62f).toInt()
        if (view.text != caption) {
            view.text = caption
            view.contentDescription = "回复预览，$caption"
        }
        val params = view.layoutParams as FrameLayout.LayoutParams
        if (params.bottomMargin != bottom || params.rightMargin == 0) {
            params.bottomMargin = bottom; params.rightMargin = theme.dp(10); view.layoutParams = params
        }
    }
    fun clear() {
        label?.let { (it.parent as? FrameLayout)?.removeView(it) }
        label = null
    }
}
