package dev.jev.wechatmood.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.ReplyIdentityProvider
import dev.jev.wechatmood.core.SettingsProvider
import dev.jev.wechatmood.databinding.ActivityReplyRoleEditorBinding
import dev.jev.wechatmood.reply.ReplyRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val EXTRA_ROLE_ID = "role_id"

class ReplyRoleEditorActivity : AppCompatActivity() {
    private lateinit var binding: ActivityReplyRoleEditorBinding
    private lateinit var model: ReplyRoleEditorModel

    companion object {
        fun intent(context: Context, id: String?) = Intent(context, ReplyRoleEditorActivity::class.java)
            .apply { putExtra(EXTRA_ROLE_ID, id) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityReplyRoleEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(binding.root)
        model = ViewModelProvider(this)[ReplyRoleEditorModel::class.java]
        binding.editorTitle.text = if (model.id == null) "新增角色" else "编辑角色"
        binding.roleName.doAfterTextChanged {
            model.name = it.toString()
            binding.nameLayout.error = null
        }
        binding.roleBackground.doAfterTextChanged { model.background = it.toString() }
        binding.back.setOnClickListener { leave() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (ViewCompat.getRootWindowInsets(binding.root)?.isVisible(WindowInsetsCompat.Type.ime()) == true) {
                    hideKeyboard()
                } else leave()
            }
        })
        binding.saveRole.setOnClickListener {
            when {
                model.phase.value == EditorPhase.READ_FAILED -> model.load()
                model.name.isBlank() -> {
                    binding.nameLayout.error = "请填写角色名称"
                    binding.roleName.requestFocus()
                }
                else -> {
                    hideKeyboard()
                    model.save()
                }
            }
        }
        binding.deleteRole.setOnClickListener {
            val role = model.original ?: return@setOnClickListener
            MaterialAlertDialogBuilder(this).setTitle("删除「${role.name}」？")
                .setMessage(if (role.fromContact) "会清除该联系人的身份与背景。" else "从角色库移除，使用它的聊天需要重新选择角色。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除") { _, _ -> model.delete() }.show()
        }
        model.phase.observe(this) { render(it) }
    }

    private fun render(phase: EditorPhase) {
        if (phase == EditorPhase.DONE) {
            setResult(RESULT_OK)
            finish()
            return
        }
        if (phase == EditorPhase.READY) {
            if (binding.roleName.text.toString() != model.name) binding.roleName.setText(model.name)
            if (binding.roleBackground.text.toString() != model.background) binding.roleBackground.setText(model.background)
        }
        binding.roleName.isEnabled = phase == EditorPhase.READY
        binding.roleBackground.isEnabled = phase == EditorPhase.READY
        binding.back.isEnabled = phase != EditorPhase.WRITING
        binding.saveRole.isEnabled = phase == EditorPhase.READY || phase == EditorPhase.READ_FAILED
        binding.saveRole.text = if (phase == EditorPhase.READ_FAILED) "重新读取" else "保存"
        binding.deleteRole.isVisible = model.original != null
        binding.deleteRole.isEnabled = phase == EditorPhase.READY
        binding.contactHint.isVisible = model.original?.fromContact == true
        binding.progress.isVisible = phase == EditorPhase.LOADING || phase == EditorPhase.WRITING
        binding.progress.contentDescription = if (phase == EditorPhase.LOADING) "正在读取角色" else "正在保存更改"
        binding.error.text = model.error
        binding.error.isVisible = model.error != null
    }

    private fun hideKeyboard() {
        WindowCompat.getInsetsController(window, binding.root).hide(WindowInsetsCompat.Type.ime())
    }

    private fun leave() {
        if (model.phase.value == EditorPhase.WRITING) return
        if (!model.dirty) {
            finish()
            return
        }
        MaterialAlertDialogBuilder(this).setTitle("放弃未保存的修改？")
            .setNegativeButton("继续编辑", null)
            .setPositiveButton("放弃修改") { _, _ -> finish() }.show()
    }
}

internal enum class EditorPhase { LOADING, READY, WRITING, READ_FAILED, DONE }

/** The revision displayed when editing began must survive recreation alongside the draft. */
internal class ReplyRoleEditorModel(application: Application, private val state: SavedStateHandle) : AndroidViewModel(application) {
    val id: String? = state[EXTRA_ROLE_ID]
    var original: ReplyRole? = state.get<String>("original")?.let(ReplyRole::decode)
        private set
    var name: String
        get() = state.get<String>("name") ?: original?.name.orEmpty()
        set(value) { state["name"] = value }
    var background: String
        get() = state.get<String>("background") ?: original?.background.orEmpty()
        set(value) { state["background"] = value }
    val dirty get() = name != original?.name.orEmpty() || background != original?.background.orEmpty()
    var error: String? = null
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val status = MutableLiveData(EditorPhase.READY)
    val phase: LiveData<EditorPhase> = status

    init {
        if (id != null && original == null) load()
    }

    override fun onCleared() {
        scope.cancel()
        super.onCleared()
    }

    fun load() {
        val requestedId = id ?: return
        error = null
        status.value = EditorPhase.LOADING
        scope.launch {
            try {
                val role = withContext(Dispatchers.IO) {
                    checkNotNull(ReplyIdentityProvider.role(getApplication(), requestedId)) { "角色已删除，请返回列表。" }
                }
                original = role
                state["original"] = role.encode()
                status.value = EditorPhase.READY
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = if (e is IllegalStateException) e.message else "角色读取失败，请重试。"
                status.value = EditorPhase.READ_FAILED
            }
        }
    }

    fun save() {
        val role = original
        val draftName = name.trim()
        val draftBackground = background
        mutate {
            ReplyIdentityProvider.saveRole(it, role?.id, draftName, draftBackground, role?.revision)
        }
    }

    fun delete() {
        val role = original ?: return
        mutate { ReplyIdentityProvider.deleteRole(it, role) }
    }

    private fun mutate(operation: (Context) -> Unit) {
        if (status.value != EditorPhase.READY) return
        error = null
        status.value = EditorPhase.WRITING
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val context = getApplication<Application>()
                    operation(context)
                    // Changes are already committed. Sync failure must not lead to a second insertion.
                    runCatching {
                        if (!SettingsProvider.save(context) {}) SettingsProvider.publish(context)
                        ModulePrefs.reload(force = true)
                    }.onFailure { MoodLog.w("ROLE_SYNC_FAILED ${it.javaClass.simpleName}") }
                }
                status.value = EditorPhase.DONE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = when (e) {
                    is IllegalArgumentException, is IllegalStateException -> e.message ?: "操作失败，请重新打开角色。"
                    else -> "操作失败，请重试。"
                }
                status.value = EditorPhase.READY
            }
        }
    }
}
