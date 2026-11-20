package dev.jev.wechatmood.ui

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.jev.wechatmood.core.ReplyEnvironment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Opened using the app's immutable PendingIntent, making while-in-use coarse location available briefly. */
class ReplyWeatherRefreshActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var started = false
    private val returnToChat = Runnable { if (!isFinishing) finish() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (!ReplyEnvironment.beginChatRefresh(this)) { finish(); return }
        setFinishOnTouchOutside(true)
        title = "更新附近天气"
        val pad = (20 * resources.displayMetrics.density).toInt()
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
            addView(TextView(context).apply { text = "正在获取大致位置，完成后回到微信。" })
            addView(Button(context, null, android.R.attr.borderlessButtonStyle).apply {
                text = "跳过，继续回复"
                setOnClickListener { finish() }
            }, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.END })
        })
    }

    override fun onResume() {
        super.onResume()
        if (started || isFinishing) return
        started = true
        window.decorView.postDelayed(returnToChat, 4_000L)
        scope.launch {
            try { ReplyEnvironment.refresh(this@ReplyWeatherRefreshActivity) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* Reply generation continues using available context. */ }
            finally { if (!isFinishing) finish() }
        }
    }

    override fun onStop() {
        window.decorView.removeCallbacks(returnToChat)
        scope.cancel()
        if (!isFinishing) finish()
        super.onStop()
    }
}
