package dev.jev.wechatmood.ui

import android.content.Context
import android.view.View
import com.google.android.material.materialswitch.MaterialSwitch
import android.widget.ArrayAdapter
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.databinding.AnalysisOptionsBinding
import dev.jev.wechatmood.databinding.IntentSettingsBinding
import dev.jev.wechatmood.databinding.AnalysisModelSettingsBinding
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.*

class IntentSettingsUi(private val activity: AppCompatActivity, private val binding: IntentSettingsBinding,
    private val options: AnalysisOptionsBinding,
    private val jevConnection: View, private val contextReading: MaterialSwitch,
    private val modelBinding: AnalysisModelSettingsBinding,
    private val draftState: ModelConnectionDraftState,
    private val scope: CoroutineScope, openUrl: (String) -> Unit) {
    private val fields = modelBinding.connection
    private val prefs = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private var route = IntentRoute.resolve(prefs.getString(IntentSettings.KEY_ROUTE, null))
    private val read: (String) -> String? = { prefs.getString(it, null) }
    private val choices = AnalysisModelChoice.choices
    private var selected = AnalysisModelChoice.load(read)
    private fun savedProvider() = AnalysisModelChoice.savedProvider(read)
    private var jevChecking = false
    private var rendering = false
    private var busy = false
    private var testedFingerprint: String? = null
    private var provider = (selected as? AnalysisModelChoice.LanguageModel)?.provider ?: draftState.provider(savedProvider())
    private lateinit var savedProfile: ReplySettings

    init {
        fields.provider.setSimpleItems(ReplyProvider.entries.map { it.label }.toTypedArray())
        showProvider()
        showRoute()
        showEditStatus()
        options.analysisChoice.setSimpleItems(choices.map { it.label }.toTypedArray())
        options.analysisChoice.setOnItemClickListener { _, _, position, _ ->
            val choice = choices[position]
            if (choice != selected && saveSelection(choice.settings(read))) {
                selected = choice
                provider = (choice as? AnalysisModelChoice.LanguageModel)?.provider ?: draftState.provider(savedProvider())
                // Re-selecting a service must show its unsaved fields, if any.
                draftState.select(provider, savedProvider())
                showProvider()
                showEditStatus()
            }
            showRoute()
        }
        contextReading.setOnCheckedChangeListener { _, enabled ->
            if (!rendering) {
                val next = if (enabled) IntentRoute.LLM else IntentRoute.JEV
                if (saveSelection(mapOf(IntentSettings.KEY_ROUTE to next.id))) route = next
                showRoute()
            }
        }
        fields.provider.setOnItemClickListener { _, _, position, _ ->
            provider = ReplyProvider.entries[position]
            draftState.select(provider, savedProvider())
            showProvider()
            showEditStatus()
        }
        listOf(fields.endpoint, fields.apiKey, fields.model).forEach { field -> field.doAfterTextChanged {
            if (!rendering && !busy) {
                draftState.edit(provider, fields.rawInput(), savedProfile)
                showEditStatus()
                if (field != fields.model) clearModels()
            }
        } }
        fields.providerConsole.setOnClickListener { if (provider.consoleUrl.isNotBlank()) openUrl(provider.consoleUrl) }
        fields.fetchModels.setOnClickListener { fetchModels() }
        fields.referenceModels.setOnClickListener {
            setModels(provider.referenceModels)
            fields.modelListStatus("文档参考模型，不代表账户可用；选择后请检测。", R.color.status_warning)
            fields.model.requestFocus(); fields.model.showDropDown()
        }
        modelBinding.testSelected.setOnClickListener { test() }
    }

    private fun showRoute() {
        val jev = selected == AnalysisModelChoice.Jev
        val shared = selected == AnalysisModelChoice.SharedReply
        val supplement = jev && route == IntentRoute.LLM
        rendering = true
        options.analysisChoice.setText(selected.label, false)
        contextReading.isChecked = route == IntentRoute.LLM
        rendering = false
        jevConnection.visibility = if (jev) View.VISIBLE else View.GONE
        contextReading.visibility = if (jev) View.VISIBLE else View.GONE
        options.configureReply.visibility = if (shared) View.VISIBLE else View.GONE
        modelBinding.root.visibility = if (selected is AnalysisModelChoice.LanguageModel || supplement) View.VISIBLE else View.GONE
        modelBinding.supplementHeading.visibility = if (supplement) View.VISIBLE else View.GONE
        fields.providerLabel.visibility = modelBinding.supplementHeading.visibility
        fields.providerLayout.visibility = modelBinding.supplementHeading.visibility
        options.modelHint.text = when {
            jev -> "用 JEV 判断意图并查看情绪概率。"
            shared -> "分析使用「帮忙回复」中保存的连接。"
            else -> "用所选模型结合聊天前文解读意图。"
        }
        renderSharedConfig()
    }

    private fun showProvider() {
        rendering = true
        savedProfile = IntentProfiles.load(provider) { prefs.getString(it, null) }
        val draft = draftState.input(provider, savedProfile)
        fields.provider.setText(provider.label, false)
        fields.endpoint.setText(draft.endpoint); fields.apiKey.setText(draft.apiKey); fields.model.setText(draft.model, false)
        fields.endpointLayout.visibility = if (provider == ReplyProvider.CUSTOM) View.VISIBLE else View.GONE
        // Preset addresses add no decision value; custom services expose the editable address.
        fields.providerConsole.visibility = if (provider.consoleUrl.isBlank()) View.GONE else View.VISIBLE
        fields.referenceModels.visibility = if (provider.referenceModels.isEmpty()) View.GONE else View.VISIBLE
        fields.endpointLayout.error = null; fields.keyLayout.error = null; fields.modelLayout.error = null
        clearModels()
        rendering = false
    }

    private fun showEditStatus() {
        testedFingerprint = null
        if (draftState.hasChanges(provider)) modelStatus("未保存", R.color.status_warning)
        else modelStatus(if (savedProfile.isConfigured) "已保存 · 待检测" else "未配置", R.color.status_neutral)
        modelBinding.intentResult.visibility = View.GONE
    }

    private fun saveSelection(values: Map<String, String>): Boolean {
        val saved = SettingsProvider.save(activity) { values.forEach { (key, value) -> putString(key, value) } }
        options.intentStatus.visibility = if (saved) View.GONE else View.VISIBLE
        if (saved) ModulePrefs.reload(force = true)
        else status("选择未保存，请重试。", R.color.status_error)
        return saved
    }

    private fun saveModel(): ReplySettings? {
        val settings = fields.readConnection(true) { result(it, true) } ?: return null
        val values = IntentProfiles.valuesToSave(provider, settings) { prefs.getString(it, null) }
        if (!SettingsProvider.save(activity) { values.forEach { (key, value) -> putString(key, value) } }) {
            result("保存失败，请重试", true); return null
        }
        draftState.saved(provider)
        savedProfile = settings
        ModulePrefs.reload(force = true)
        renderSharedConfig()
        return settings
    }

    private fun savedModelFingerprint(): String {
        val saved = IntentSettings.load { prefs.getString(it, null) }.llm
        return AnalysisCacheKey.digest("analysis-connection", ModulePrefs.analysisSettings()?.generation.orEmpty(), saved.endpoint, saved.apiKey, saved.model)
    }

    private fun setModels(models: List<String>) {
        fields.model.setAdapter(ArrayAdapter(activity, android.R.layout.simple_dropdown_item_1line, models))
        fields.modelLayout.isEndIconVisible = models.isNotEmpty()
    }
    private fun clearModels() { setModels(emptyList()); fields.modelsStatus.visibility = View.GONE }

    private fun fetchModels() {
        if (busy) return
        val settings = fields.readConnection(false) { result(it, true) } ?: return
        setBusy(true)
        fields.modelListStatus("正在获取模型列表…", R.color.status_info)
        scope.launch {
            var hasChoices = false
            try {
                val models = ReplyModelsClient().list(settings)
                setModels(models)
                hasChoices = models.isNotEmpty()
                fields.modelListStatus(if (models.isEmpty()) "未返回模型，可手动填写 ID" else "可选模型：${models.size} 个", if (models.isEmpty()) R.color.status_warning else R.color.status_success)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { fields.modelListStatus(e.message ?: "获取失败，可重试或手动填写模型 ID", R.color.status_error) }
            finally { setBusy(false) }
            if (hasChoices && fields.root.isShown && !activity.isFinishing && !activity.isDestroyed) {
                fields.model.requestFocus()
                fields.model.showDropDown()
            }
        }
    }

    private fun test() {
        if (busy) return
        val settings = saveModel() ?: return
        val fingerprint = savedModelFingerprint()
        setBusy(true)
        modelStatus("正在检测分析模型…", R.color.status_info)
        result("使用示例聊天检测，不读取微信消息。")
        scope.launch {
            try {
                val input = AnalysisInput("睡吧睡吧", "sample", listOf(ContextMessage("我", "累了一天，终于躺下了。")))
                val mood = ReplyHttpClient().request(settings,
                    dev.jev.wechatmood.analysis.LlmEmotionProtocol.payload(input, settings),
                    parse = dev.jev.wechatmood.analysis.LlmEmotionProtocol::parse)
                if (savedModelFingerprint() != fingerprint) return@launch
                testedFingerprint = fingerprint
                modelStatus("分析模型连接成功", R.color.status_success)
                result(mood.detail)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (savedModelFingerprint() != fingerprint) return@launch
                testedFingerprint = fingerprint
                modelStatus("连接失败", R.color.status_error)
                result(e.message ?: "检测失败，请重试", true)
            } finally {
                setBusy(false)
                if (savedModelFingerprint() != fingerprint) {
                    testedFingerprint = null
                    modelStatus("配置已变化 · 请重新检测", R.color.status_warning)
                    modelBinding.intentResult.visibility = View.GONE
                }
            }
        }
    }
    fun onShown() {
        renderSharedConfig()
        if (testedFingerprint != null && testedFingerprint != savedModelFingerprint()) {
            testedFingerprint = null
            modelStatus("配置已变化 · 请重新检测", R.color.status_warning)
            modelBinding.intentResult.visibility = View.GONE
        }
    }

    private fun renderSharedConfig() {
        val saved = ModulePrefs.analysisSettings()
        val shared = selected == AnalysisModelChoice.SharedReply
        val llm = if (shared) ModulePrefs.replySettings() else saved?.intent?.llm
        val jev = selected == AnalysisModelChoice.Jev
        val needsLlm = !jev || route == IntentRoute.LLM
        val missing = buildList {
            if (jev && saved?.api?.isConfigured != true) add("JEV")
            if (needsLlm && llm?.isConfigured != true) add(if (shared) "回复模型" else "大语言模型")
        }
        val summary = when {
            jev && needsLlm -> "JEV + " + (llm?.model?.takeIf { it.isNotBlank() } ?: "补充解读")
            jev -> "JEV"
            shared -> "回复模型"
            else -> selected.label
        }
        binding.connectionSummary.text = when {
            missing.isNotEmpty() -> "$summary · 待配置" + if (jev && needsLlm) "（${missing.joinToString("、")}）" else ""
            !jev -> "$summary · ${llm?.model.orEmpty()}"
            else -> "$summary · 已配置"
        }
        binding.connectionSummary.setTextColor(androidx.core.content.ContextCompat.getColor(activity,
            if (missing.isEmpty()) R.color.text_secondary else R.color.status_warning))
    }

    fun setJevChecking(checking: Boolean) {
        jevChecking = checking
        updateChoiceAvailability()
    }

    private fun updateChoiceAvailability() {
        options.analysisChoiceLayout.isEnabled = !busy && !jevChecking
        contextReading.isEnabled = !busy && !jevChecking
    }

    private fun setBusy(value: Boolean) {
        busy = value
        updateChoiceAvailability()
        listOf(modelBinding.testSelected,
            fields.providerLayout, fields.endpointLayout, fields.keyLayout,
            fields.modelLayout, fields.fetchModels, fields.referenceModels)
            .forEach { it.isEnabled = !value }
        modelBinding.progressIntent.visibility = if (value) View.VISIBLE else View.GONE
    }
    private fun modelStatus(text: String, color: Int) {
        SettingsStatus.show(modelBinding.modelStatus, text, color)
        SettingsStatus.showAction(modelBinding.testSelected, when (color) {
            R.color.status_success -> "连接成功 · 重新检测"
            R.color.status_error -> "连接失败 · 点击重试"
            R.color.status_info -> "正在检测…"
            else -> "保存并检测连接"
        }, color)
    }
    private fun status(text: String, color: Int) {
        SettingsStatus.show(options.intentStatus, text, color)
    }
    private fun result(text: String, error: Boolean = false) {
        modelBinding.intentResult.text = text; modelBinding.intentResult.visibility = View.VISIBLE
        SettingsStatus.show(modelBinding.intentResult, text, if (error) R.color.status_error else R.color.status_neutral)
    }
}
