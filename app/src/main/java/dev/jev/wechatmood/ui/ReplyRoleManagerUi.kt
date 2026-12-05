package dev.jev.wechatmood.ui

import android.content.res.ColorStateList
import android.database.ContentObserver
import android.icu.text.BreakIterator
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.ReplyIdentityProvider
import dev.jev.wechatmood.databinding.ReplyRoleRowBinding
import dev.jev.wechatmood.databinding.RoleManagerBinding
import dev.jev.wechatmood.reply.ReplyRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ReplyRoleManagerUi(
    private val activity: AppCompatActivity,
    private val binding: RoleManagerBinding,
    private val scope: CoroutineScope
) {
    private var records = emptyList<ReplyRole>()
    private var load: Job? = null
    private var readFailed = false
    private val characters = BreakIterator.getCharacterInstance()

    init {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                if (binding.root.isShown) onShown()
            }
        }
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                activity.contentResolver.registerContentObserver(ReplyIdentityProvider.CHANGES_URI, false, observer)
            }
            override fun onStop(owner: LifecycleOwner) {
                activity.contentResolver.unregisterContentObserver(observer)
            }
        })
        binding.addRole.setOnClickListener { edit(null) }
        binding.refreshRoles.setOnClickListener { onShown() }
        binding.searchRoles.doAfterTextChanged { render() }
        binding.searchRoles.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) {
                hideKeyboard()
                true
            } else false
        }
    }

    fun onShown() {
        load?.cancel()
        load = scope.launch {
            binding.roleProgress.isVisible = true
            try {
                records = withContext(Dispatchers.IO) { ReplyIdentityProvider.roles(activity) }
                readFailed = false
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                readFailed = true
            }
            binding.roleProgress.isVisible = false
            render()
        }
    }

    private fun hideKeyboard() {
        WindowCompat.getInsetsController(activity.window, binding.root).hide(WindowInsetsCompat.Type.ime())
        binding.searchRoles.clearFocus()
    }

    private fun edit(role: ReplyRole?) {
        hideKeyboard()
        activity.startActivity(ReplyRoleEditorActivity.intent(activity, role?.id))
    }

    private fun render() {
        binding.roleList.removeAllViews()
        val query = binding.searchRoles.text.toString().trim()
        val matches = records.withIndex().filter { (_, role) ->
            role.name.contains(query, ignoreCase = true) || role.background.contains(query, ignoreCase = true)
        }
        binding.refreshRoles.isVisible = readFailed
        binding.roleStatus.isVisible = readFailed || matches.isEmpty()
        binding.roleStatus.text = when {
            readFailed -> "角色读取失败，请重新读取。"
            query.isNotEmpty() -> "没有找到匹配的角色。"
            else -> "添加一个角色，保存对方的身份和背景。"
        }
        binding.roleStatus.setTextColor(activity.getColor(if (readFailed) R.color.status_error else R.color.text_secondary))
        val hasContactRecords = matches.any { it.value.fromContact }
        val groups = matches.groupBy { it.value.fromContact }.entries.toList()
        groups.forEachIndexed { groupIdx, (fromContact, group) ->
            if (hasContactRecords) addHeading(if (fromContact) "聊天中保存" else "我的角色", first = groupIdx == 0)
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.surface_panel)
                clipToOutline = true
            }
            group.forEachIndexed { pos, (index, role) ->
                if (pos > 0) {
                    card.addView(View(activity).apply {
                        setBackgroundColor(activity.getColor(R.color.outline_soft))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, LinearLayout.LayoutParams(-1, dp(1)).apply {
                        marginStart = dp(16)
                        marginEnd = dp(16)
                    })
                }
                addRow(card, role, index)
            }
            binding.roleList.addView(card, LinearLayout.LayoutParams(-1, -2).apply {
                if (!hasContactRecords && groupIdx > 0) topMargin = dp(12)
            })
        }
    }

    private fun addHeading(title: String, first: Boolean) {
        binding.roleList.addView(TextView(activity).apply {
            text = title
            textSize = 12f
            setTextColor(activity.getColor(R.color.text_secondary))
            setPadding(dp(4), dp(if (first) 4 else 16), 0, dp(6))
            ViewCompat.setAccessibilityHeading(this, true)
        })
    }

    private fun addRow(container: LinearLayout, role: ReplyRole, index: Int) {
        val row = ReplyRoleRowBinding.inflate(activity.layoutInflater, container, false)
        characters.setText(role.name)
        row.monogram.text = role.name.substring(0, characters.next())
        val warm = index % 2 == 1
        row.monogram.backgroundTintList = ColorStateList.valueOf(activity.getColor(if (warm) R.color.reply_surface else R.color.intent_surface))
        row.monogram.setTextColor(activity.getColor(if (warm) R.color.reply_ink else R.color.brand_primary))
        row.name.text = role.name
        row.preview.text = role.background.ifBlank { "暂无背景" }
        row.root.contentDescription = "编辑${role.name}，${row.preview.text}"
        row.root.setOnClickListener { edit(role) }
        container.addView(row.root)
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()
}
