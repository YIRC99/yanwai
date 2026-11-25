package dev.jev.wechatmood.hook

import dev.jev.wechatmood.voice.VoicePreparation
import dev.jev.wechatmood.voice.VoiceState

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.text.InputFilter
import android.text.InputType
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.*
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.ReplyIdentityBridge
import dev.jev.wechatmood.core.ReplyLimitBridge
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.*

/** Native widgets only: module resource IDs are not valid inside the host's resource table. */
class ReplyHostUi(private val activity: Activity, createAnalysisControl: () -> View) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val session = ReplySession()
    private val history = ReplyHistory.process
    private val plusEntry = ReplyPlusRow(activity, createAnalysisControl, ::editor) { open() }
    private var job: Job? = null
    private var historyJob: Job? = null
    private var openingJob: Job? = null
    private var ownerEpoch: String? = null
    private var drawerRolesRevision: Long? = null
    private var savingRoleWindow: Dialog? = null
    private var talker: String? = null
    private var dialog: Dialog? = null
    private var snapshot: ReplyContext? = null
    private var onChatBoundary: ((Long, Boolean) -> Unit)? = null
    private var invalidateRequest: (() -> Unit)? = null
    private var restoreDrawer: ((Long?) -> Boolean)? = null
    private val parkedChip = ReplyPreviewBubbles(activity)
    private var updateParked: (() -> Unit)? = null
    private val preview = ChatReplyPreview(activity, scope, ::editor)
    fun openCustom() = openDrawer(null, null, null, usePreview = false)

    // Android pauses the host while Yanwai obtains a foreground-only location fix.
    // Restore the drawer, never a generation/send action, after verifying the same owner.
    private class WeatherReturn(val activity: java.lang.ref.WeakReference<Activity>,
        val source: java.lang.ref.WeakReference<ReplyHostUi>, val talker: String, val account: String,
        val focusId: Long?, val image: String?, val generation: String)
    private companion object { var weatherReturn: WeatherReturn? = null }

    fun update(currentTalker: String?) {
        if (dialog != null && savingRoleWindow !== dialog && drawerRolesRevision != ModulePrefs.analysisSettings()?.rolesRevision) hide()
        if (talker != currentTalker || ownerEpoch?.let { it != ReplyDatabaseHistory.pendingAccountScope() } == true) {
            hide(); talker = currentTalker
        }
        if (currentTalker == null) return
        plusEntry.update(footer())
        if (dialog == null && ModulePrefs.analysisSettings()?.noticePreviews == true) preview.update(currentTalker, footer())
        else if (dialog == null) preview.clear()
        val returning = weatherReturn
        if (returning != null && returning.source.get() !== this) {
            weatherReturn = null
            if (returning.activity.get() === activity && returning.talker == currentTalker &&
                returning.generation == ModulePrefs.analysisSettings()?.generation) {
                openDrawer(returning.focusId, returning.image, returning.account)
            }
        }
        if (dialog != null) {
            if (!ModulePrefs.canGenerateReply &&
                (job?.isActive == true || historyJob?.isActive == true)) {
                job?.cancel(); historyJob?.cancel(); session.cancel(); invalidateRequest?.invoke()
            }
            updateNotice()
            updateParked?.invoke()
        }
    }
    private fun updateNotice() {
        val captured = snapshot ?: return
        val latest = MessageSniffer.replyBoundary() ?: return
        onChatBoundary?.invoke(latest, latest != captured.latestLoadedId && captured.messages.none { it.id == latest })
    }
    private var footerRef: java.lang.ref.WeakReference<View>? = null
    private var editorRef: java.lang.ref.WeakReference<EditText>? = null

    /**
     * 这两个查找原来每 tick、每次按键都从 decorView 起做一次最多 4000 节点的 DFS。
     * 底部栏和输入框在同一个聊天页里是稳定的，缓存后用 attach 状态校验即可。
     */
    private fun footer(): View? {
        footerRef?.get()?.takeIf { it.isAttachedToWindow && it.isShown }?.let { return it }
        val found = views(activity.window.decorView).singleOrNull {
            it.javaClass.name == "com.tencent.mm.pluginsdk.ui.chat.ChatFooter" && it.isShown
        }
        footerRef = found?.let { java.lang.ref.WeakReference(it) }
        return found
    }

    private fun editor(): EditText? {
        editorRef?.get()?.takeIf { it.isAttachedToWindow && it.isShown && it.isEnabled }?.let { return it }
        val found = footer()?.let { root ->
            views(root).filterIsInstance<EditText>().filter { it.isShown && it.isEnabled }.singleOrNull()
        }
        editorRef = found?.let { java.lang.ref.WeakReference(it) }
        return found
    }

    fun open(focusMessageId: Long? = null, imageDataUri: String? = null) =
        openDrawer(focusMessageId, imageDataUri, null)

    fun configurePreview() {
        val page = runCatching { MessageSniffer.replyContext(requireBottom = false) }.getOrNull()
        if (page == null || page.talker != talker || page.talker.endsWith("@chatroom")) { toast("请在联系人私聊中设置"); return }
        val epoch = ReplyDatabaseHistory.pendingAccountScope()
        fun current() = epoch == ReplyDatabaseHistory.pendingAccountScope() && page.talker == MessageSniffer.currentReplyTalker()
        scope.launch {
            try {
                val account = withContext(Dispatchers.IO) { ReplyDatabaseHistory.replyAccount(page) }
                val key = ReplyContactKey.of(account, page.talker) ?: error("暂未确认当前账号")
                val (name, enabled) = withContext(Dispatchers.IO) {
                    val label = ReplyDatabaseHistory.contactLabel(requireNotNull(account), page.talker)
                    val response = dev.jev.wechatmood.core.SettingsTransport.call(activity, "preview_status", key.value, null)
                    label to requireNotNull(response).getBoolean("enabled")
                }
                if (!current()) return@launch
                if (name.isNullOrBlank() && !enabled) { toast("未读到联系人备注，请设置微信备注后重试"); return@launch }
                AlertDialog.Builder(activity).setTitle(name ?: "当前联系人")
                    .setMessage(if (enabled) "已开启此联系人的通知回复预览。" else
                        "在聊天中会用对方最近一条文字自动起草，候选浮在右下角。开启通知使用权后，也可在打开聊天前起草。通知按备注匹配，请使用唯一备注。")
                    .setNegativeButton("返回", null).setPositiveButton(if (enabled) "关闭预览" else "开启预览") { _, _ ->
                        scope.launch {
                            try {
                                if (!current()) return@launch
                                val args = android.os.Bundle().apply { if (!enabled) putString("label", name) }
                                withContext(Dispatchers.IO) {
                                    check(ReplyDatabaseHistory.replyAccount(page) == account)
                                    checkNotNull(dev.jev.wechatmood.core.SettingsTransport.call(activity, "preview_set", key.value, args))
                                }
                                toast(if (enabled) "已关闭回复预览" else "已开启聊天悬浮预览")
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { toast("保存失败，请检查联系人备注是否唯一") }
                        }
                    }.show()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (current()) toast("无法读取预览设置，请稍后重试") }
        }
    }

    private fun openDrawer(focusMessageId: Long?, imageDataUri: String?, returningAccount: String?, usePreview: Boolean = true): Boolean {
        val selectedTalker = talker ?: return false
        if (MessageSniffer.currentReplyTalker() != selectedTalker) return false
        if (dialog?.isShowing == true || openingJob?.isActive == true) return true
        if (restoreDrawer?.invoke(focusMessageId) == true) return true
        dialog?.dismiss()
        val epoch = ReplyDatabaseHistory.pendingAccountScope()
        ownerEpoch = epoch
        val live = runCatching { MessageSniffer.replyContext(requireBottom = false, focusId = focusMessageId ?: 0) }.getOrElse {
            toast(it.message ?: "读取聊天失败"); return true
        }
        if (live.talker != selectedTalker) return false
        openingJob = scope.launch {
            try {
                // A cold host may not have finished connecting yet. Load before capturing ownership.
                if (!ModulePrefs.bridgeAvailable) withContext(Dispatchers.IO) { ModulePrefs.reload(force = true) }
                ensureActive()
                val generation = ModulePrefs.analysisSettings()?.generation
                val rolesRevision = ModulePrefs.analysisSettings()?.rolesRevision
                check(generation != null) { "设置尚未连接" }
                val account = withContext(Dispatchers.IO) { ReplyDatabaseHistory.replyAccount(live) }
                if (returningAccount != null && returningAccount != account) return@launch
                val owner = ReplyIdentityOwner(epoch, account, selectedTalker)
                if (!owner.isCurrent(ReplyDatabaseHistory.pendingAccountScope(), MessageSniffer.currentReplyTalker())) return@launch
                val saved = history.recall(selectedTalker, focusMessageId, owner.historyScope)
                if (usePreview && returningAccount == null && saved?.context?.latestLoadedId != live.latestLoadedId &&
                    (focusMessageId == null || focusMessageId == live.latestLoadedId)) {
                    val existing = try { preview.openExisting(live, account, footer()) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { false }
                    if (existing) return@launch
                }
                val identity = owner.key?.let { ReplyIdentityBridge.load(activity, it) } ?: ReplyIdentitySetting()
                val background = owner.key?.let { ReplyIdentityBridge.loadBackground(activity, it) } ?: ContactBackground()
                val preferredLimit = ReplyLimitBridge.load(activity, account)
                val continuing = saved?.let { it.suggestion.bubbles(it.selectedPart).size > 1 &&
                    (it.filledAt != null || it.continuedAt != null) } == true
                val refresh = if (returningAccount == null && account != null && !continuing) {
                    withContext(Dispatchers.IO) { MyVoiceBridge.weatherRefresh(activity) }
                } else null
                ensureActive()
                if (generation != ModulePrefs.analysisSettings()?.generation || rolesRevision != ModulePrefs.analysisSettings()?.rolesRevision) return@launch
                if (!owner.isCurrent(ReplyDatabaseHistory.pendingAccountScope(), MessageSniffer.currentReplyTalker())) return@launch
                val latestPage = MessageSniffer.replyContext(requireBottom = false)
                val latestAccount = withContext(Dispatchers.IO) { ReplyDatabaseHistory.replyAccount(latestPage) }
                if (generation != ModulePrefs.analysisSettings()?.generation || rolesRevision != ModulePrefs.analysisSettings()?.rolesRevision ||
                    !owner.isCurrent(ReplyDatabaseHistory.pendingAccountScope(), MessageSniffer.currentReplyTalker()) ||
                    !owner.acceptsAccount(latestAccount)) return@launch
                // All reads finish before the editor is created, so a late load cannot erase typed text.
                openResolved(focusMessageId, live, owner, identity, preferredLimit, background, imageDataUri)
                if (refresh != null && account != null && dialog?.isShowing == true && !activity.isFinishing &&
                    activity.window.decorView.windowVisibility == View.VISIBLE) {
                    val pending = WeatherReturn(java.lang.ref.WeakReference(activity), java.lang.ref.WeakReference(this@ReplyHostUi),
                        selectedTalker, account, focusMessageId, imageDataUri, generation)
                    weatherReturn = pending
                    try {
                        val options = if (android.os.Build.VERSION.SDK_INT >= 34) {
                            android.app.ActivityOptions.makeBasic().apply {
                                pendingIntentBackgroundActivityStartMode = android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                            }.toBundle()
                        } else null
                        activity.startIntentSender(refresh.intentSender, null, 0, 0, 0, options)
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            if (weatherReturn === pending) weatherReturn = null
                        }, 15_000L)
                    } catch (_: Exception) {
                        weatherReturn = null
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (error: Exception) {
                MoodLog.e("REPLY_SETTINGS_READ_FAILED", error)
                if (epoch == ReplyDatabaseHistory.pendingAccountScope() && talker == selectedTalker) {
                    // 不再弹「去开自启动」的对话框；本地已有回退，失败只记日志。
                    if (error is dev.jev.wechatmood.core.SettingsConnectionUnavailableException || !ModulePrefs.bridgeAvailable) {
                        dev.jev.wechatmood.core.MoodLog.w("REPLY_OPEN_WITHOUT_BRIDGE 未能连接言外")
                        // 首次使用没有可用快照时不能只写日志，否则用户点「帮我回」没有任何反应。
                        toast("未能连接言外设置，请打开言外主应用后重试")
                    } else toast("回复设置读取失败，请重试；长按分析开关可导出日志")
                }
            }
        }
        return true
    }

    private fun openResolved(focusMessageId: Long?, live: ReplyContext, owner: ReplyIdentityOwner,
        identity: ReplyIdentitySetting, preferredLimit: Int, contactBackground: ContactBackground,
        imageDataUri: String? = null): Boolean {
        val selectedTalker = owner.talker
        val generation = ModulePrefs.analysisSettings()?.generation
        var rolesRevision = ModulePrefs.analysisSettings()?.rolesRevision
        val remembered = history.recall(selectedTalker, focusMessageId, owner.historyScope)
        val group = selectedTalker.endsWith("@chatroom")
        val composition = ReplyComposition(remembered, if (group) ReplyIdentitySetting(
            remembered?.relationship ?: ReplyRelationship.UNSPECIFIED, remembered?.customRelationship.orEmpty()) else identity,
            preferredLimit, contactBackground)
        var selectedIdentity = identity
        val reference = ReplyHistorySelection(selectedTalker, remembered?.context?.takeIf { it.requestedMessages == preferredLimit })
        // Reopening saved content must not depend on scrolling to the latest message or text input mode.
        val captured = (remembered?.context ?: live).let { ctx ->
            if (imageDataUri != null && ctx.targetImageDataUri == null) ctx.copy(targetImageDataUri = imageDataUri) else ctx
        }
        if (captured.talker != selectedTalker) return false
        val initialEditor = editor()
        if (remembered == null && initialEditor == null) { toast("请先切换到文字输入"); return true }
        if (initialEditor != null) composition.resumeBubbles(live, initialEditor.text.toString())
        val focusId = remembered?.focusMessageId ?: focusMessageId
        snapshot = reference.context?.let { page ->
            composition.result?.continuedAt?.let { page.copy(latestLoadedId = it) } ?: page
        }
        initialEditor?.let { (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(it.windowToken, 0) }
        val theme = ReplyTheme(activity)
        fun dp(value: Int) = theme.dp(value)
        fun action(text: String, primary: Boolean = false, quiet: Boolean = false, click: () -> Unit = {}) =
            theme.action(text, primary, quiet) {
                runCatching(click).onFailure { MoodLog.w("REPLY_UI_FAILED ${it.javaClass.simpleName}"); toast("操作失败，请重试") }
            }
        fun line() = View(activity).apply { setBackgroundColor(theme.border) }
        preview.clear()
        val drawerState = ReplyDrawerState(composition)
        val window = object : Dialog(activity) {
            override fun cancel() {
                if (drawerState.parkIfWorking(job?.isActive == true || historyJob?.isActive == true)) {
                    hide()
                    updateParked?.invoke()
                } else super.cancel()
            }
        }
        dialog = window
        drawerRolesRevision = rolesRevision
        fun ownsDrawer() = window === dialog && generation == ModulePrefs.analysisSettings()?.generation &&
            rolesRevision == ModulePrefs.analysisSettings()?.rolesRevision &&
            owner.isCurrent(ReplyDatabaseHistory.pendingAccountScope(), MessageSniffer.currentReplyTalker())
        restoreDrawer = { requested ->
            val matches = drawerState.restore(ownsDrawer(), requested == null || requested == focusMessageId || requested == snapshot?.focusMessageId)
            if (matches) { parkedChip.clear(); window.show() }
            matches
        }
        var detailDialog: AlertDialog? = null
        fun showDetail(title: String, text: String) {
            if (!ownsDrawer()) return
            detailDialog?.dismiss()
            val details = AlertDialog.Builder(activity).setTitle(title).setMessage(text)
                .setPositiveButton("关闭", null).create()
            detailDialog = details
            details.setOnDismissListener { if (detailDialog === details) detailDialog = null }
            details.show()
        }
        fun showEvidence(context: ReplyContext) = showDetail("本次参考的聊天", evidenceText(context))
        fun remember() {
            if (ownsDrawer()) composition.result?.let { history.remember(it, owner.historyScope) }
        }
        suspend fun verifyAccount(): Boolean {
            if (!ownsDrawer()) return false
            val currentPage = runCatching { MessageSniffer.replyContext(requireBottom = false) }.getOrNull() ?: return false
            val account = withContext(Dispatchers.IO) { ReplyDatabaseHistory.replyAccount(currentPage) }
            return ownsDrawer() && owner.acceptsAccount(account)
        }
        fun fitWindow() {
            window.window?.setLayout(-1, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val body = object : LinearLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val available = activity.window.decorView.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels
                val windowLimit = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED)
                    available else View.MeasureSpec.getSize(heightMeasureSpec)
                // AT_MOST lets short content shrink. A wrap-content weighted scroll region absorbs
                // overflow while the heading and copy action remain outside the scrolling area.
                val limit = ReplyDrawerSizing.height(available, windowLimit)
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST))
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(9), dp(18), dp(28))
            background = theme.shape(theme.surface, 0).apply {
                val top = dp(20).toFloat()
                cornerRadii = floatArrayOf(top, top, top, top, 0f, 0f, 0f, 0f)
            }
            elevation = dp(12).toFloat()
            isFocusableInTouchMode = true
        }
        body.addView(View(activity).apply { background = theme.shape(theme.border, 2) },
            LinearLayout.LayoutParams(dp(32), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(6) })
        val drawer = ReplyDrawerViews(activity, theme)
        val heading = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        heading.addView(theme.label("帮忙回复", 21f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        val headerAction = action("更多", quiet = true)
        heading.addView(headerAction)
        heading.addView(action("×", quiet = true) { window.cancel() }.apply {
            textSize = 24f
            setTextColor(theme.ink)
            contentDescription = "关闭回复面板"
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        body.addView(heading)
        val progress = ReplyLoadingView(activity, theme)
        body.addView(progress, LinearLayout.LayoutParams(-1, -2))
        val scroll = ScrollView(activity).apply { isFillViewport = false; clipToPadding = false }
        val results = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val form = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        results.addView(form)
        val modes = drawer.Modes()
        form.addView(modes, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); bottomMargin = dp(8) })
        var roleExpanded = composition.relationship == ReplyRelationship.OTHER && composition.customRelationship.isBlank()
        val rolePicker = drawer.Selector("角色")
        val historyPicker = drawer.Selector("聊天记录")
        var busy = false
        form.addView(rolePicker)
        val roleEditor = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        form.addView(roleEditor)
        val customRole = EditText(activity).apply {
            hint = "填写对方名称或身份，如：小林、前同事"
            contentDescription = "自定义对方身份，最多 ${ReplyRelationship.MAX_CUSTOM_LENGTH} 字"
            textSize = 14f; setTextColor(theme.ink); setHintTextColor(theme.muted)
            inputType = InputType.TYPE_CLASS_TEXT; setSingleLine(true); minHeight = dp(48)
            filters = arrayOf(InputFilter.LengthFilter(ReplyRelationship.MAX_CUSTOM_LENGTH)); isSaveEnabled = false
            setPadding(dp(10), dp(10), dp(10), dp(10)); background = theme.shape(theme.card, 12, theme.border)
            setText(composition.customRelationship)
            visibility = if (composition.relationship == ReplyRelationship.OTHER) View.VISIBLE else View.GONE
            setOnFocusChangeListener { _, focused -> background = theme.shape(theme.card, 12, if (focused) theme.accent else theme.border) }
        }
        roleEditor.addView(customRole, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        val identityBackground = EditText(activity).apply {
            hint = "这个角色的经历、偏好或相处方式（选填）"
            textSize = 14f; setTextColor(theme.ink); setHintTextColor(theme.muted)
            gravity = Gravity.TOP or Gravity.START; minLines = 2; maxLines = 4
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            filters = arrayOf(InputFilter.LengthFilter(2000)); isSaveEnabled = false
            setPadding(dp(10), dp(10), dp(10), dp(10)); background = theme.shape(theme.card, 12, theme.border)
            setText(composition.background.text)
        }
        roleEditor.addView(identityBackground, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        val saveIdentityButton = action("保存角色")
        roleEditor.addView(saveIdentityButton, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.END })
        form.addView(line(), LinearLayout.LayoutParams(-1, 1))
        form.addView(historyPicker)
        val learnVoice = action("一键学习口吻")
        form.addView(learnVoice)
        val learnHint = theme.label("将此范围的双方对话发给 " + ModulePrefs.replySettings().model.ifBlank { "回复模型" }, 12f, theme.muted)
        form.addView(learnHint)
        form.addView(line(), LinearLayout.LayoutParams(-1, 1))
        val instructionToggle = drawer.Selector("补充要求")
        form.addView(instructionToggle)
        val instruction = EditText(activity).apply {
            visibility = View.GONE
            hint = "补充要求（可选）"
            contentDescription = "本次补充要求，可选"
            textSize = 15f
            setTextColor(theme.ink)
            setHintTextColor(theme.muted)
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 2
            maxLines = 4
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = theme.shape(theme.card, 10, theme.border)
            filters = arrayOf(InputFilter.LengthFilter(2000))
            isSaveEnabled = false
            setText(remembered?.direction.orEmpty())
            setOnFocusChangeListener { _, focused -> background = theme.shape(theme.card, 10, if (focused) theme.accent else theme.border) }
        }
        form.addView(instruction, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10); bottomMargin = dp(2) })
        fun setInstructionExpanded(expanded: Boolean) {
            if (!expanded && instruction.hasFocus()) {
                body.requestFocus()
                (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                    ?.hideSoftInputFromWindow(instruction.windowToken, 0)
            }
            instruction.visibility = if (expanded) View.VISIBLE else View.GONE
            instructionToggle.value.text = if (expanded) "收起" else instruction.text.toString().trim().ifEmpty { "展开" }
        }
        setInstructionExpanded(false)
        instructionToggle.setOnClickListener { setInstructionExpanded(instruction.visibility != View.VISIBLE) }
        val generateButton = action("生成回复", primary = true)
        val state = theme.label("", 12f, theme.muted).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(0, dp(6), 0, dp(6))
        }
        results.addView(state)
        // 流式：第一条候选先以可复制卡片出现，同时标明其余还在生成。
        val streamCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = theme.shape(theme.replySurface, 12)
            visibility = View.GONE
            isClickable = true; isFocusable = true
        }
        val streamTitle = theme.label("正在生成其余候选 · 点这条复制", 12f, theme.muted)
        val streamText = theme.label("", 16f, theme.ink).apply { setPadding(0, dp(4), 0, 0) }
        streamCard.addView(streamTitle)
        streamCard.addView(streamText)
        streamCard.setOnClickListener {
            if (!ownsDrawer()) return@setOnClickListener
            val text = streamText.text?.toString().orEmpty()
            if (text.isBlank()) return@setOnClickListener
            (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("言外回复建议", text))
            toast("已复制这一条")
        }
        results.addView(streamCard, results.indexOfChild(state) + 1)
        // 候选都很短，首条和其余通常只差几百毫秒；先等一会儿再显示，避免卡片闪一下。
        var streamPending: Runnable? = null
        fun showStream(text: String) {
            if (!ownsDrawer()) return
            streamText.text = text
            if (streamCard.visibility == View.VISIBLE || streamPending != null) return
            val reveal = Runnable {
                streamPending = null
                if (ownsDrawer()) streamCard.visibility = View.VISIBLE
            }
            streamPending = reveal
            streamCard.postDelayed(reveal, 700)
        }
        fun hideStream() {
            streamPending?.let { streamCard.removeCallbacks(it) }
            streamPending = null
            streamCard.visibility = View.GONE
        }
        val stale = action("有新消息 · 重新读取", quiet = true)
        stale.visibility = View.GONE
        var drawerBoundary = live.latestLoadedId
        results.addView(stale, LinearLayout.LayoutParams(-1, dp(48)).apply { bottomMargin = dp(8) })
        val suggestions = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        results.addView(suggestions)
        val outdated = theme.label("角色、背景或聊天范围已更改，请重新生成。", 13f, theme.muted)
        suggestions.addView(outdated)
        val topicTitle = theme.label("", 15f, bold = true).apply { setPadding(dp(4), dp(8), 0, dp(6)) }
        suggestions.addView(topicTitle)
        val parts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        suggestions.addView(parts)
        scroll.addView(results)
        body.addView(scroll, LinearLayout.LayoutParams(-1, -2, 1f))
        body.addView(generateButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        fun fillIntoEditor(text: String, replaceDraft: String? = null) {
            if (!ownsDrawer()) { window.dismiss(); return }
            val input = editor() ?: run { toast("请先切换到文字输入"); return }
            val previous = input.text?.toString().orEmpty()
            if (replaceDraft != null && replaceDraft != previous) { toast("输入框已变化，请重新选择"); return }
            val split = composition.bubbles.size > 1
            val boundary = if (split) MessageSniffer.replyBoundary() else null
            if (split && (boundary == null || boundary != composition.fillBoundary)) {
                toast("聊天有更新，请重新读取后再生成"); return
            }
            if (previous.isNotBlank() && previous != text && replaceDraft == null && (split || remembered?.filledAt != null)) {
                detailDialog?.dismiss()
                detailDialog = AlertDialog.Builder(activity).setTitle("换掉输入框里的草稿？")
                    .setMessage("原草稿会复制到剪贴板。")
                    .setNegativeButton("保留草稿", null)
                    .setPositiveButton("替换") { _, _ -> fillIntoEditor(text, previous) }.show()
                return
            }
            if (previous.isNotBlank() && previous != text) {
                (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("言外原草稿", previous))
            }
            input.setText(text)
            MyVoiceBridge.remember(activity, owner.account, selectedTalker, text)
            if (boundary != null) composition.markFilled(boundary)
            remember()
            input.setSelection(input.length())
            input.requestFocus()
            runCatching {
                (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                    ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }
            // 已经写进聊天框，抽屉直接收起，把屏幕还给用户自己改和发；不再弹提示。
            runCatching { window.dismiss() }
        }
        val fill = action("填入微信", primary = true) {
            if (composition.result?.filledAt != null && !editor()?.text.isNullOrEmpty()) window.dismiss()
            else composition.selectedText?.let { fillIntoEditor(it) }
        }
        val copy = action("复制") {
            if (ownsDrawer()) composition.selectedText?.let { text ->
                (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("言外回复建议", text))
                toast("已复制")
            }
        }
        val regenerate = action("重新生成")
        drawer.secondary(copy)
        drawer.secondary(regenerate)
        val footerActions = LinearLayout(activity).apply { setPadding(0, dp(12), 0, 0) }
        footerActions.addView(regenerate, LinearLayout.LayoutParams(0, -2, 1.15f).apply { marginEnd = dp(6) })
        footerActions.addView(copy, LinearLayout.LayoutParams(0, -2, .8f).apply { marginEnd = dp(6) })
        footerActions.addView(fill, LinearLayout.LayoutParams(0, -2, 1.15f))
        body.addView(footerActions)
        var failed = false
        var findingTopics = false
        var applyingRole = false
        var identitySaving = false
        fun hasUnsavedIdentityBackground() = !group && composition.relationship != ReplyRelationship.UNSPECIFIED &&
            (identityBackground.text.toString() != composition.background.text ||
                composition.relationship != selectedIdentity.relationship ||
                composition.activeCustomRelationship != selectedIdentity.relationship.customValue(selectedIdentity.customText))
        fun topicKey(current: ReplyContext, draft: String, date: String) = TopicKey(current.fingerprint, current.requestedMessages,
            composition.relationship, instruction.text.toString(), draft, date, composition.activeCustomRelationship)
        fun collapseEditors() {
            setInstructionExpanded(false)
            roleExpanded = false
            if (customRole.hasFocus() || identityBackground.hasFocus() || instruction.hasFocus()) {
                body.requestFocus()
                (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                    ?.hideSoftInputFromWindow(body.windowToken, 0)
            }
        }
        fun controls(generatingRequest: Boolean) {
            val generating = generatingRequest || applyingRole || identitySaving
            val reading = reference.loading
            val ready = reference.context
            busy = generating
            progress.showLoading(when {
                identitySaving -> "正在保存角色…"
                applyingRole -> "正在应用角色…"
                generating && findingTopics -> "正在准备 5 个新话题…"
                generating -> "正在根据 ${ready?.messages?.size ?: 0} 条消息生成回复…"
                reading -> "正在读取最近 ${composition.historyLimit} 条消息…"
                else -> null
            })
            val resultExists = composition.result != null
            val inResults = drawerState.showingResults
            val working = generating || reading
            val dirtyRole = hasUnsavedIdentityBackground()
            val canRequest = drawerState.canRequest(working, dirtyRole)
            form.visibility = if (inResults) View.GONE else View.VISIBLE
            suggestions.visibility = if (inResults) View.VISIBLE else View.GONE
            outdated.visibility = if (inResults && (!composition.canUse || dirtyRole)) View.VISIBLE else View.GONE
            generateButton.visibility = form.visibility
            footerActions.visibility = suggestions.visibility
            headerAction.visibility = if (resultExists) View.VISIBLE else View.GONE
            headerAction.text = if (inResults) "更多" else "查看上次建议"
            headerAction.isEnabled = !generating
            modes.update(drawerState.topicsMode, !generating)
            generateButton.isEnabled = canRequest
            generateButton.text = when {
                identitySaving -> "保存中…"
                applyingRole -> "应用中…"
                generating -> "生成中…"
                reading -> "读取中…"
                dirtyRole -> "请先保存角色"
                !composition.hasValidRelationship -> "请填写角色"
                !canGenerate() -> "配置回复模型"
                ready == null -> "重新读取聊天记录"
                failed -> "重试生成"
                drawerState.topicsMode -> "生成话题"
                else -> "生成回复"
            }
            generateButton.contentDescription = "${generateButton.text}，已读取 ${ready?.messages?.size ?: 0} 条消息"
            instruction.isEnabled = !generating
            instructionToggle.isEnabled = !generating
            rolePicker.isEnabled = !generating
            historyPicker.isEnabled = !generating
            stale.isEnabled = !generating
            rolePicker.value.text = if (composition.relationship == ReplyRelationship.UNSPECIFIED) "未指定"
                else composition.relationship.displayLabel(composition.customRelationship)
            rolePicker.contentDescription = "选择对方角色，当前${rolePicker.value.text}"
            historyPicker.value.text = "最近 ${composition.historyLimit} 条"
            historyPicker.contentDescription = "选择参考聊天记录，当前${historyPicker.value.text}"
            customRole.isEnabled = !generating
            customRole.visibility = if (composition.relationship == ReplyRelationship.OTHER) View.VISIBLE else View.GONE
            val editingIdentity = composition.relationship != ReplyRelationship.UNSPECIFIED && !group
            roleEditor.visibility = if (roleExpanded && (editingIdentity || composition.relationship == ReplyRelationship.OTHER)) View.VISIBLE else View.GONE
            identityBackground.visibility = if (editingIdentity) View.VISIBLE else View.GONE
            identityBackground.isEnabled = !generating
            saveIdentityButton.visibility = identityBackground.visibility
            saveIdentityButton.isEnabled = !generating && composition.hasValidRelationship
            saveIdentityButton.text = if (identitySaving) "保存中…" else "保存角色"
            regenerate.isEnabled = canRequest
            regenerate.text = if (composition.result?.topics == null) "重新生成" else "换个话题"
            val split = composition.bubbles.size > 1
            val returnToDraft = split && composition.result?.filledAt != null && !editor()?.text.isNullOrEmpty()
            val chatChanged = split && drawerBoundary != composition.fillBoundary
            fill.text = when {
                !split -> "填入微信"
                returnToDraft -> "返回草稿"
                chatChanged -> "聊天已更新"
                composition.selectedBubble < 0 -> "点选一条"
                composition.selectedText == null && composition.canUse -> "已发完"
                else -> "填入第 ${composition.selectedBubble + 1} 条"
            }
            copy.isEnabled = drawerState.canUse(working, dirtyRole) && composition.selectedText != null
            fill.isEnabled = copy.isEnabled && (returnToDraft || !chatChanged)
            copy.text = if (split) "复制此条" else "复制"
            state.visibility = if (state.text.isBlank()) View.GONE else View.VISIBLE
            if (window.isShowing) fitWindow()
        }
        onChatBoundary = { latest, changed ->
            stale.visibility = if (changed) View.VISIBLE else View.GONE
            if (drawerBoundary != latest) {
                drawerBoundary = latest
                controls(busy)
            }
        }
        fun scrollToTop() = scroll.post { if (ownsDrawer()) scroll.scrollTo(0, 0) }
        modes.reply.setOnClickListener { drawerState.topicsMode = false; failed = false; controls(false) }
        modes.topic.setOnClickListener { drawerState.topicsMode = true; failed = false; controls(false) }
        fun revealReply() {
            collapseEditors()
            drawerState.showResults()
            controls(false)
            scrollToTop()
        }
        fun renderParts() {
            parts.removeAllViews()
            val result = composition.result ?: return
            val batch = result.topics
            topicTitle.text = batch?.let { "${it.current.title} · ${it.shownCount}/${it.items.size}" }
            topicTitle.visibility = if (batch == null) View.GONE else View.VISIBLE
            val choices = result.suggestion.parts
            choices.indices.forEach { index ->
                if (index > 0) parts.addView(line(), LinearLayout.LayoutParams(-1, 1))
                parts.addView(drawer.candidate(result.suggestion.bubbles(index), index, choices.size,
                    composition.selectedPart == index, composition.selectedBubble) { bubble ->
                    if (!busy && ownsDrawer()) {
                        composition.select(index, bubble)
                        remember()
                        renderParts()
                        controls(false)
                    }
                }, LinearLayout.LayoutParams(-1, -2))
            }
        }
        var saveRevision = 0L
        fun saveIdentity() {
            if (group || !ownsDrawer()) return
            if (owner.key == null) { toast("账号或联系人尚未确认，本次身份不会保存"); return }
            val revision = ++saveRevision
            val value = ReplyIdentitySetting(composition.relationship, composition.customRelationship)
            // The immutable owner and original verified page remain attached even after closing/switching.
            ReplyIdentityBridge.save(activity, owner, value, { ReplyDatabaseHistory.replyAccount(live) }) { saved ->
                activity.runOnUiThread {
                    if (ownsDrawer() && revision == saveRevision && !saved) toast("身份保存失败，请重新选择后重试")
                }
            }
        }
        saveIdentityButton.setOnClickListener {
            if (!ownsDrawer() || busy || group) return@setOnClickListener
            if (!composition.hasValidRelationship) { customRole.requestFocus(); toast("请先填写对方身份"); return@setOnClickListener }
            if (owner.key == null) { toast("账号或联系人尚未确认，请重新打开后保存"); return@setOnClickListener }
            val identityValue = ReplyIdentitySetting(composition.relationship, composition.customRelationship,
                selectedIdentity.roleId, selectedIdentity.roleRevision)
            val backgroundText = identityBackground.text.toString()
            ++saveRevision
            savingRoleWindow = window
            identitySaving = true; controls(false)
            scope.launch {
                try {
                    check(verifyAccount()) { "当前聊天或账号已变化" }
                    val saved = ReplyIdentityBridge.saveRole(activity, owner, identityValue, backgroundText,
                        { ReplyDatabaseHistory.replyAccount(live) })
                    if (window === dialog && generation == ModulePrefs.analysisSettings()?.generation &&
                        owner.isCurrent(ReplyDatabaseHistory.pendingAccountScope(), MessageSniffer.currentReplyTalker())) {
                        rolesRevision = saved.catalogRevision
                        drawerRolesRevision = rolesRevision
                    }
                    if (ownsDrawer()) {
                        selectedIdentity = saved.identity
                        composition.background = saved.background
                        collapseEditors()
                        renderParts(); toast("角色和背景已保存")
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { if (ownsDrawer()) toast("身份或背景保存失败，请重试") }
                finally {
                    if (savingRoleWindow === window) savingRoleWindow = null
                    identitySaving = false
                    if (ownsDrawer()) controls(false) else if (window === dialog) hide()
                }
            }
        }
        identityBackground.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) { if (ownsDrawer()) controls(busy) }
        })
        customRole.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (applyingRole || !ownsDrawer()) return
                composition.customRelationship = s?.toString().orEmpty()
                failed = false; renderParts(); controls(busy)
            }
        })
        fun showRoleMenu(savedRoles: List<ReplyRole>, libraryAvailable: Boolean = true) {
            PopupMenu(activity, rolePicker).apply {
                // Persisted presets and custom roles share the app's catalog; never resurrect deleted presets.
                val choices = if (libraryAvailable) listOf(ReplyRelationship.UNSPECIFIED, ReplyRelationship.OTHER)
                    else ReplyRelationship.entries
                choices.forEach { relationship ->
                    menu.add(0, relationship.ordinal, relationship.ordinal, relationship.label).isChecked = relationship == composition.relationship
                }
                savedRoles.forEachIndexed { index, role -> menu.add(1, 1000 + index, 1000 + index, "角色库 · " + role.name) }
                if (composition.relationship != ReplyRelationship.UNSPECIFIED && (!group || composition.relationship == ReplyRelationship.OTHER)) {
                    val detail = if (group) "角色名称" else "角色背景"
                    menu.add(2, -2, 0, if (roleExpanded) "收起$detail" else "编辑$detail")
                }
                menu.setGroupCheckable(0, true, true)
                setOnMenuItemClickListener { item ->
                    if (item.groupId == 2) {
                        if (!busy && ownsDrawer()) {
                            if (roleExpanded) collapseEditors() else roleExpanded = true
                            controls(false)
                        }
                        return@setOnMenuItemClickListener true
                    }
                    if (item.groupId == 1) {
                        if (!busy && ownsDrawer() && !group) {
                            val selected = savedRoles[item.itemId - 1000]
                            applyingRole = true
                            job?.cancel(); session.cancel(); controls(true)
                            scope.launch {
                                try {
                                    if (!verifyAccount()) return@launch
                                    val applied = ReplyIdentityBridge.applyRole(activity, owner, selected, { ReplyDatabaseHistory.replyAccount(live) })
                                    if (!ownsDrawer()) return@launch
                                    selectedIdentity = applied.identity
                                    composition.relationship = applied.identity.relationship
                                    composition.customRelationship = applied.identity.customText
                                    composition.background = applied.background
                                    identityBackground.setText(applied.background.text)
                                    customRole.setText(applied.identity.customText)
                                    failed = false; renderParts()
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { if (ownsDrawer()) toast("角色应用失败，请重新选择") }
                                finally { applyingRole = false; if (ownsDrawer()) controls(false) }
                            }
                        }
                        return@setOnMenuItemClickListener true
                    }
                    if (!busy && ownsDrawer()) {
                        val wasEditingCustomRole = customRole.hasFocus()
                        composition.relationship = ReplyRelationship.entries[item.itemId]
                        selectedIdentity = ReplyIdentitySetting(composition.relationship)
                        composition.customRelationship = ""
                        composition.background = ContactBackground()
                        customRole.setText("")
                        identityBackground.setText("")
                        roleExpanded = composition.relationship == ReplyRelationship.OTHER
                        saveIdentity()
                        failed = false
                        renderParts(); controls(false)
                        val keyboard = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                        if (composition.relationship == ReplyRelationship.OTHER) {
                            customRole.requestFocus(); customRole.setSelection(customRole.text.length)
                            customRole.post { if (window === dialog && customRole.isShown && customRole.hasFocus())
                                keyboard?.showSoftInput(customRole, InputMethodManager.SHOW_IMPLICIT) }
                        } else if (wasEditingCustomRole) {
                            customRole.clearFocus(); body.requestFocus(); keyboard?.hideSoftInputFromWindow(customRole.windowToken, 0)
                        }
                    }
                    true
                }
            }.show()
        }
        var roleMenuLoading = false
        rolePicker.setOnClickListener {
            if (!roleMenuLoading && !busy && ownsDrawer()) {
                roleMenuLoading = true
                scope.launch {
                    try {
                        val saved = if (group || owner.key == null) emptyList() else ReplyIdentityBridge.roles(activity)
                        if (ownsDrawer() && !busy) showRoleMenu(saved, libraryAvailable = !group && owner.key != null)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { if (ownsDrawer()) { toast("角色库暂时不可用，请稍后重试"); showRoleMenu(emptyList()) } }
                    finally { roleMenuLoading = false }
                }
            }
        }
        invalidateRequest = { reference.cancel(); state.text = "请重新配置回复模型"; failed = true; controls(false) }
        fun prepareHistory(limit: Int) {
            if (busy) return
            if (!ownsDrawer()) { window.dismiss(); return }
            if (!canGenerate()) { configure(); return }
            historyJob?.cancel()
            NativeVoiceBridge.retryFailures()
            composition.historyLimit = limit
            val ticket = reference.begin(limit)
            snapshot = null; stale.visibility = View.GONE
            failed = false
            state.text = ""; state.setTextColor(theme.muted)
            renderParts(); controls(false)
            val loaded = runCatching { MessageSniffer.replyContext(requireBottom = false, focusId = focusMessageId ?: 0) }.getOrElse {
                reference.fail(ticket); state.text = it.message ?: "读取聊天失败，请重试"; controls(false); return
            }.let { it.copy(focusMessageId = focusMessageId ?: it.latestLoadedId,
                targetImageDataUri = imageDataUri ?: it.targetImageDataUri) }
            if (loaded.talker != selectedTalker) { reference.cancel(); window.dismiss(); return }
            historyJob = scope.launch {
                try {
                    if (!verifyAccount()) { window.dismiss(); return@launch }
                    val pending = ReplyDatabaseHistory.load(loaded, limit)
                    val voiceCount = pending.messages.count { it.voice != null }
                    var voiceIndex = 0
                    val current = VoicePreparation.reply(pending) { source ->
                        ensureActive()
                        state.text = "正在转写语音 ${++voiceIndex}/$voiceCount…"
                        NativeVoiceBridge.transcribe(source) {
                            ownsDrawer() && ModulePrefs.canGenerateReply && reference.isCurrent(ticket)
                        }
                    }
                    ensureActive()
                    if (!ownsDrawer() || !ModulePrefs.canGenerateReply) return@launch
                    if (!verifyAccount()) { window.dismiss(); return@launch }
                    if (current.messages.isEmpty() || current.messages.all { it.voiceState == VoiceState.FAILED }) {
                        if (current.targetMedia == null) {
                            reference.fail(ticket)
                            state.text = "尚无可用正文，语音可能未能转写，请在条数菜单中重试"
                            return@launch
                        }
                        state.text = "本轮目标是一张${current.targetMedia}，暂不识别内容，按上下文拟回复。"
                    }
                    if (!reference.complete(ticket, current, MessageSniffer.currentReplyTalker())) return@launch
                    snapshot = current
                    state.text = when {
                        current.messages.any { it.voiceState == VoiceState.FAILED } ->
                            "${current.messages.count { it.voiceState == VoiceState.FAILED }} 条语音未转写，可重新读取"
                        current.historyFailure != null -> "历史暂不可用，已读取页面 ${current.messages.size} 条"
                        current.messages.size < limit -> "已读取 ${current.messages.size} 条消息"
                        else -> ""
                    }
                    updateNotice()
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    if (reference.isCurrent(ticket) && ownsDrawer()) state.text = "历史读取失败，请重试"
                } finally {
                    if (reference.isCurrent(ticket) && ownsDrawer()) { reference.fail(ticket); controls(busy) }
                }
            }
        }
        var limitSaveRevision = 0L
        var limitDialog: AlertDialog? = null
        fun selectHistory(limit: Int) {
            if (busy || !ownsDrawer()) return
            composition.historyLimit = limit
            historyJob?.cancel()
            reference.cancel(); snapshot = null; stale.visibility = View.GONE
            failed = false; state.text = ""; renderParts(); controls(false)
            val revision = ++limitSaveRevision
            if (owner.account == null) toast("账号尚未确认，本次条数不会保存")
            else ReplyLimitBridge.save(activity, owner, limit, { ReplyDatabaseHistory.replyAccount(live) }) { saved ->
                activity.runOnUiThread {
                    if (ownsDrawer() && revision == limitSaveRevision && !saved) toast("条数保存失败，请重新选择后重试")
                }
            }
            prepareHistory(limit)
        }
        fun customHistory() {
            if (busy || !ownsDrawer()) return
            val input = EditText(activity).apply {
                // Numeric keyboard, but preserve pasted decimals/signs so validation rejects them,
                // rather than silently turning e.g. 1.5 into 15 through DigitsKeyListener.
                inputType = InputType.TYPE_CLASS_TEXT
                setRawInputType(InputType.TYPE_CLASS_NUMBER)
                setSingleLine(true); isSaveEnabled = false
                hint = "1～100"; contentDescription = "自定义参考消息条数，1 到 100"
                setText(composition.historyLimit.toString()); selectAll()
            }
            limitDialog?.dismiss()
            val chooser = AlertDialog.Builder(activity).setTitle("自定义参考条数")
                .setView(input).setNegativeButton("取消", null).setPositiveButton("确定", null).create()
            limitDialog = chooser
            chooser.setOnDismissListener { if (limitDialog === chooser) limitDialog = null }
            chooser.show()
            chooser.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!ownsDrawer() || busy) { chooser.dismiss(); return@setOnClickListener }
                val value = try { requireNotNull(ReplyHistoryLimit.parse(input.text.toString())) }
                    catch (error: IllegalArgumentException) { input.error = error.message; return@setOnClickListener }
                selectHistory(value)
                chooser.dismiss()
            }
            input.requestFocus()
            chooser.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        }
        historyPicker.setOnClickListener {
            PopupMenu(activity, historyPicker).apply {
                ReplyHistorySelection.OPTIONS.forEach { limit ->
                    menu.add(0, limit, limit, "最近 $limit 条消息").isChecked = limit == composition.historyLimit
                }
                menu.add(0, -1, 101, "自定义…").isChecked = composition.historyLimit !in ReplyHistorySelection.OPTIONS
                menu.setGroupCheckable(0, true, true)
                reference.context?.let { menu.add(1, 1, 102, "查看参考内容（${it.messages.size} 条）") }
                menu.add(1, 2, 103, "重新读取聊天记录")
                setOnMenuItemClickListener { item ->
                    if (ownsDrawer() && !busy) when {
                        item.groupId == 1 && item.itemId == 1 -> reference.context?.let(::showEvidence)
                        item.groupId == 1 && item.itemId == 2 -> prepareHistory(composition.historyLimit)
                        item.itemId == -1 -> customHistory()
                        else -> selectHistory(item.itemId)
                    }
                    true
                }
            }.show()
        }
        learnVoice.setOnClickListener {
            if (busy || !ownsDrawer()) return@setOnClickListener
            val account = owner.account ?: run { toast("账号尚未确认，请重新打开聊天"); return@setOnClickListener }
            val config = ModulePrefs.replySettings()
            if (!config.isConfigured) { configure(); return@setOnClickListener }
            val limit = composition.historyLimit
            learnVoice.isEnabled = false
            scope.launch {
                try {
                    val latest = MessageSniffer.replyBoundary()
                    val prepared = reference.context
                    if (!reference.loading && (prepared == null || prepared.requestedMessages != limit ||
                            (latest != null && latest != prepared.latestLoadedId && prepared.messages.none { it.id == latest }))) {
                        prepareHistory(limit)
                    }
                    if (reference.loading) {
                        learnVoice.text = "读取最近 " + limit + " 条消息…"
                        historyJob?.join()
                    }
                    if (!ownsDrawer() || composition.historyLimit != limit) return@launch
                    val page = reference.context
                    check(page != null && page.requestedMessages == limit) { "聊天读取未完成，请重试" }
                    check(verifyAccount()) { "聊天或账号已切换，请重新提交" }
                    learnVoice.text = "正在提交…"
                    withContext(Dispatchers.IO) { MyVoiceBridge.submit(activity, account, page, config) }
                    if (ownsDrawer()) toast("已提交 " + page.messages.size + " 条，到言外「我的口吻」查看学习记录")
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (ownsDrawer()) toast(e.message ?: "提交失败，请重试") }
                finally {
                    if (ownsDrawer()) { learnVoice.isEnabled = true; learnVoice.text = "一键学习口吻" }
                }
            }
        }
        fun generate(direction: String = "", findTopics: Boolean = false) {
            if (busy || reference.loading) return
            if (hasUnsavedIdentityBackground()) { toast("请先保存身份和背景"); return }
            if (!composition.hasValidRelationship) { customRole.requestFocus(); toast("请先填写对方身份"); return }
            if (!ownsDrawer()) { window.dismiss(); return }
            if (!canGenerate()) { configure(); return }
            val current = reference.context?.copy(background = composition.background) ?: run { prepareHistory(composition.historyLimit); return }
            val latest = MessageSniffer.replyBoundary()
            if (latest != null && latest != current.latestLoadedId && current.messages.none { it.id == latest }) {
                prepareHistory(composition.historyLimit); toast("聊天有更新，读取完成后再点生成"); return
            }
            val input = editor() ?: run { toast("请先切换到文字输入"); return }
            // Draft text supplies context until the user explicitly chooses 填入微信.
            val baselineDraft = input.text.toString()
            val relationship = composition.relationship
            val customRelationship = composition.activeCustomRelationship
            val notes = instruction.text.toString()
            val time = if (findTopics) TopicCalendar.current() else null
            val requestedTopicKey = time?.let { topicKey(current, baselineDraft, it.date) }
            if (requestedTopicKey != null && composition.nextTopic(requestedTopicKey)) {
                failed = false; state.text = ""
                renderParts(); revealReply(); remember(); return
            }
            job?.cancel()
            val config = ModulePrefs.replySettings()
            val ticket = session.begin(current.talker, current.fingerprint)
            val previous = if (composition.result?.topics == null) composition.previousText else ""
            val previousTopics = composition.result?.takeIf { composition.canUse }?.topics?.items.orEmpty()
            state.text = ""; state.setTextColor(theme.muted)
            failed = false; findingTopics = findTopics
            collapseEditors()
            (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(instruction.windowToken, 0)
            body.requestFocus()
            controls(true)
            job = scope.launch {
                try {
                    if (!verifyAccount()) { window.dismiss(); return@launch }
                    val memory = withContext(Dispatchers.IO) {
                        dev.jev.wechatmood.memory.HostMemory.reply(activity, owner.account, current)
                    }
                    val writingContext = if (findTopics) current else withContext(Dispatchers.IO) {
                        MyVoiceBridge.forReply(activity, owner.account, current)
                    }
                    val knowledge = withContext(Dispatchers.IO) {
                        ReplyKnowledge.loadFor(activity, relationship,
                            current.messages.joinToString("\n") { it.text } + "\n" + baselineDraft + "\n" + notes)
                    }
                    // Upload only the prepared evidence, after rechecking configuration, conversation and settings.
                    ensureActive()
                    if (!session.accepts(ticket, MessageSniffer.currentReplyTalker()) || !ownsDrawer() || !ModulePrefs.canGenerateReply || current.background != composition.background) return@launch
                    val beforeSend = ModulePrefs.replySettings()
                    if (beforeSend.endpoint != config.endpoint || beforeSend.model != config.model || beforeSend.apiKey != config.apiKey) {
                        state.text = "配置已改变，请重试"; return@launch
                    }
                    val client = ReplyHttpClient(memory = memory?.turn)
                    val topics = if (findTopics) client.findTopics(config, current, baselineDraft, notes, knowledge, relationship,
                        requireNotNull(time), previousTopics, customRelationship) else null
                    // 流式：第一条候选写完整就先显示在状态栏，不必等 3–5 条全部生成。
                    val suggestion = if (findTopics) null else client.generate(config, writingContext, baselineDraft, direction,
                        knowledge, previous, focusId, relationship, customRelationship) { partial ->
                        activity.runOnUiThread {
                            if (job?.isActive == true && ownsDrawer() &&
                                session.accepts(ticket, MessageSniffer.currentReplyTalker())) showStream(partial)
                        }
                    }
                    val activeConfig = ModulePrefs.replySettings()
                    if (!session.accepts(ticket, MessageSniffer.currentReplyTalker()) || !ownsDrawer() || !ModulePrefs.canGenerateReply) return@launch
                    if (!verifyAccount()) { window.dismiss(); return@launch }
                    if (activeConfig.endpoint != config.endpoint || activeConfig.model != config.model || activeConfig.apiKey != config.apiKey) {
                        state.text = "配置已改变，请重试"; return@launch
                    }
                    val accepted = if (topics != null) composition.acceptTopics(current, topics, requireNotNull(requestedTopicKey), focusId)
                        else composition.accept(current, requireNotNull(suggestion), notes, focusId, relationship, customRelationship)
                    if (!accepted) return@launch
                    snapshot = current
                    hideStream()
                    renderParts()
                    state.text = ""
                    revealReply()
                    remember(); updateNotice()
                    if (memory != null) withContext(NonCancellable + Dispatchers.IO) { memory.save() }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (session.accepts(ticket, MessageSniffer.currentReplyTalker()) && ownsDrawer()) {
                        failed = true
                        state.text = "${if (findTopics) "找话题" else "生成"}失败${if (composition.result == null) "" else " · 保留上次建议"}"
                        state.setTextColor(theme.error)
                        toast(e.message ?: "暂时无法生成，请重试")
                    }
                } finally {
                    hideStream()
                    if (session.accepts(ticket, talker) && ownsDrawer()) controls(false)
                }
            }
        }
        fun requestSuggestions(topics: Boolean, regenerate: Boolean = false) {
            val notes = instruction.text.toString()
            val direction = if (regenerate && !topics) notes.ifBlank { "换一种自然表达，不要重复上一组建议" } else notes
            generate(direction, findTopics = topics)
        }
        headerAction.setOnClickListener {
            if (busy || !ownsDrawer()) return@setOnClickListener
            if (!drawerState.showingResults) {
                revealReply()
                return@setOnClickListener
            }
            val result = composition.result ?: return@setOnClickListener
            PopupMenu(activity, headerAction).apply {
                menu.add(0, 1, 0, "调整要求")
                if (result.topics == null) menu.add(0, 2, 1, "更简短").isEnabled = fill.isEnabled
                menu.add(0, 3, 2, "查看参考消息")
                if (result.suggestion.reason.isNotBlank()) menu.add(0, 4, 3, "查看建议理由")
                menu.add(0, 5, 4, "位置与天气")
                setOnMenuItemClickListener { item ->
                    if (busy || !ownsDrawer()) return@setOnMenuItemClickListener false
                    when (item.itemId) {
                        1 -> { drawerState.edit(); controls(false); scrollToTop() }
                        2 -> generate(instruction.text.toString() + "\n保持原意，更简短一点")
                        3 -> showEvidence(result.context)
                        4 -> showDetail("建议理由", result.suggestion.reason)
                        5 -> openSettings(environment = true)
                    }
                    true
                }
            }.show()
        }
        generateButton.setOnClickListener { requestSuggestions(drawerState.topicsMode) }
        regenerate.setOnClickListener { requestSuggestions(composition.result?.topics != null, regenerate = true) }
        stale.setOnClickListener {
            drawerState.edit()
            prepareHistory(composition.historyLimit)
        }
        renderParts(); controls(false)
        updateParked = {
            val boundary = snapshot?.latestLoadedId ?: live.latestLoadedId
            if (drawerState.showParkedPreview && ownsDrawer() && MessageSniffer.replyBoundary() == boundary) {
                val result = composition.result
                val working = busy || reference.loading
                val options = if (working || failed || !composition.canUse || result == null || result.topics != null)
                    emptyList() else inlineReplyOptions(result.suggestion.parts.indices.map(result.suggestion::bubbles))
                val rows = when {
                    working -> emptyList()
                    failed -> listOf("回复生成失败 · 查看")
                    options.isEmpty() -> listOf("继续帮我回")
                    else -> options.map { it.text }
                }
                parkedChip.show(footer(), selectedTalker, boundary, rows, pick@{ index ->
                    if (!ownsDrawer() || MessageSniffer.replyBoundary() != boundary) return@pick
                    val option = options.getOrNull(index)
                    if (option == null) { open(focusMessageId); return@pick }
                    if (!editor()?.text.isNullOrEmpty()) { toast("请先处理输入框里的草稿"); return@pick }
                    composition.select(option.candidate)
                    fillIntoEditor(option.text)
                }, drawerState::dismissPreview)
            } else parkedChip.clear()
        }
        window.setContentView(body)
        window.setCanceledOnTouchOutside(true)
        window.setOnDismissListener {
            detailDialog?.dismiss()
            limitDialog?.dismiss()
            if (dialog !== window) return@setOnDismissListener
            parkedChip.clear(); updateParked = null
            remember(); job?.cancel(); historyJob?.cancel(); reference.cancel(); session.cancel()
            progress.showLoading(null)
            if (dialog === window) { dialog = null; restoreDrawer = null; onChatBoundary = null; snapshot = null; invalidateRequest = null }
        }
        window.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent); setGravity(Gravity.BOTTOM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND); setDimAmount(0.32f)
        }
        window.show()
        fitWindow()
        body.requestFocus(); updateNotice()
        if (reference.context == null && canGenerate()) prepareHistory(composition.historyLimit)
        return true
    }
    private fun canGenerate() = ModulePrefs.canGenerateReply
    private fun configure() {
        AlertDialog.Builder(activity).setTitle("先连接回复模型")
            .setMessage("打开言外「回复」，进入模型配置，保存回复模型后即可手动生成。")
            .setPositiveButton("去配置") { _, _ -> openSettings() }.setNegativeButton("稍后", null).show()
    }
    private fun contextSummary(context: ReplyContext): String {
        val first = context.messages.firstOrNull()?.time ?: 0
        val last = context.messages.lastOrNull()?.time ?: 0
        fun time(value: Long) = if (value <= 0) "时间未知" else java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(value))
        val voices = context.messages.count { it.voiceState == VoiceState.READY }
        val missing = context.messages.count { it.voiceState == VoiceState.FAILED }
        return "${time(first)} — ${time(last)} · 含 $voices 条语音转写${if (missing > 0) " · $missing 条转写失败" else ""}${if (context.trimmed) " · 已截取" else ""}" +
            (context.historyFailure?.let { "\n$it" } ?: "")
    }
    private fun evidenceText(context: ReplyContext): String {
        val source = if (context.source == ReplyContextSource.LOCAL_HISTORY) "本机聊天历史 · 选择最近 ${context.requestedMessages} 条，实际 ${context.messages.size} 条文字或语音"
            else "仅页面已加载片段 · 跳过 ${context.omittedMedia} 条其他媒体"
        return "$source\n${contextSummary(context)}\n\n" +
            context.messages.joinToString("\n\n") { "${it.speaker} · ${ReplyProtocol.formatTime(it.time)}${if (it.voice != null) " · 语音转写" else ""}\n${it.text}" }
    }
    private fun openSettings(environment: Boolean = false) = runCatching {
        activity.startActivity(Intent().setComponent(ComponentName("dev.jev.wechatmood", "dev.jev.wechatmood.MainActivity"))
            .putExtra("reply_tab", true).putExtra("show_reply_environment", environment))
    }.onFailure { toast("请从桌面打开言外，进入回复建议") }
    fun hide() {
        preview.clear()
        parkedChip.clear(); updateParked = null
        restoreDrawer = null
        plusEntry.clear()
        openingJob?.cancel(); ownerEpoch = null
        dialog?.dismiss(); job?.cancel(); historyJob?.cancel(); session.cancel()
        talker = null
    }
    fun dispose() { hide(); scope.cancel() }
    private fun views(root: View): List<View> = buildList {
        fun visit(v: View, depth: Int) {
            if (depth > 40 || size > 4000 || v.visibility != View.VISIBLE) return
            add(v); if (v is ViewGroup) for (i in 0 until v.childCount) visit(v.getChildAt(i), depth + 1)
        }
        visit(root, 0)
    }
    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
}
