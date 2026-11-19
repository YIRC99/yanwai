package dev.jev.wechatmood.ui

import android.content.Context
import android.view.View
import android.widget.ArrayAdapter
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.SettingsProvider
import dev.jev.wechatmood.databinding.ReplySettingsBinding
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.*

class ReplySettingsUi(private val activity: AppCompatActivity, private val binding: ReplySettingsBinding,
    private val draftState: ModelConnectionDraftState,
    private val scope: CoroutineScope, openUrl: (String) -> Unit) {
    private val fields = binding.connection
    private val prefs = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private var checking = false
    private var rendering = false
    private fun savedProvider() = ReplyProvider.resolve(prefs.getString(ReplyProfiles.KEY_PROVIDER, null),
        prefs.getString(ReplySettings.KEY_ENDPOINT, "").orEmpty()).let {
        if (prefs.getString(ReplySettings.KEY_ENDPOINT, "").isNullOrBlank()) ReplyProvider.DEEPSEEK else it
    }
    private var provider = draftState.provider(savedProvider())
    private lateinit var savedProfile: ReplySettings
    private var modelOptions = emptyList<String>()
    init {
        fields.provider.setSimpleItems(ReplyProvider.entries.map { it.label }.toTypedArray())
        showProvider()
        showEditStatus()
        listOf(fields.endpoint, fields.apiKey, fields.model).forEach { input -> input.doAfterTextChanged {
            if (!checking && !rendering) {
                draftState.edit(provider, fields.rawInput(), savedProfile)
                showEditStatus()
                if (input != fields.model) clearModels()
            }
        } }
        fields.provider.setOnItemClickListener { _, _, position, _ ->
            if (!checking) {
                provider = ReplyProvider.entries[position]
                draftState.select(provider, savedProvider())
                showProvider()
                showEditStatus()
            }
        }
        fields.providerConsole.setOnClickListener { if (provider.consoleUrl.isNotBlank()) openUrl(provider.consoleUrl) }
        fields.fetchModels.setOnClickListener { fetchModels() }
        fields.referenceModels.setOnClickListener {
            setModels(provider.referenceModels)
            fields.modelListStatus("文档参考模型，不代表账户可用；选择后请检测。", R.color.status_warning)
            showModelChoices()
        }
        binding.saveReply.setOnClickListener {
            save()?.let { settings ->
                binding.replyResult.visibility = View.GONE
                // 回显最终地址：自定义端点会被补成 /chat/completions，不显示出来用户看不到实际请求位置。
                android.widget.Toast.makeText(activity, "已保存，实际请求：${settings.endpoint}",
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
        binding.testReply.setOnClickListener { test() }
    }

    private fun showProvider() {
        rendering = true
        savedProfile = ReplyProfiles.load(provider) { prefs.getString(it, null) }
        val draft = draftState.input(provider, savedProfile)
        fields.provider.setText(provider.label, false)
        fields.endpoint.setText(draft.endpoint)
        fields.apiKey.setText(draft.apiKey)
        fields.model.setText(draft.model, false)
        fields.endpointLayout.visibility = if (provider == ReplyProvider.CUSTOM) View.VISIBLE else View.GONE
        fields.providerConsole.visibility = if (provider.consoleUrl.isBlank()) View.GONE else View.VISIBLE
        fields.referenceModels.visibility = if (provider.referenceModels.isEmpty()) View.GONE else View.VISIBLE
        fields.endpointLayout.error = null; fields.keyLayout.error = null; fields.modelLayout.error = null
        clearModels()
        rendering = false
    }

    private fun showEditStatus() {
        if (draftState.hasChanges(provider)) status("有未保存修改", R.color.status_warning)
        else status(if (savedProfile.isConfigured) "已保存 · 待检测" else "尚未配置", R.color.status_neutral)
        binding.replyResult.visibility = View.GONE
    }

    private fun setModels(models: List<String>) {
        modelOptions = models
        fields.model.setAdapter(ArrayAdapter(activity, android.R.layout.simple_dropdown_item_1line, models))
        fields.modelLayout.isEndIconVisible = models.isNotEmpty()
    }

    private fun clearModels() {
        setModels(emptyList())
        fields.modelsStatus.visibility = View.GONE
    }

    private fun showModelChoices() {
        if (!binding.root.isShown || activity.isFinishing || activity.isDestroyed) return
        fields.model.requestFocus()
        fields.model.showDropDown()
    }

    private fun save(): ReplySettings? {
        val settings = fields.readConnection(true) { result(it, true) } ?: return null
        MoodLog.protect(settings.apiKey)
        val values = ReplyProfiles.valuesToSave(provider, settings) { prefs.getString(it, null) }
        val saved = SettingsProvider.save(activity) {
            values.forEach { (key, value) -> putString(key, value) }
            putBoolean(ReplySettings.KEY_CONSENT, true) // Compatibility with older running host processes.
        }
        if (!saved) { result("保存失败，请重试", true); return null }
        draftState.saved(provider)
        savedProfile = settings
        ModulePrefs.reload(force = true)
        status("已保存", R.color.status_neutral)
        return settings
    }

    private fun fetchModels() {
        if (checking) return
        val settings = fields.readConnection(false) { result(it, true) } ?: return
        clearModels()
        setBusy(true)
        fields.fetchModels.text = "正在获取…"
        fields.modelListStatus("正在获取模型列表…", R.color.status_info)
        scope.launch {
            var loaded = false
            try {
                val models = ReplyModelsClient().list(settings)
                setModels(models)
                fields.modelListStatus(if (models.isEmpty()) "未返回模型，可手动填写 ID" else "可选模型：${models.size} 个", if (models.isEmpty()) R.color.status_warning else R.color.status_success)
                loaded = true
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { fields.modelListStatus(e.message ?: "获取失败，可重试或手动填写模型 ID", R.color.status_error) }
            finally {
                setBusy(false)
                fields.fetchModels.text = "获取模型列表"
            }
            if (loaded && modelOptions.isNotEmpty()) showModelChoices()
        }
    }

    private fun test() {
        if (checking) return
        val settings = save() ?: return
        setBusy(true)
        binding.testReply.text = "正在检测…"
        status("正在检测回复", R.color.status_info)
        result("使用示例聊天和相关知识资料检测，不读取微信消息。")
        scope.launch {
            try {
                val knowledge = withContext(Dispatchers.IO) { ReplyKnowledge.load(activity) }
                val example = ReplyContext("sample", listOf(
                    ReplyMessage(1, "我", System.currentTimeMillis() - 60000, "最近忙完了，周末想出去走走。"),
                    ReplyMessage(2, "对方", System.currentTimeMillis(), "好呀，你有什么想去的地方吗？")))
                val suggestion = ReplyHttpClient().generate(settings, example, "想去公园", "自然简短", knowledge)
                status("连接成功", R.color.status_success)
                val preview = suggestion.parts.mapIndexed { index, text -> "${index + 1}. $text" }.joinToString("\n\n")
                result("示例回复（${suggestion.parts.size} 条）：\n$preview\n\n${suggestion.reason}\n\n接口和回复格式可用，聊天入口请在微信中体验。")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { status("检测失败", R.color.status_error); result(e.message ?: "检测失败，请重试", true) }
            finally { setBusy(false) }
        }
    }
    private fun setBusy(busy: Boolean) {
        checking = busy
        listOf(fields.endpointLayout, fields.keyLayout, fields.modelLayout, fields.providerLayout,
            binding.saveReply, binding.testReply, fields.fetchModels, fields.referenceModels)
            .forEach { it.isEnabled = !busy }
        fields.modelLayout.isEndIconVisible = modelOptions.isNotEmpty()
        binding.progressReply.visibility = if (busy) View.VISIBLE else View.GONE
    }
    private fun status(text: String, color: Int) {
        SettingsStatus.show(binding.replyStatus, text, color)
        SettingsStatus.showAction(binding.testReply, when (color) {
            R.color.status_success -> "连接成功 · 重新检测"
            R.color.status_error -> "连接失败 · 点击重试"
            R.color.status_info -> "正在检测…"
            else -> "保存并检测连接"
        }, color)
    }
    private fun result(text: String, error: Boolean = false) {
        binding.replyResult.visibility = View.VISIBLE; binding.replyResult.text = text
        SettingsStatus.show(binding.replyResult, text, if (error) R.color.status_error else R.color.status_neutral)
    }
}
