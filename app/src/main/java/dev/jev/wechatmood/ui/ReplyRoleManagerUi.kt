package dev.jev.wechatmood.ui

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import android.widget.ImageView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.ReplyIdentityProvider
import dev.jev.wechatmood.core.SettingsProvider
import dev.jev.wechatmood.databinding.RoleManagerBinding
import dev.jev.wechatmood.reply.ReplyRole
import kotlinx.coroutines.*

/** All management runs in the module app; host callers cannot enumerate contact profiles. */
class ReplyRoleManagerUi(private val activity: AppCompatActivity, private val binding: RoleManagerBinding,
    private val scope: CoroutineScope, private val reveal: (View) -> Unit) {
    private var records = emptyList<ReplyRole>()
    private var editing: ReplyRole? = null
    private var busy = false
    private var load: Job? = null

    init {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { onShown() }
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
        binding.deleteRole.setOnClickListener {
            val role = editing ?: return@setOnClickListener
            MaterialAlertDialogBuilder(activity).setTitle("删除「${role.name}」？")
                .setMessage(if (role.fromContact) "会清除该联系人的身份与背景。" else "从角色库移除，使用它的聊天需要重新选择角色。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除") { _, _ -> mutate { ReplyIdentityProvider.deleteRole(activity, role) } }.show()
        }
        binding.cancelEdit.setOnClickListener { closeEditor() }
        binding.saveRole.setOnClickListener {
            val name = binding.roleName.text.toString().trim()
            val background = binding.roleBackground.text.toString()
            val selected = editing
            binding.nameLayout.error = if (name.isBlank()) "请填写角色名称" else null
            if (name.isNotBlank()) mutate {
                ReplyIdentityProvider.saveRole(activity, selected?.id, name, background, selected?.revision)
            }
        }
    }
    fun onShown() {
        if (busy) return
        load?.cancel()
        load = scope.launch {
            binding.roleProgress.visibility = View.VISIBLE
            try {
                records = withContext(Dispatchers.IO) { ReplyIdentityProvider.roles(activity) }
                binding.refreshRoles.visibility = View.GONE
                render()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                binding.roleStatus.visibility = View.VISIBLE
                binding.refreshRoles.visibility = View.VISIBLE
                SettingsStatus.show(binding.roleStatus, "角色读取失败", R.color.status_error)
            }
            finally { binding.roleProgress.visibility = View.GONE }
        }
    }
    private fun edit(role: ReplyRole?) {
        if (busy) return
        editing = role
        binding.editorTitle.text = if (role == null) "添加角色" else "编辑角色"
        binding.nameLayout.error = null
        binding.roleName.setText(role?.name.orEmpty())
        binding.roleBackground.setText(role?.background.orEmpty())
        binding.editorHint.text = if (role?.fromContact == true) "修改当前联系人的角色与背景，重新打开微信回复面板后使用。"
            else "这个角色有独立的背景。微信中选中它后，会使用这里的名称和背景；两边编辑会同步。"
        binding.deleteRole.visibility = if (role == null) View.GONE else View.VISIBLE
        binding.editorCard.visibility = View.VISIBLE
        reveal(binding.editorCard)
        binding.roleName.requestFocus()
    }
    private fun closeEditor() {
        binding.editorCard.visibility = View.GONE
        editing = null
        binding.roleName.text?.clear(); binding.roleBackground.text?.clear()
        activity.currentFocus?.clearFocus()
        (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(binding.root.windowToken, 0)
    }
    private fun mutate(operation: () -> Unit) {
        if (busy) return
        load?.cancel()
        setBusy(true)
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    operation()
                    // Role revision is stored atomically with the data. Publish even if the unrelated preference revision fails.
                    if (!SettingsProvider.save(activity) {}) SettingsProvider.publish(activity)
                    ModulePrefs.reload(force = true)
                }
                closeEditor()
                records = withContext(Dispatchers.IO) { ReplyIdentityProvider.roles(activity) }
                binding.refreshRoles.visibility = View.GONE
                render()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                binding.roleStatus.visibility = View.VISIBLE
                SettingsStatus.show(binding.roleStatus, when (e) {
                    is IllegalArgumentException, is IllegalStateException -> e.message ?: "操作失败，请刷新后重试。"
                    else -> "保存失败，请重试。"
                }, R.color.status_error)
            } finally { setBusy(false) }
        }
    }
    private fun setBusy(value: Boolean) {
        busy = value
        listOf(binding.addRole, binding.deleteRole, binding.saveRole, binding.cancelEdit, binding.roleName,
            binding.roleBackground, binding.refreshRoles, binding.searchRoles).forEach { it.isEnabled = !value }
        binding.roleProgress.visibility = if (value) View.VISIBLE else View.GONE
    }
    private fun render() {
        binding.roleList.removeAllViews()
        val query = binding.searchRoles.text.toString().trim()
        val visible = records.filter { query.isEmpty() || it.name.contains(query, true) || it.background.contains(query, true) }
        binding.searchLayout.visibility = if (records.isNotEmpty() || query.isNotEmpty()) View.VISIBLE else View.GONE
        binding.roleStatus.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
        if (visible.isEmpty()) {
            SettingsStatus.show(binding.roleStatus, if (query.isBlank()) "添加一个角色，保存对方的身份和背景。" else "没有找到匹配的角色。")
        }
        listOf(false, true).forEach { fromContact ->
            val group = visible.filter { it.fromContact == fromContact }
            if (group.isNotEmpty()) {
                binding.roleList.addView(label(if (fromContact) "聊天中保存" else "我的角色", 16f, R.color.text_primary).apply {
                    setPadding(0, dp(16), 0, dp(8))
                    androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
                })
                group.forEach { addRow(it) }
            }
        }
    }
    private fun addRow(role: ReplyRole) {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(role.name, 16f, R.color.text_primary))
            addView(label(role.background.ifBlank { "添加背景" }, 14f, R.color.text_secondary).apply {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(4), 0, 0)
            })
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val row = LinearLayout(activity).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(0, dp(8), 0, dp(8))
            val ripple = android.util.TypedValue()
            context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
            setBackgroundResource(ripple.resourceId)
            addView(content, LinearLayout.LayoutParams(0, -2, 1f))
            addView(ImageView(activity).apply {
                setImageResource(R.drawable.ic_chevron)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(24), dp(24)))
            contentDescription = "编辑${role.name}，${role.background.ifBlank { "暂无背景" }}"
            isFocusable = true
            setOnClickListener { edit(role) }
        }
        binding.roleList.addView(row)
        binding.roleList.addView(View(activity).apply {
            setBackgroundColor(ContextCompat.getColor(activity, R.color.outline_subtle))
        }, LinearLayout.LayoutParams(-1, dp(1)))
    }
    private fun label(text: String, size: Float, color: Int) = TextView(activity).apply {
        this.text = text; textSize = size; setTextColor(ContextCompat.getColor(activity, color)); isSaveEnabled = false
    }
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
}
