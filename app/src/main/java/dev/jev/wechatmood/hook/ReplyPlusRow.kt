package dev.jev.wechatmood.hook

import android.app.Activity
import android.graphics.Rect
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import dev.jev.wechatmood.core.MoodLog

/** The native footer and plus panel are anchors only. The two controls belong to the chat window. */
internal class ReplyPlusRow(
    private val activity: Activity,
    private val createAnalysisControl: () -> View,
    private val editor: () -> View?,
    private val open: () -> Boolean,
) {
    private var footer: View? = null
    private var panel: View? = null
    private var observer: ViewTreeObserver? = null
    private var row: View? = null
    private val visible = Rect()
    private val position = IntArray(2)
    private var refreshing = false
    private var lastRefreshAt = 0L
    private var pendingRefresh: Runnable? = null
    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener { requestRefresh() }
    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) = clear()
    }

    fun update(currentFooter: View?) {
        if (footer !== currentFooter) {
            clear()
            if (currentFooter == null || !currentFooter.isAttachedToWindow) return
            footer = currentFooter
            observer = currentFooter.viewTreeObserver.also { it.addOnGlobalLayoutListener(layoutListener) }
            currentFooter.addOnAttachStateChangeListener(attachListener)
        }
        requestRefresh()
    }

    private fun requestRefresh() {
        val anchor = footer ?: return
        if (refreshing || pendingRefresh != null) return
        // Coalesce discovery while closed. A mounted row follows layout and closes immediately.
        val wait = 120 - (SystemClock.uptimeMillis() - lastRefreshAt)
        if (row != null || wait <= 0) {
            refresh()
        } else {
            val task = Runnable { pendingRefresh = null; refresh() }
            pendingRefresh = task
            anchor.postDelayed(task, wait)
        }
    }

    private fun refresh() {
        refreshing = true
        lastRefreshAt = SystemClock.uptimeMillis()
        try {
            syncRow()
        } catch (error: Exception) {
            removeRow()
            MoodLog.w("REPLY_PLUS_ROW_FAILED " + error.javaClass.simpleName)
        } finally {
            refreshing = false
        }
    }

    private fun expanded(view: View) =
        view.isAttachedToWindow && view.isShown && view.getLocalVisibleRect(visible) && visible.height() > 0

    private fun findPanel(root: View): View? {
        if (!root.isShown) return null
        if (root.javaClass.name == "com.tencent.mm.pluginsdk.ui.chat.AppPanel") return root.takeIf(::expanded)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) findPanel(root.getChildAt(i))?.let { return it }
        }
        return null
    }

    private fun syncRow() {
        val host = activity.window.decorView as? FrameLayout
        val anchor = footer
        if (host == null || anchor == null || anchor.rootView !== host || !anchor.isShown) {
            removeRow()
            return
        }
        val found = panel?.takeIf(::expanded) ?: findPanel(anchor)
        if (found == null || !anchor.getLocalVisibleRect(visible)) {
            removeRow()
            return
        }
        anchor.getLocationInWindow(position)
        val rightEdge = position[0] + visible.right
        val footerTop = position[1] + visible.top
        found.getLocationInWindow(position)
        val top = inputBarTop(anchor, footerTop, position[1])
        val theme = ReplyTheme(activity)
        host.getLocationInWindow(position)
        val right = (position[0] + host.width - host.paddingRight - rightEdge).coerceAtLeast(0) + theme.dp(10)
        val bottom = position[1] + host.height - host.paddingBottom - top + theme.dp(4)
        if (top - position[1] - host.paddingTop < theme.dp(52)) {
            removeRow()
            return
        }

        val current = row
        if (panel === found && current?.parent === host) {
            val params = current.layoutParams as FrameLayout.LayoutParams
            if (params.rightMargin != right || params.bottomMargin != bottom) {
                params.rightMargin = right
                params.bottomMargin = bottom
                current.layoutParams = params
            }
            return
        }

        removeRow()
        val entry = createRow(theme, found)
        val params = FrameLayout.LayoutParams(-2, theme.dp(48), Gravity.BOTTOM or Gravity.RIGHT).apply {
            rightMargin = right
            bottomMargin = bottom
        }
        row = entry
        panel = found
        host.addView(entry, params)
        MoodLog.i("REPLY_PLUS_ROW_ATTACHED")
    }

    private fun inputBarTop(anchor: View, footerTop: Int, panelTop: Int): Int {
        // Some footer containers extend above the composer. Follow the editor's enclosing
        // bar up to the point where its parent also contains the expanded panel.
        var item = editor()
        var top = footerTop
        while (item != null && item !== anchor) {
            item.getLocationInWindow(position)
            if (position[1] + item.height > panelTop) break
            top = position[1].coerceAtLeast(footerTop)
            item = item.parent as? View
        }
        return top
    }

    private fun createRow(theme: ReplyTheme, owner: View): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = theme.shape(theme.surface, 16, theme.border)
            elevation = theme.dp(8).toFloat()
            setPadding(theme.dp(8), 0, theme.dp(2), 0)
        }
        row.addView(createAnalysisControl(), LinearLayout.LayoutParams(-2, -1))
        val reply = theme.action("帮忙回复", quiet = true) {
            if (panel === owner && expanded(owner)) {
                runCatching(open).onFailure { MoodLog.w("REPLY_PLUS_OPEN_FAILED " + it.javaClass.simpleName) }
            }
        }.apply {
            setCompoundDrawablesRelative(HostChatMark(theme.accent, theme.surface, theme.dp(20)), null, null, null)
            compoundDrawablePadding = theme.dp(6)
            contentDescription = "帮忙回复，可拟回复或找话题"
        }
        row.addView(reply, LinearLayout.LayoutParams(-2, -1))
        return row
    }

    private fun removeRow() {
        row?.let { (it.parent as? FrameLayout)?.removeView(it) }
        row = null
        panel = null
    }

    fun clear() {
        pendingRefresh?.let { footer?.removeCallbacks(it) }
        pendingRefresh = null
        observer?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(layoutListener)
        observer = null
        footer?.removeOnAttachStateChangeListener(attachListener)
        footer = null
        removeRow()
    }
}
