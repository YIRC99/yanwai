package dev.jev.wechatmood.hook

import android.animation.ValueAnimator
import android.app.Activity
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/** Chat-local overlay geometry and bubble styling follow PR #14's SentryCard. */
internal class ReplyPreviewBubbles(private val activity: Activity) {
    private val theme = ReplyTheme(activity)
    private var footer: View? = null
    private var list: View? = null
    private var talker: String? = null
    private var messageId = 0L
    private var container: LinearLayout? = null
    private var rendered: List<String>? = null
    private var select: (Int) -> Unit = {}
    private var dismiss: () -> Unit = {}
    private var dots: ValueAnimator? = null
    private var observer: ViewTreeObserver? = null
    private val onScroll = ViewTreeObserver.OnScrollChangedListener { position() }
    private val onLayout = ViewTreeObserver.OnGlobalLayoutListener { position() }

    fun show(currentFooter: View?, currentTalker: String, id: Long, rows: List<String>, onSelect: (Int) -> Unit, onDismiss: () -> Unit) {
        if (currentFooter?.isShown != true) { clear(); return }
        if (talker != currentTalker || footer !== currentFooter) clear()
        talker = currentTalker
        messageId = id
        footer = currentFooter
        select = onSelect
        dismiss = onDismiss
        if (list?.isShown != true || list?.isAttachedToWindow != true) list = MessageSniffer.replyPreviewList(currentTalker)
        // The adapter's parent may be clipped or covered by a sibling (e.g. the plus panel).
        val host = activity.window.decorView as? FrameLayout ?: return
        var card = container
        if (card == null || card.parent !== host) {
            unmount()
            card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.RIGHT; visibility = View.GONE
                elevation = theme.dp(8).toFloat(); outlineProvider = null
            }
            host.addView(card, FrameLayout.LayoutParams(-2, -2, Gravity.RIGHT or Gravity.BOTTOM))
            container = card
            observer = host.viewTreeObserver.also {
                it.addOnScrollChangedListener(onScroll)
                it.addOnGlobalLayoutListener(onLayout)
            }
        }
        if (rendered != rows) {
            dots?.cancel(); dots = null
            card.removeAllViews()
            if (rows.isEmpty()) card.addView(loading()) else rows.forEachIndexed { index, text ->
                val bubble = TextView(activity).apply {
                    this.text = text; textSize = 14f; setTextColor(0xFF5C3A00.toInt())
                    maxLines = 4; ellipsize = TextUtils.TruncateAt.END
                    maxWidth = (host.width * .62f).toInt()
                    setPadding(theme.dp(12), theme.dp(9), theme.dp(12), theme.dp(9))
                    background = bubbleBackground()
                    setOnClickListener { select(index) }
                    setOnLongClickListener { dismiss(); clear(); true }
                }
                card.addView(bubble, LinearLayout.LayoutParams(-2, -2).apply {
                    if (index > 0) topMargin = theme.dp(6)
                })
            }
            rendered = rows.toList()
        }
        position()
    }

    private fun bubbleBackground() = theme.shape(0xE6FFF7E6.toInt(), 14, 0xB3FFD591.toInt())

    private fun loading() = LinearLayout(activity).apply {
        gravity = Gravity.CENTER; background = bubbleBackground()
        setPadding(theme.dp(14), theme.dp(11), theme.dp(14), theme.dp(11))
        contentDescription = "正在准备回复"
        setOnClickListener { select(-1) }
        setOnLongClickListener { dismiss(); clear(); true }
        repeat(3) { index ->
            addView(View(activity).apply { background = theme.shape(0xFFB08A3E.toInt(), 3) },
                LinearLayout.LayoutParams(theme.dp(6), theme.dp(6)).apply { if (index > 0) leftMargin = theme.dp(5) })
        }
        dots = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 900; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
            addUpdateListener {
                for (i in 0..2) {
                    val phase = (it.animatedFraction - i * .17f + 1f) % 1f
                    getChildAt(i).alpha = .3f + .7f * (1f - abs(phase * 2 - 1))
                }
            }
        }
    }

    private fun position() {
        val card = container ?: return
        val parent = card.parent as? FrameLayout ?: return
        val anchor = footer ?: return
        val messages = list
        val p = IntArray(2); val f = IntArray(2); val l = IntArray(2)
        parent.getLocationInWindow(p); anchor.getLocationInWindow(f); messages?.getLocationInWindow(l)
        val edge = if (messages == null) f[1] else {
            val bounds = android.graphics.Rect()
            val listBottom = l[1] + if (messages.getLocalVisibleRect(bounds)) bounds.bottom else messages.height
            if (f[1] > l[1]) minOf(f[1], listBottom) else listBottom
        }
        val bottom = p[1] + parent.height - edge + theme.dp(50)
        val visible = anchor.isShown && bottom in 0 until parent.height &&
            (messages == null || (messages.isShown && (!messages.canScrollVertically(1) ||
                talker?.let { MessageSniffer.replyRowVisible(it, messageId) } == true)))
        if (visible != (card.visibility == View.VISIBLE)) {
            card.animate().cancel()
            card.visibility = if (visible) View.VISIBLE else View.GONE
            if (visible && ValueAnimator.areAnimatorsEnabled()) {
                card.alpha = 0f; card.translationY = theme.dp(10).toFloat()
                card.animate().alpha(1f).translationY(0f).setDuration(220L).start()
            } else { card.alpha = 1f; card.translationY = 0f }
        }
        dots?.let {
            if (!visible) it.cancel() else if (!it.isStarted && ValueAnimator.areAnimatorsEnabled()) it.start()
        }
        if (!visible) return
        val rightEdge = if (messages == null) f[0] + anchor.width else l[0] + messages.width
        val right = (p[0] + parent.width - rightEdge).coerceAtLeast(0) + theme.dp(10)
        val params = card.layoutParams as FrameLayout.LayoutParams
        if (params.rightMargin != right || params.bottomMargin != bottom) {
            params.rightMargin = right; params.bottomMargin = bottom; card.layoutParams = params
        }
        val width = ((messages?.width ?: parent.width) * .62f).toInt()
        for (i in 0 until card.childCount) {
            val row = card.getChildAt(i) as? TextView ?: continue
            if (row.maxWidth != width) row.maxWidth = width
        }
    }

    private fun unmount() {
        observer?.takeIf { it.isAlive }?.let { it.removeOnScrollChangedListener(onScroll); it.removeOnGlobalLayoutListener(onLayout) }
        observer = null; dots?.cancel(); dots = null
        container?.let { it.animate().cancel(); (it.parent as? FrameLayout)?.removeView(it) }
        container = null; rendered = null
    }
    fun clear() {
        unmount()
        footer = null; list = null; talker = null; select = {}; dismiss = {}
    }
}
