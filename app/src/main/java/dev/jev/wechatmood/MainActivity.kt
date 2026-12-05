package dev.jev.wechatmood

import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.children
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import dev.jev.wechatmood.ui.ModelConnectionDraftState
import dev.jev.wechatmood.ui.animatePageEntry
import dev.jev.wechatmood.analysis.ChatAnalysis
import dev.jev.wechatmood.analysis.JevHttpClient
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.ApiSettings
import dev.jev.wechatmood.core.ApiProfiles
import dev.jev.wechatmood.core.JevProvider
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.Diagnostics
import dev.jev.wechatmood.core.SettingsProvider
import dev.jev.wechatmood.databinding.ActivityMainBinding
import dev.jev.wechatmood.updates.UpdateNotice
import dev.jev.wechatmood.ui.ProbeState
import dev.jev.wechatmood.ui.SetupPresenter
import dev.jev.wechatmood.ui.SettingsStatus
import dev.jev.wechatmood.ui.StatusTone
import kotlinx.coroutines.*
import androidx.core.widget.doAfterTextChanged

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var environmentUi: dev.jev.wechatmood.ui.ReplyEnvironmentUi
    private lateinit var usageUi: dev.jev.wechatmood.ui.TokenUsageUi
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val recentLogs by lazy { dev.jev.wechatmood.ui.RecentLogsUi(binding.logEntries) }
    private lateinit var updateNotice: UpdateNotice
    private var syncingSwitches = false
    private var selectedProvider = JevProvider.TYPESAFE
    private var bindingInputs = false
    private var probeState = ProbeState.UNTESTED
    private val pagePositions = mutableMapOf<Int, Int>()
    private val pageStack = mutableListOf(R.id.homePanel)
    private val currentPage get() = pageStack.last()
    private var roleManagerUi: dev.jev.wechatmood.ui.ReplyRoleManagerUi? = null
    private var intentSettingsUi: dev.jev.wechatmood.ui.IntentSettingsUi? = null
    private val backToHome = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (pageStack.size > 1) {
                rememberPosition()
                pageStack.removeAt(pageStack.lastIndex)
                renderPage(forward = false)
            } else {
                binding.navigation.selectedItemId = R.id.tabHome
            }
        }
    }
    private val refreshAfterSettings = Runnable { if (!isFinishing && !isDestroyed) refresh() }
    private val stateListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        // Saving one profile updates several keys. Render once after the entire edit.
        binding.root.removeCallbacks(refreshAfterSettings)
        binding.root.post(refreshAfterSettings)
    }
    private val modelDrafts by lazy { ViewModelProvider(this)[SettingsModelDrafts::class.java] }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // API Key 展开成明文时不允许截图/录屏/最近任务缩略图留底。
        window.setFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE,
            android.view.WindowManager.LayoutParams.FLAG_SECURE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        listOf(binding.entryAnalysis, binding.entryReply, binding.entryMyVoice, binding.entryMemory, binding.entryTodo,
            binding.entryDisplay, binding.openModels, binding.entryUsage, binding.entryGuide, binding.entryLogs,
            binding.entryUpdates, binding.entryContact, binding.entrySource,
            binding.openAnalysisModel, binding.openReplyModelShortcut)
            .forEach { it.clipToOutline = true }
        binding.pageScroll.setOnScrollChangeListener(
            androidx.core.widget.NestedScrollView.OnScrollChangeListener { _, _, scrollY, _, _ ->
                updateSubpageToolbarTitle(scrollY)
            }
        )
        environmentUi = dev.jev.wechatmood.ui.ReplyEnvironmentUi(this, binding, uiScope)
        usageUi = dev.jev.wechatmood.ui.TokenUsageUi(binding.usagePanel, uiScope, savedInstanceState)
        binding.toolbar.title = getString(R.string.app_title_version, BuildConfig.VERSION_NAME)
        onBackPressedDispatcher.addCallback(this, backToHome)
        dev.jev.wechatmood.ui.ReplySettingsUi(this, binding.replySettings, modelDrafts.reply, uiScope, ::openHelp)
        bindNavigation()
        binding.entryMyVoice.setOnClickListener { startActivity(Intent(this, dev.jev.wechatmood.ui.MemoryActivity::class.java)) }
        binding.entryMemory.setOnClickListener {
            startActivity(Intent(this, dev.jev.wechatmood.ui.MemoryActivity::class.java)
                .putExtra(dev.jev.wechatmood.ui.MemoryActivity.SHOW_PROFILE, true))
        }
        binding.entryTodo.setOnClickListener { startActivity(Intent(this, dev.jev.wechatmood.ui.TodoActivity::class.java)) }
        dev.jev.wechatmood.todo.TodoNotifier.ensureChannel(this)
        dev.jev.wechatmood.usage.BudgetNotifier.ensureChannel(this)
        bindDisplaySettings()
        binding.knowledgeSource.setOnClickListener { openHelp(dev.jev.wechatmood.reply.ReplyKnowledge.SOURCE_URL) }
        binding.knowledgeLicense.setOnClickListener {
            com.google.android.material.dialog.MaterialAlertDialogBuilder(this).setTitle("狗头军师 · MIT License")
                .setMessage(assets.open("goutoujunshi/LICENSE").bufferedReader().use { it.readText() })
                .setPositiveButton("关闭", null).show()
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(binding.root)
        MoodLog.init(this)
        MoodLog.i("ENVIRONMENT\n${Diagnostics.environment(this)}")
        // Makes the settings provider visible to WeChat on Android 11+.
        // The provider validates the caller UID before sharing settings with WeChat.
        runCatching {
            grantUriPermission("com.tencent.mm", SettingsProvider.URI, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.onSuccess { MoodLog.i("BRIDGE_VISIBILITY_GRANTED 微信读取授权已授予") }
            .onFailure { MoodLog.e("BRIDGE_VISIBILITY_GRANT_FAILED", it) }
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        prefs.all.filterKeys { it == ModulePrefs.KEY_API_KEY || it.endsWith("_key") }
            .values.filterIsInstance<String>().forEach(MoodLog::protect)
        ModulePrefs.init(this)
        SettingsProvider.publish(this)
        roleManagerUi = dev.jev.wechatmood.ui.ReplyRoleManagerUi(this, binding.roleManager, uiScope)
        val savedEndpoint = prefs.getString(ModulePrefs.KEY_API_BASE, ApiSettings.DEFAULT_ENDPOINT).orEmpty()
        val savedProvider = JevProvider.resolve(prefs.getString(ModulePrefs.KEY_API_PROVIDER, null), savedEndpoint)
        modelDrafts.jev.getOrPut(savedProvider) {
            ApiDraft(savedEndpoint, prefs.getString(ModulePrefs.KEY_API_KEY, "").orEmpty(),
                prefs.getString(ModulePrefs.KEY_API_MODEL, "").orEmpty())
        }
        selectedProvider = modelDrafts.provider ?: savedProvider
        binding.inputProvider.setSimpleItems(JevProvider.entries.map { it.label }.toTypedArray())
        showProvider()
        intentSettingsUi = dev.jev.wechatmood.ui.IntentSettingsUi(this, binding.intentSettings,
            binding.analysisOptions, binding.jevConnection, binding.contextReading, binding.analysisModelSettings,
            modelDrafts.analysis, uiScope, ::openHelp)
        binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        if (!draftDirty()) restoreProbeState()
        restoreNavigation(savedInstanceState)
        binding.inputProvider.setOnItemClickListener { _, _, position, _ ->
            selectedProvider = JevProvider.entries[position]
            modelDrafts.provider = selectedProvider
            showProvider()
        }
        binding.buttonGetKey.setOnClickListener { selectedProvider.keyUrl?.let(::openHelp) }
        binding.buttonProviderDocs.setOnClickListener { openHelp(selectedProvider.docsUrl) }
        listOf(binding.inputApiBase, binding.inputApiKey, binding.inputApiModel).forEach { field ->
            field.doAfterTextChanged {
                if (!bindingInputs) {
                    rememberJevDraft()
                    probeState = ProbeState.UNTESTED
                    binding.textTestResult.visibility = View.GONE
                    renderOverview()
                }
            }
        }
        binding.switchExplore.isChecked = prefs.getBoolean(ModulePrefs.KEY_EXPLORE, false)
        binding.switchExplore.setOnCheckedChangeListener { _, value ->
            if (!syncingSwitches) {
                save(ModulePrefs.KEY_EXPLORE, value)
                Toast.makeText(this, "重新启动微信后生效", Toast.LENGTH_SHORT).show()
            }
        }
        binding.buttonDebug.setOnClickListener {
            val open = binding.debugPanel.visibility != View.VISIBLE
            binding.debugPanel.visibility = if (open) View.VISIBLE else View.GONE
            binding.buttonDebug.text = if (open) "收起详细排查信息" else "查看详细排查信息"
            if (open) binding.textLog.text = Diagnostics.collect(this)
        }
        binding.buttonProviderHelp.setOnClickListener {
            val open = binding.providerHelpPanel.visibility != View.VISIBLE
            binding.providerHelpPanel.visibility = if (open) View.VISIBLE else View.GONE
            binding.buttonProviderHelp.text = if (open) "收起 Key 获取方法" else "没有 Key？查看获取方法"
        }
        binding.buttonRefreshLog.setOnClickListener { refresh() }
        binding.buttonCopyLog.setOnClickListener { Diagnostics.copy(this) }
        binding.buttonExportLog.setOnClickListener { Diagnostics.export(this) }
        binding.buttonOpenSource.setOnClickListener { openHelp("https://github.com/YIRC99/yanwai") }
        binding.buttonCopyAuthor.setOnClickListener {
            runCatching {
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("作者微信号", "YIRC99"))
            }.onSuccess { Toast.makeText(this, "已复制微信号 YIRC99", Toast.LENGTH_SHORT).show() }
                .onFailure { Toast.makeText(this, "复制失败，请长按上方微信号手动复制", Toast.LENGTH_LONG).show() }
        }
        binding.buttonTestModel.setOnClickListener { testModel() }
        updateNotice = UpdateNotice(this, binding, uiScope, ::openHelp)
    }

    private fun save(key: String, value: Boolean) {
        if (!SettingsProvider.save(this) { putBoolean(key, value) }) {
            Toast.makeText(this, "保存失败，请重试", Toast.LENGTH_SHORT).show()
        }
        ModulePrefs.reload(force = true)
        refresh()
    }

    private fun rememberJevDraft() {
        modelDrafts.provider = selectedProvider
        modelDrafts.jev[selectedProvider] = ApiDraft(binding.inputApiBase.text.toString(),
            binding.inputApiKey.text.toString(), binding.inputApiModel.text.toString())
    }

    private fun showProvider() {
        bindingInputs = true
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        val draft = modelDrafts.jev[selectedProvider] ?: ApiDraft(
            prefs.getString("channel_${selectedProvider.id}_endpoint", selectedProvider.endpoint).orEmpty(),
            prefs.getString("channel_${selectedProvider.id}_key", "").orEmpty(),
            prefs.getString("channel_${selectedProvider.id}_model", selectedProvider.model).orEmpty())
        val custom = selectedProvider == JevProvider.CUSTOM
        binding.inputProvider.setText(selectedProvider.label, false)
        binding.inputApiBase.setText(if (custom) draft.endpoint else selectedProvider.endpoint)
        binding.inputApiModel.setText(if (custom) draft.model else selectedProvider.model)
        binding.inputApiKey.setText(draft.key)
        binding.layoutApiBase.isEnabled = custom
        binding.layoutApiBase.visibility = if (custom) View.VISIBLE else View.GONE
        binding.layoutApiBase.helperText = if (custom) "请填写完整 Jev 兼容接口地址，不会自动补路径。" else "已按渠道匹配，无需手动修改。"
        binding.layoutApiModel.visibility = if (custom) View.VISIBLE else View.GONE
        binding.textProviderGuide.text = selectedProvider.guide
        binding.buttonGetKey.visibility = if (selectedProvider.keyUrl == null) View.GONE else View.VISIBLE
        binding.layoutApiBase.error = null
        binding.layoutApiKey.error = null
        binding.layoutApiModel.error = null
        binding.textTestResult.visibility = View.GONE
        probeState = ProbeState.UNTESTED
        bindingInputs = false
        renderOverview()
    }

    private fun openHelp(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) }
        catch (_: android.content.ActivityNotFoundException) {
            Toast.makeText(this, "未找到浏览器，请先安装浏览器", Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveApiSettings(): Boolean {
        binding.layoutApiBase.error = null
        binding.layoutApiKey.error = null
        binding.layoutApiModel.error = null
        val endpoint = binding.inputApiBase.text?.toString().orEmpty()
        val key = binding.inputApiKey.text?.toString().orEmpty()
        val model = binding.inputApiModel.text?.toString().orEmpty()
        try { ApiSettings.fromInput(endpoint, "", selectedProvider.id) } catch (e: IllegalArgumentException) {
            binding.layoutApiBase.error = e.message
            binding.inputApiBase.requestFocus()
            return false
        }
        try { ApiSettings.fromInput(endpoint, "", selectedProvider.id, model) } catch (e: IllegalArgumentException) {
            binding.layoutApiModel.error = e.message
            binding.inputApiModel.requestFocus()
            return false
        }
        val settings = try { ApiSettings.fromInput(endpoint, key, selectedProvider.id, model) } catch (e: IllegalArgumentException) {
            binding.layoutApiKey.error = e.message
            binding.inputApiKey.requestFocus()
            return false
        }
        MoodLog.protect(settings.apiKey)
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        val values = ApiProfiles.valuesToSave(settings) { prefs.getString(it, null) }
        val saved = SettingsProvider.save(this) {
            values.forEach { (name, value) -> putString(name, value) }
        }
        if (!saved) {
            showResult("配置未保存\n请重试；若仍失败，可在「更多 → 运行日志」中导出日志。", StatusTone.ERROR)
            return false
        }
        bindingInputs = true
        binding.inputApiBase.setText(settings.endpoint)
        binding.inputApiModel.setText(settings.model)
        bindingInputs = false
        rememberJevDraft()
        binding.textTestResult.visibility = View.GONE
        ModulePrefs.reload(force = true)
        refresh()
        return true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        when {
            intent.getBooleanExtra("show_reply_environment", false) -> openPage(R.id.replyPanel)
            intent.getBooleanExtra(dev.jev.wechatmood.usage.BudgetNotifier.EXTRA_OPEN_USAGE, false) -> openPage(R.id.usagePanel)
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
        if (currentPage == R.id.replyPanel) roleManagerUi?.onShown()
        // Lifecycle dispatch finishes after onResume; cached notices also need RESUMED.
        binding.root.post {
            if (!isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                updateNotice.onResume()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        environmentUi.onStart()
        usageUi.show(currentPage == R.id.usagePanel)
        getSharedPreferences(SettingsProvider.RUNTIME_FILE, MODE_PRIVATE).registerOnSharedPreferenceChangeListener(stateListener)
        getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE).registerOnSharedPreferenceChangeListener(stateListener)
        dev.jev.wechatmood.todo.TodoStorage.prefs(this).registerOnSharedPreferenceChangeListener(stateListener)
    }

    override fun onStop() {
        environmentUi.onStop()
        usageUi.show(false)
        binding.root.removeCallbacks(refreshAfterSettings)
        getSharedPreferences(SettingsProvider.RUNTIME_FILE, MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(stateListener)
        getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(stateListener)
        dev.jev.wechatmood.todo.TodoStorage.prefs(this).unregisterOnSharedPreferenceChangeListener(stateListener)
        super.onStop()
    }

    private fun refresh() {
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        syncingSwitches = true
        binding.switchExplore.isChecked = prefs.getBoolean(ModulePrefs.KEY_EXPLORE, false)
        syncingSwitches = false
        val wechat = runCatching {
            @Suppress("DEPRECATION")
            "微信 ${packageManager.getPackageInfo("com.tencent.mm", 0).versionName}"
        }.getOrDefault("未检测到微信")
        val runtime = getSharedPreferences(SettingsProvider.RUNTIME_FILE, MODE_PRIVATE)
        val last = runtime.getLong("last_seen", 0)
        binding.textFrameworkStatus.text = if (last == 0L) wechat else {
            val recordedAt = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(last))
            "$wechat · 上次记录 $recordedAt"
        }
        val host = SetupPresenter.resolve(false, false, ProbeState.UNTESTED, last, System.currentTimeMillis())
        binding.textHostBadge.text = host.hostLabel
        tintStatus(binding.textHostBadge, host.hostTone)
        val pendingTodos = dev.jev.wechatmood.todo.TodoStorage.pendingCount(this)
        binding.todoBadge.visibility = if (pendingTodos > 0) View.VISIBLE else View.GONE
        if (pendingTodos > 0) binding.todoBadge.text = "$pendingTodos 待确认"
        if (currentPage == R.id.logsPanel) refreshLogs()
        renderOverview()
    }

    private fun refreshLogs() {
        recentLogs.show(MoodLog.read())
        if (binding.debugPanel.visibility == View.VISIBLE) binding.textLog.text = Diagnostics.collect(this)
    }

    private fun testModel() {
        if (probeState == ProbeState.CHECKING) return
        // 只校验表单，不先落盘：检测失败不该覆盖原来能用的配置。
        val testedSettings = try {
            ApiSettings.fromInput(binding.inputApiBase.text?.toString().orEmpty(),
                binding.inputApiKey.text?.toString().orEmpty(), selectedProvider.id,
                binding.inputApiModel.text?.toString().orEmpty())
        } catch (error: IllegalArgumentException) {
            binding.layoutApiKey.error = error.message
            binding.inputApiKey.requestFocus()
            return
        }
        if (testedSettings.apiKey.isBlank()) {
            binding.layoutApiKey.error = "请先填写 API Key"
            binding.inputApiKey.requestFocus()
            return
        }
        binding.buttonTestModel.isEnabled = false
        binding.layoutProvider.isEnabled = false
        binding.layoutApiBase.isEnabled = false
        binding.layoutApiKey.isEnabled = false
        binding.layoutApiModel.isEnabled = false
        binding.buttonTestModel.text = "正在检测…"
        probeState = ProbeState.CHECKING
        binding.progressModel.visibility = View.VISIBLE
        showResult("正在使用示例消息检测\n不会读取你的微信聊天，请稍等。", StatusTone.NEUTRAL)
        renderOverview()
        uiScope.launch {
            try {
                // Test this connector only, even if the user has an unsaved route change.
                val sample = dev.jev.wechatmood.core.AnalysisInput("这还差不多。", "sample", listOf(
                    dev.jev.wechatmood.core.ContextMessage("对方", "你是不是忘了周末吃饭的事？"),
                    dev.jev.wechatmood.core.ContextMessage("我", "记得，这次我来安排，明天把餐厅和时间告诉你。")))
                val client = JevHttpClient()
                val mood = ChatAnalysis.analyzeSuspending(sample, testedSettings.model,
                    { payload -> client.exchangeSuspending(payload, testedSettings) })
                if (!sameJevSettings(testedSettings)) {
                    return@launch
                }
                probeState = ProbeState.PASSED
                // 只有检测通过才落盘，避免把刚好能用的旧配置换掉。
                val saved = saveApiSettings()
                if (saved) markProbePassed(testedSettings)
                showResult(if (saved) "JEV 检测通过\n${mood.detail}\n\n配置已保存。仅验证 JEV 连接；微信模块状态见首页。"
                else "检测通过，但保存配置失败，请重试。", if (saved) StatusTone.SUCCESS else StatusTone.WARNING)
                MoodLog.i("模型连接检测成功")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!sameJevSettings(testedSettings)) {
                    return@launch
                }
                probeState = ProbeState.FAILED
                showResult("检测失败\n${e.message}\n\n修正配置或检查网络后，点击「重试连接检测」。", StatusTone.ERROR)
                MoodLog.e("模型连接检测失败：${e.message}")
            } finally {
                if (!sameJevSettings(testedSettings)) {
                    probeState = ProbeState.UNTESTED
                    showResult("配置已变化，请重新检测。", StatusTone.WARNING)
                }
                binding.buttonTestModel.isEnabled = true
                binding.layoutProvider.isEnabled = true
                binding.layoutApiBase.isEnabled = selectedProvider == JevProvider.CUSTOM
                binding.layoutApiKey.isEnabled = true
                binding.layoutApiModel.isEnabled = true
                binding.buttonTestModel.text = if (probeState == ProbeState.FAILED) "重试连接检测" else "重新检测 JEV"
                binding.progressModel.visibility = View.GONE
                refresh()
            }
        }
    }

    private fun probeFingerprint(settings: ApiSettings): String =
        listOf(settings.provider.id, settings.endpoint, settings.model,
            settings.apiKey.hashCode().toString()).joinToString("|")

    /** 记住「这套配置检测通过过」，重开 App 不再退回待检测。 */
    private fun markProbePassed(settings: ApiSettings) {
        getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE).edit()
            .putString("probe_passed_for", probeFingerprint(settings))
            .putLong("probe_passed_at", System.currentTimeMillis())
            .apply()
    }

    private fun restoreProbeState() {
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        val saved = prefs.getString("probe_passed_for", null) ?: return
        val current = runCatching {
            ApiSettings.fromInput(prefs.getString(ModulePrefs.KEY_API_BASE, ApiSettings.DEFAULT_ENDPOINT).orEmpty(),
                prefs.getString(ModulePrefs.KEY_API_KEY, "").orEmpty(),
                prefs.getString(ModulePrefs.KEY_API_PROVIDER, null),
                prefs.getString(ModulePrefs.KEY_API_MODEL, "").orEmpty())
        }.getOrNull() ?: return
        if (saved == probeFingerprint(current)) probeState = ProbeState.PASSED
    }

    private fun sameJevSettings(tested: ApiSettings): Boolean {
        // 检测时配置可能还没落盘，按当前表单比较。
        val current = runCatching {
            ApiSettings.fromInput(binding.inputApiBase.text?.toString().orEmpty(),
                binding.inputApiKey.text?.toString().orEmpty(), selectedProvider.id,
                binding.inputApiModel.text?.toString().orEmpty())
        }.getOrNull() ?: return false
        return current.endpoint == tested.endpoint && current.apiKey == tested.apiKey &&
            current.model == tested.model && current.provider == tested.provider
    }

    private fun draftDirty(): Boolean {
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        val draft = runCatching { ApiSettings.fromInput(binding.inputApiBase.text.toString(),
            binding.inputApiKey.text.toString(), selectedProvider.id, binding.inputApiModel.text.toString()) }.getOrNull() ?: return true
        val saved = runCatching { ApiSettings.fromInput(prefs.getString(ModulePrefs.KEY_API_BASE, ApiSettings.DEFAULT_ENDPOINT).orEmpty(),
            prefs.getString(ModulePrefs.KEY_API_KEY, "").orEmpty(), prefs.getString(ModulePrefs.KEY_API_PROVIDER, null),
            prefs.getString(ModulePrefs.KEY_API_MODEL, "").orEmpty()) }.getOrNull() ?: return true
        return draft.endpoint != saved.endpoint || draft.apiKey != saved.apiKey || draft.model != saved.model || draft.provider != saved.provider
    }

    private fun renderOverview() {
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        intentSettingsUi?.setJevChecking(probeState == ProbeState.CHECKING)
        val dirty = draftDirty()
        val hasKey = !prefs.getString(ModulePrefs.KEY_API_KEY, "").isNullOrBlank()
        val state = SetupPresenter.resolve(hasKey, dirty, probeState, 0, System.currentTimeMillis())
        binding.textModelStatus.text = state.modelLabel
        tintStatus(binding.textModelStatus, state.modelTone)
        if (probeState == ProbeState.CHECKING) SettingsStatus.show(binding.textModelStatus, "正在检测", R.color.status_info)
        SettingsStatus.showAction(binding.buttonTestModel, "", when (probeState) {
            ProbeState.PASSED -> R.color.status_success
            ProbeState.FAILED -> R.color.status_error
            ProbeState.CHECKING -> R.color.status_info
            ProbeState.UNTESTED -> R.color.status_neutral
        })
        val reply = ModulePrefs.replySettings()
        binding.replySummary.text = if (reply.isConfigured) reply.model else "尚未连接 · 点此配置"
        binding.replySummary.setTextColor(androidx.core.content.ContextCompat.getColor(this,
            if (reply.isConfigured) R.color.text_secondary else R.color.status_warning))
        binding.buttonTestModel.text = when (probeState) {
            ProbeState.CHECKING -> "正在检测…"
            ProbeState.FAILED -> "连接失败 · 点击重试"
            ProbeState.PASSED -> "连接成功 · 重新检测"
            ProbeState.UNTESTED -> "保存并检测 JEV"
        }
    }

    private fun bindNavigation() {
        binding.navigation.setOnItemSelectedListener { item ->
            val root = if (item.itemId == R.id.tabAbout) R.id.aboutPanel else R.id.homePanel
            if (currentPage != root) {
                rememberPosition()
                pageStack.clear()
                pageStack.add(root)
                renderPage(forward = root == R.id.aboutPanel)
            }
            true
        }
        listOf(
            binding.entryAnalysis to R.id.emotionPanel,
            binding.entryReply to R.id.replyPanel,
            binding.entryDisplay to R.id.displayPanel,
            binding.entryGuide to R.id.setupGuidePanel,
            binding.buttonSetupGuide to R.id.setupGuidePanel,
            binding.replyHelp to R.id.setupGuidePanel,
            binding.entryLogs to R.id.logsPanel,
            binding.entryUsage to R.id.usagePanel,
            binding.entryUpdates to R.id.updatesPanel,
            binding.entryContact to R.id.contactPanel,
            binding.entrySource to R.id.sourcePanel,
            binding.intentSettings.openModelSettings to R.id.analysisModelPanel,
            binding.openModels to R.id.modelSettingsPanel,
            binding.openAnalysisModel to R.id.analysisModelPanel,
            binding.analysisOptions.configureReply to R.id.replyModelPanel,
            binding.openReplyModel to R.id.replyModelPanel,
            binding.openReplyModelShortcut to R.id.replyModelPanel,
            binding.intentSettings.openDisplay to R.id.displayPanel
        ).forEach { (entry, destination) ->
            entry.setOnClickListener { openPage(destination) }
        }
        val maxWidth = (600 * resources.displayMetrics.density).toInt()
        binding.pageScroll.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val width = (right - left).coerceAtMost(maxWidth)
            if (width > 0 && binding.pageColumn.layoutParams.width != width) {
                binding.pageColumn.layoutParams = binding.pageColumn.layoutParams.apply { this.width = width }
            }
        }
    }

    private fun rememberPosition() {
        pagePositions[currentPage] = binding.pageScroll.scrollY
    }

    private fun openPage(id: Int) {
        if (id == currentPage) return
        rememberPosition()
        pageStack.add(id)
        pagePositions.remove(id)
        renderPage(forward = true)
    }

    private fun restoreNavigation(state: Bundle?) {
        val panels = binding.pageColumn.children.map { it.id }.toSet()
        val saved = state?.getIntArray("page_stack")
        if (saved != null && saved.isNotEmpty() && saved.all { it in panels } &&
            saved.first() in listOf(R.id.homePanel, R.id.aboutPanel)) {
            pageStack.clear()
            pageStack.addAll(saved.toList())
            val positions = state.getIntArray("page_offsets")
            if (positions?.size == saved.size) {
                saved.forEachIndexed { i, id -> pagePositions[id] = positions[i] }
            }
        } else if (intent.getBooleanExtra("reply_tab", false) || intent.getBooleanExtra("show_reply_environment", false)) {
            pageStack.add(R.id.replyPanel)
        } else if (intent.getBooleanExtra(dev.jev.wechatmood.usage.BudgetNotifier.EXTRA_OPEN_USAGE, false)) {
            pageStack.add(R.id.usagePanel)
        }
        val rootItem = if (pageStack.first() == R.id.aboutPanel) R.id.tabAbout else R.id.tabHome
        binding.navigation.menu.findItem(rootItem).isChecked = true
        renderPage()
    }

    private fun renderPage(forward: Boolean? = null) {
        val id = currentPage
        environmentUi.onPage(id == R.id.replyPanel)
        usageUi.show(id == R.id.usagePanel && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        currentFocus?.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(binding.root.windowToken, 0)
        binding.pageColumn.children.forEach { panel ->
            panel.visibility = if (panel.id == id) View.VISIBLE else View.GONE
        }
        if (forward != null) binding.pageColumn.animatePageEntry(forward)
        val atRoot = pageStack.size == 1
        backToHome.isEnabled = !atRoot || id == R.id.aboutPanel
        binding.navigation.visibility = if (atRoot) View.VISIBLE else View.GONE
        binding.navigationDivider.visibility = if (atRoot) View.VISIBLE else View.GONE
        binding.toolbarMark.visibility = if (atRoot) View.VISIBLE else View.GONE
        binding.toolbar.title = if (atRoot) getString(R.string.app_title_version, BuildConfig.VERSION_NAME) else ""
        binding.toolbar.navigationIcon = if (atRoot) null else androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_back)
        binding.toolbar.navigationContentDescription = if (atRoot) null else "返回上一页"
        when (id) {
            R.id.emotionPanel, R.id.analysisModelPanel -> intentSettingsUi?.onShown()
            R.id.replyPanel -> roleManagerUi?.onShown()
            R.id.logsPanel -> refreshLogs()
        }
        binding.pageScroll.post {
            if (currentPage == id) {
                val targetY = pagePositions[id] ?: 0
                binding.pageScroll.scrollTo(0, targetY)
                updateSubpageToolbarTitle(targetY)
            }
        }
    }

    private fun updateSubpageToolbarTitle(scrollY: Int) {
        if (pageStack.size == 1) return
        val threshold = (38 * resources.displayMetrics.density).toInt()
        val desired = if (scrollY > threshold) pageTitleFor(currentPage) else ""
        if (binding.toolbar.title?.toString().orEmpty() != desired) {
            binding.toolbar.title = desired
        }
    }

    private fun pageTitleFor(id: Int): String = when (id) {
        R.id.emotionPanel -> "意图分析"
        R.id.replyPanel -> "帮忙回复"
        R.id.analysisModelPanel -> "分析模型"
        R.id.replyModelPanel -> "回复模型"
        R.id.modelSettingsPanel -> "模型配置"
        R.id.usagePanel -> "Token 用量"
        R.id.displayPanel -> "卡片显示"
        R.id.setupGuidePanel -> "使用指南"
        R.id.logsPanel -> "运行日志"
        R.id.updatesPanel -> "版本与更新"
        R.id.contactPanel -> "联系作者"
        R.id.sourcePanel -> "开源项目"
        else -> ""
    }

    private fun bindDisplaySettings() {
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        listOf(binding.inlineAnalysis to dev.jev.wechatmood.core.CardDisplaySettings.KEY_INLINE,
            binding.showIntent to dev.jev.wechatmood.core.CardDisplaySettings.KEY_INTENT,
            binding.showConcern to dev.jev.wechatmood.core.CardDisplaySettings.KEY_CONCERN,
            binding.showTone to dev.jev.wechatmood.core.CardDisplaySettings.KEY_TONE).forEach { (toggle, key) ->
            toggle.isChecked = prefs.getBoolean(key, true)
            fun updateDescription() {
                val description = if (toggle === binding.inlineAnalysis) {
                    if (toggle.isChecked) "消息下方" else "底部提示"
                } else if (toggle.isChecked) "显示" else "隐藏"
                ViewCompat.setStateDescription(toggle, description)
            }
            updateDescription()
            var restoring = false
            toggle.setOnCheckedChangeListener { _, enabled ->
                if (!restoring) {
                    val saved = SettingsProvider.save(this) { putBoolean(key, enabled) }
                    if (saved) ModulePrefs.reload(force = true) else {
                        restoring = true; toggle.isChecked = prefs.getBoolean(key, true); restoring = false
                    }
                    updateDescription()
                    SettingsStatus.show(binding.cardDisplayStatus,
                        if (saved) "已保存，返回聊天即可查看。" else "保存失败，请重试。",
                        if (saved) R.color.status_success else R.color.status_error)
                }
            }
        }
    }

    private fun tintStatus(view: TextView, tone: StatusTone) {
        val color = when (tone) {
            StatusTone.SUCCESS -> R.color.status_success
            StatusTone.WARNING -> R.color.status_warning
            StatusTone.ERROR -> R.color.status_error
            StatusTone.NEUTRAL -> R.color.status_neutral
        }
        SettingsStatus.show(view, view.text.toString(), color)
    }

    private fun showResult(message: String, tone: StatusTone) {
        binding.textTestResult.text = message
        binding.textTestResult.visibility = View.VISIBLE
        tintStatus(binding.textTestResult, tone)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        rememberPosition()
        outState.putIntArray("page_stack", pageStack.toIntArray())
        usageUi.save(outState)
        outState.putIntArray("page_offsets", pageStack.map { pagePositions[it] ?: 0 }.toIntArray())
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() { uiScope.cancel(); super.onDestroy() }
}


// Keep credentials in process memory while the window is recreated.
internal class SettingsModelDrafts : ViewModel() {
    val analysis = ModelConnectionDraftState()
    val reply = ModelConnectionDraftState()
    val jev = mutableMapOf<JevProvider, ApiDraft>()
    var provider: JevProvider? = null
}

internal class ApiDraft(val endpoint: String, val key: String, val model: String)
