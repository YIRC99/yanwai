package dev.jev.wechatmood.ui

import android.content.Context
import android.view.View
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
    private val modelBinding: AnalysisModelSettingsBinding,
    private val draftState: ModelConnectionDraftState,
    private val scope: CoroutineScope, openUrl: (String) -> Unit, openModels: (Int) -> Unit,
    private val routeChanged: (EmotionSource) -> Unit) {
    private val fields = modelBinding.connection
    private val prefs = activity.getSharedPreferences(ModulePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private var route = IntentRoute.resolve(prefs.getString(IntentSettings.KEY_ROUTE, null))
    private var emotion = EmotionSettings.load { prefs.getString(it, null) }
    private fun savedProvider() = ReplyProvider.resolve(prefs.getString(IntentProfiles.KEY_PROVIDER, null),
        prefs.getString(IntentSettings.KEY_ENDPOINT, "").orEmpty()).let {
        if (prefs.getString(IntentSettings.KEY_ENDPOINT, "").isNullOrBlank()) ReplyProvider.DEEPSEEK else it
    }
    private var rendering = false
    private var busy = false
    private var testedFingerprint: String? = null
    private var provider = draftState.provider(savedProvider())
    private lateinit var savedProfile: ReplySettings

    init {
        fields.provider.setSimpleItems(ReplyProvider.entries.map { it.label }.toTypedArray())
        showProvider()
        showRoute()
        showEditStatus()
        options.emotionSource.addOnButtonCheckedListener { _, id, checked ->
            if (checked && !rendering) {
                applyRoute(nextEmotion = emotion.copy(source = if (id == R.id.emotionLlm) EmotionSource.LLM else EmotionSource.JEV))
            }
        }
        options.configSource.addOnButtonCheckedListener { _, id, checked ->
            if (checked && !rendering) {
                applyRoute(nextEmotion = emotion.copy(reuseReply = id == R.id.sharedModel))
            }
        }
        options.intentRoute.addOnButtonCheckedListener { _, id, checked ->
            if (checked && !rendering) {
                applyRoute(nextRoute = if (id == R.id.intentLlm) IntentRoute.LLM else IntentRoute.JEV)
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
        binding.openModelSettings.setOnClickListener {
            val tab = when {
                emotion.source == EmotionSource.LLM && emotion.reuseReply -> R.id.modelReply
                emotion.source == EmotionSource.JEV && ModulePrefs.analysisSettings()?.api?.isConfigured != true -> R.id.modelJev
                emotion.source == EmotionSource.LLM || route == IntentRoute.LLM -> R.id.modelAnalysis
                else -> R.id.modelJev
            }
            openModels(tab)
        }
    }

    private fun showRoute() {
        val pure = emotion.source == EmotionSource.LLM
        rendering = true
        options.emotionSource.check(if (pure) R.id.emotionLlm else R.id.emotionJev)
        options.configSource.check(if (emotion.reuseReply) R.id.sharedModel else R.id.independentModel)
        options.intentRoute.check(if (route == IntentRoute.LLM) R.id.intentLlm else R.id.intentJev)
        rendering = false
        options.configSourceLayout.visibility = if (pure) View.VISIBLE else View.GONE
        options.intentRouteLayout.visibility = if (pure) View.GONE else View.VISIBLE
        options.emotionHint.text = if (pure) "用文字解释这条消息的情绪。" else "查看这条消息中各类情绪的概率。"
        binding.analysisSummary.text = when {
            pure && emotion.reuseReply -> "智能模型 · 复用回复模型"
            pure -> "智能模型 · 独立分析模型"
            route == IntentRoute.LLM -> "决策模型 · 结合前文解读"
            else -> "决策模型 · 内置判断"
        }
        renderSharedConfig()
        routeChanged(emotion.source)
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

    private fun applyRoute(nextEmotion: EmotionSettings = emotion, nextRoute: IntentRoute = route) {
        val saved = SettingsProvider.save(activity) {
            putString(IntentSettings.KEY_ROUTE, nextRoute.id)
            putString(EmotionSettings.KEY_SOURCE, nextEmotion.source.id)
            putString(EmotionSettings.KEY_REUSE_REPLY, nextEmotion.reuseReply.toString())
        }
        if (saved) {
            emotion = nextEmotion
            route = nextRoute
            ModulePrefs.reload(force = true)
            options.intentStatus.visibility = View.GONE
        } else {
            options.intentStatus.visibility = View.VISIBLE
            status("保存失败，请重新选择", R.color.status_error)
        }
        showRoute()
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
        val shared = ModulePrefs.replySettings()
        val saved = ModulePrefs.analysisSettings()
        val llmNeeded = emotion.source == EmotionSource.LLM || route == IntentRoute.LLM
        val llm = if (emotion.source == EmotionSource.LLM && emotion.reuseReply) shared else saved?.intent?.llm
        val missing = buildList {
            if (emotion.source == EmotionSource.JEV && saved?.api?.isConfigured != true) add("JEV")
            if (llmNeeded && llm?.isConfigured != true) add("LLM")
        }
        binding.connectionSummary.text = when {
            missing.isNotEmpty() -> "待配置 · " + missing.joinToString("、")
            emotion.source == EmotionSource.LLM && emotion.reuseReply -> "使用回复模型 · ${shared.model}"
            emotion.source == EmotionSource.LLM -> llm?.model
            route == IntentRoute.LLM -> "JEV · ${llm?.model}"
            else -> "JEV 已配置"
        }
        binding.connectionSummary.setTextColor(androidx.core.content.ContextCompat.getColor(activity, if (missing.isEmpty()) R.color.text_secondary else R.color.status_warning))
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
