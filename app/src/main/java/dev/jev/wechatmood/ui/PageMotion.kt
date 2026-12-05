package dev.jev.wechatmood.ui

import android.animation.ValueAnimator
import android.view.View
import androidx.interpolator.view.animation.FastOutSlowInInterpolator

/** Animate the visible content after navigation, leaving focus and layout on the new page. */
internal fun View.animatePageEntry(forward: Boolean) {
    animate().cancel()
    if (!ValueAnimator.areAnimatorsEnabled()) {
        alpha = 1f
        translationX = 0f
        return
    }
    val fromEnd = forward != (layoutDirection == View.LAYOUT_DIRECTION_RTL)
    translationX = (if (fromEnd) 24f else -24f) * resources.displayMetrics.density
    alpha = 0.2f
    animate().translationX(0f).alpha(1f).setDuration(220)
        .setInterpolator(FastOutSlowInInterpolator()).start()
}
