package dev.jev.wechatmood.ui

import android.content.Context
import android.view.View
import android.widget.ArrayAdapter
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.databinding.IntentSettingsBinding
import dev.jev.wechatmood.databinding.AnalysisModelSettingsBinding
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.*

class IntentSettingsUi(private val activity: AppCompatActivity, private val binding: IntentSettingsBinding,
    private val modelBinding: AnalysisModelSettingsBinding,
    private val scope: CoroutineScope, openUrl: (String) -> Unit, openReplySettings: () -> Unit, openModels: (Int) -> Unit,
    private val routeChanged: (EmotionSource) -> Unit) {
    private val fields = modelBinding.connection
    private val prefs = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private var route = IntentRoute.resolve(prefs.getString(IntentSettings.KEY_ROUTE, null))
    private var emotion = EmotionSettings.load { prefs.getString(it, null) }
    private var provider = ReplyProvider.resolve(prefs.getString(IntentProfiles.KEY_PROVIDER, null),
        prefs.getString(IntentSettings.KEY_ENDPOINT, "").orEmpty()).let {
        if (prefs.getString(IntentSettings.KEY_ENDPOINT, "").isNullOrBlank()) ReplyProvider.DEEPSEEK else it
    }
    private var rendering = false
    private var busy = false
    private var testedFingerprint: String? = null
    private class Draft(val endpoint: String, val key: String, val model: String)
    private val drafts = mutableMapOf<ReplyProvider, Draft>()

    init {
        fields.provider.setSimpleItems(ReplyProvider.entries.map { it.label }.toTypedArray())
        showProvider()
        binding.emotionSource.setSimpleItems(arrayOf("决策模型（JEV）", "智能模型（LLM）"))
        binding.configSource.setSimpleItems(arrayOf("独立分析模型", "复用回复模型"))
        binding.intentRoute.setSimpleItems(arrayOf("决策模型（JEV）", "智能模型（LLM）"))
        binding.emotionSource.setText(if (emotion.source == EmotionSource.LLM) "智能模型（LLM）" else "决策模型（JEV）", false)
        binding.configSource.setText(if (emotion.reuseReply) "复用回复模型" else "独立分析模型", false)
        binding.intentRoute.setText(if (route == IntentRoute.LLM) "智能模型（LLM）" else "决策模型（JEV）", false)
        showRoute()
        status("已保存的分析方式", R.color.status_neutral)
        modelStatus(if (IntentSettings.load { prefs.getString(it, null) }.llm.isConfigured) "已保存 · 待检测" else "未配置", R.color.status_neutral)
        binding.emotionSource.setOnItemClickListener { _, _, position, _ ->
            emotion = emotion.copy(source = if (position == 1) EmotionSource.LLM else EmotionSource.JEV)
            showRoute(); status("有未保存修改", R.color.status_warning)
        }
        binding.configSource.setOnItemClickListener { _, _, position, _ ->
            emotion = emotion.copy(reuseReply = position == 1)
            showRoute(); status("有未保存修改", R.color.status_warning)
        }
        binding.intentRoute.setOnItemClickListener { _, _, position, _ ->
            route = if (position == 1) IntentRoute.LLM else IntentRoute.JEV
            showRoute(); status("有未保存修改", R.color.status_warning)
        }
        fields.provider.setOnItemClickListener { _, _, position, _ ->
            drafts[provider] = Draft(fields.endpoint.text.toString(), fields.apiKey.text.toString(), fields.model.text.toString())
            provider = ReplyProvider.entries[position]
            showProvider(); dirty()
        }
        listOf(fields.endpoint, fields.apiKey, fields.model).forEach { field -> field.doAfterTextChanged {
            if (!rendering && !busy) {
                dirty()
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
        binding.saveIntent.setOnClickListener {
            if (save()) {
                android.widget.Toast.makeText(activity, "分析设置已保存", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        modelBinding.testSelected.setOnClickListener { test() }
        binding.editReplyConfig.setOnClickListener { openReplySettings() }
        binding.openModelSettings.setOnClickListener {
            val tab = when {
                emotion.source == EmotionSource.LLM && emotion.reuseReply -> R.id.modelReply
                emotion.source == EmotionSource.LLM || route == IntentRoute.LLM -> R.id.modelAnalysis
                else -> R.id.modelJev
            }
            openModels(tab)
        }
    }

    private fun showRoute() {
        val pure = emotion.source == EmotionSource.LLM
        binding.configSourceLayout.visibility = if (pure) View.VISIBLE else View.GONE
        binding.reusedConfigPanel.visibility = if (pure && emotion.reuseReply) View.VISIBLE else View.GONE
        renderSharedConfig()
        binding.intentRouteLayout.visibility = if (pure) View.GONE else View.VISIBLE
        binding.routeHint.visibility = if (pure) View.GONE else View.VISIBLE
        binding.emotionHint.text = if (pure) "判断文字表达的情绪，仅供参考。" else "给出情绪概率，仅供参考。"
        binding.routeHint.text = if (route == IntentRoute.JEV) "从内置选项快速判断，只需要 JEV。" else "JEV 判断情绪，LLM 结合前文补充解读。"
        routeChanged(emotion.source)
    }

    private fun showProvider() {
        rendering = true
        val draft = drafts[provider] ?: IntentProfiles.load(provider) { prefs.getString(it, null) }
            .let { Draft(it.endpoint, it.apiKey, it.model) }
        fields.provider.setText(provider.label, false)
        fields.endpoint.setText(draft.endpoint); fields.apiKey.setText(draft.key); fields.model.setText(draft.model, false)
        fields.endpointLayout.visibility = if (provider == ReplyProvider.CUSTOM) View.VISIBLE else View.GONE
        // Preset addresses add no decision value; custom services expose the editable address.
        fields.providerConsole.visibility = if (provider.consoleUrl.isBlank()) View.GONE else View.VISIBLE
        fields.referenceModels.visibility = if (provider.referenceModels.isEmpty()) View.GONE else View.VISIBLE
        fields.endpointLayout.error = null; fields.keyLayout.error = null; fields.modelLayout.error = null
        clearModels()
        rendering = false
    }

    private fun dirty() {
        testedFingerprint = null
        modelStatus("未保存", R.color.status_warning)
        modelBinding.intentResult.visibility = View.GONE
    }

    private fun save(): Boolean {
        if (!SettingsProvider.save(activity) {
            putString(IntentSettings.KEY_ROUTE, route.id)
            putString(EmotionSettings.KEY_SOURCE, emotion.source.id)
            putString(EmotionSettings.KEY_REUSE_REPLY, emotion.reuseReply.toString())
        }) { status("保存失败，请重试", R.color.status_error); return false }
        ModulePrefs.reload(force = true)
        status("分析方式已保存", R.color.status_success)
        renderSharedConfig()
        routeChanged(emotion.source)
        return true
    }

    private fun saveModel(): ReplySettings? {
        val settings = fields.readConnection(true) { result(it, true) } ?: return null
        val values = IntentProfiles.valuesToSave(provider, settings) { prefs.getString(it, null) }
        if (!SettingsProvider.save(activity) { values.forEach { (key, value) -> putString(key, value) } }) {
            result("保存失败，请重试", true); return null
        }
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
        val shared = ModulePrefs.replySettings()
        val saved = ModulePrefs.analysisSettings()
        val llmNeeded = emotion.source == EmotionSource.LLM || route == IntentRoute.LLM
        val llm = if (emotion.source == EmotionSource.LLM && emotion.reuseReply) shared else saved?.intent?.llm
        val missing = buildList {
            if (emotion.source == EmotionSource.JEV && saved?.api?.isConfigured != true) add("JEV")
            if (llmNeeded && llm?.isConfigured != true) add("LLM")
        }
        binding.connectionSummary.text = if (missing.isEmpty()) "所需连接已配置，可进入模型页查看或检测。" else "还需配置：" + missing.joinToString("、")
        binding.connectionSummary.setTextColor(androidx.core.content.ContextCompat.getColor(activity, if (missing.isEmpty()) R.color.text_secondary else R.color.status_warning))
        SettingsStatus.show(binding.reusedConfigStatus,
            if (shared.isConfigured) "当前复用：${shared.model}" else "回复模型尚未配置",
            if (shared.isConfigured) R.color.status_neutral else R.color.status_warning)
    }

    private fun setBusy(value: Boolean) {
        busy = value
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
            else -> "保存并检测"
        }, color)
    }
    private fun status(text: String, color: Int) {
        SettingsStatus.show(binding.intentStatus, text, color)
    }
    private fun result(text: String, error: Boolean = false) {
        modelBinding.intentResult.text = text; modelBinding.intentResult.visibility = View.VISIBLE
        SettingsStatus.show(modelBinding.intentResult, text, if (error) R.color.status_error else R.color.status_neutral)
    }
}
