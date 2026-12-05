package dev.jev.wechatmood.ui

import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.InputFilter
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import dev.jev.wechatmood.R
import dev.jev.wechatmood.databinding.ActivityMemoryBinding
import dev.jev.wechatmood.databinding.ConversationLearningHeaderBinding
import dev.jev.wechatmood.databinding.ConversationLearningRowBinding
import dev.jev.wechatmood.memory.ContactLearning
import dev.jev.wechatmood.memory.ConversationQueue
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.MemoryFact
import dev.jev.wechatmood.memory.MemoryStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

class MemoryActivity : AppCompatActivity(), SharedPreferences.OnSharedPreferenceChangeListener {
    companion object {
        const val SHOW_PROFILE = "show_contact_profile"
    }
    private val initialProfile by lazy { intent.getBooleanExtra(SHOW_PROFILE, false) }
    private var showProfile = false
    private val track get() = if (showProfile) LearningTrack.PROFILE else LearningTrack.STYLE
    private lateinit var ui: ActivityMemoryBinding
    private lateinit var header: ConversationLearningHeaderBinding
    private var allContacts = emptyList<MemoryStorage.Contact>()
    private var contacts = emptyList<MemoryStorage.Contact>()
    private var allFacts = emptyList<MemoryFact>()
    private var facts = emptyList<MemoryFact>()
    private var current: MemoryStorage.Contact? = null
    private var listPosition = 0
    private var listOffset = 0
    private var selected: String? = null
    private var displayedContact: String? = null
    private var displayed = false
    private var contactQuery = ""
    private var factQuery = ""
    private var syncingSearch = false
    private var syncingTrackToggle = false
    private var refresh: Job? = null
    private val dates = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    private val leaveContact = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            selected = null
            showProfile = initialProfile
            render()
        }
    }
    private val rows = object : BaseAdapter() {
        override fun getCount() = if (current == null) contacts.size else facts.size
        override fun getItem(position: Int): Any = if (current == null) contacts[position] else facts[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView?.let(ConversationLearningRowBinding::bind)
                ?: ConversationLearningRowBinding.inflate(layoutInflater, parent, false)
            row.card.clipToOutline = true
            row.initial.isVisible = current == null
            if (current == null) {
                row.topicBadge.isVisible = false
                val person = contacts[position]
                row.initial.text = person.label.take(person.label.offsetByCodePoints(0, 1))
                val warm = position % 2 == 1
                row.initial.backgroundTintList = ColorStateList.valueOf(getColor(if (warm) R.color.reply_surface else R.color.intent_surface))
                row.initial.setTextColor(getColor(if (warm) R.color.reply_ink else R.color.brand_primary))
                row.label.text = person.label
                val progress = person.status.ifBlank {
                    when {
                        person.pending > 0 -> "待整理 ${person.pending} 条"
                        person.hasSupplement -> "有待补充的回复"
                        !person.captureEnabled -> "记录已关闭"
                        showProfile -> "${person.book.facts.size} 条档案记录"
                        person.ownStyle.isNotBlank() -> "已整理口吻"
                        else -> "口吻待积累"
                    }
                }
                row.subtitle.text = "${if (person.group) "群聊" else "私聊"} · 账号 ${person.account} · $progress"
            } else {
                val fact = facts[position]
                row.topicBadge.isVisible = fact.topic.isNotBlank()
                row.topicBadge.text = fact.topic
                row.label.text = fact.text
                row.subtitle.text = dates.format(Date(fact.time)) + if (fact.manual) " · 已纠正" else ""
            }
            return row.root
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        ui = ActivityMemoryBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ViewCompat.setOnApplyWindowInsetsListener(ui.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        selected = state?.getString("contact")
        showProfile = state?.getBoolean("show_profile", initialProfile) ?: initialProfile
        onBackPressedDispatcher.addCallback(this, leaveContact)
        ui.back.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        header = ConversationLearningHeaderBinding.inflate(layoutInflater, ui.list, false)
        header.thresholdLabel.text = if (showProfile) "档案积累" else "口吻积累"
        bindThreshold()
        ui.list.setItemsCanFocus(true)
        ui.list.addHeaderView(header.root, null, true)
        ui.list.adapter = rows
        ui.searchInput.doAfterTextChanged { text ->
            if (syncingSearch) return@doAfterTextChanged
            val query = text?.toString().orEmpty()
            if (current == null) contactQuery = query else factQuery = query
            applyFilter(MemoryStorage.enabled(this))
        }
        ui.searchInput.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) {
                hideKeyboard()
                true
            } else false
        }
        header.trackToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (syncingTrackToggle || !isChecked) return@addOnButtonCheckedListener
            val wantProfile = checkedId == R.id.trackProfile
            if (wantProfile != showProfile) {
                hideKeyboard()
                showProfile = wantProfile
                render()
            }
        }
        header.enabledSwitch.setOnClickListener {
            val enable = !MemoryStorage.enabled(this)
            header.enabledSwitch.isChecked = !enable
            confirmGlobalAccumulation(enable)
        }
        header.enableGlobalCapture.setOnClickListener {
            confirmGlobalAccumulation(true)
        }
        ui.list.setOnItemClickListener { _, _, index, _ ->
            val position = index - ui.list.headerViewsCount
            if (position < 0) return@setOnItemClickListener
            val contact = current
            if (contact != null) facts.getOrNull(position)?.let { detail(contact, it) }
            else contacts.getOrNull(position)?.let {
                hideKeyboard()
                listPosition = ui.list.firstVisiblePosition
                listOffset = ui.list.getChildAt(0)?.top ?: 0
                selected = it.key
                factQuery = ""
                render()
            }
        }
        ui.rename.setOnClickListener {
            val contact = current
            if (contact == null) startActivity(android.content.Intent(this, MyVoiceActivity::class.java))
            else edit(if (contact.group) "群聊备注" else "联系人备注", contact.label, 64) { MemoryStorage.rename(this, contact.key, it) }
        }
        header.count.setOnClickListener { current?.let { PendingMessagesDialog.open(supportFragmentManager, it.key, track) } }
        header.contactCapture.setOnClickListener {
            val contact = current ?: return@setOnClickListener
            val enable = header.contactCapture.isChecked
            header.contactCapture.isEnabled = false
            change { MemoryStorage.setCapture(this, contact.key, enable) }
        }
        header.flush.setOnClickListener { current?.let { person -> change { ContactLearning.flush(this, person.key, track) } } }
        val editOwn = View.OnClickListener { current?.let { editStyle(it) } }
        header.editOwnStyle.setOnClickListener(editOwn)
        header.ownStyle.setOnClickListener(editOwn)
        header.deleteOwnStyle.setOnClickListener { current?.let { deleteStyle(it) } }
    }

    private fun confirmGlobalAccumulation(enable: Boolean) {
        MaterialAlertDialogBuilder(this)
            .setTitle(if (enable) "开启随聊天积累？" else "关闭随聊天积累？")
            .setMessage(if (enable) "开启后，在微信私聊或群聊页面看到的新消息会按「用户档案」和「口吻」分别计数整理。"
                else "待整理消息将清除，已有口吻和档案仍保留。")
            .setNegativeButton("取消", null).setPositiveButton(if (enable) "开启" else "关闭积累") { _, _ ->
                change {
                    MemoryStorage.enable(this, enable)
                    dev.jev.wechatmood.core.SettingsProvider.save(this) {}
                }
            }.show()
    }

    private var draggingThreshold = false

    private fun bindThreshold() {
        val slider = header.thresholdSlider
        slider.valueFrom = ConversationQueue.MIN_THRESHOLD.toFloat()
        slider.valueTo = ConversationQueue.MAX_THRESHOLD.toFloat()
        slider.stepSize = ConversationQueue.THRESHOLD_STEP.toFloat()
        slider.value = ContactLearning.threshold(this, track).toFloat()
        header.minThreshold.text = "${ConversationQueue.MIN_THRESHOLD} 条"
        header.maxThreshold.text = "${ConversationQueue.MAX_THRESHOLD} 条"
        header.thresholdValue.text = "${slider.value.toInt()} 条"
        slider.setLabelFormatter { "${it.toInt()} 条" }
        slider.addOnChangeListener { _, value, fromUser ->
            header.thresholdValue.text = "${value.toInt()} 条"
            if (fromUser && !draggingThreshold) {
                ContactLearning.setThreshold(this, value.toInt(), track)
                refreshThresholdUi(value.toInt())
            }
        }
        slider.addOnSliderTouchListener(object : com.google.android.material.slider.Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: com.google.android.material.slider.Slider) { draggingThreshold = true }
            override fun onStopTrackingTouch(slider: com.google.android.material.slider.Slider) {
                draggingThreshold = false
                ContactLearning.setThreshold(this@MemoryActivity, slider.value.toInt(), track)
                refreshThresholdUi(slider.value.toInt())
            }
        })
    }

    private fun hideKeyboard() {
        WindowCompat.getInsetsController(window, ui.root).hide(WindowInsetsCompat.Type.ime())
        ui.searchInput.clearFocus()
    }

    private fun refreshThresholdUi(threshold: Int) {
        val contact = current ?: return
        header.count.text = when {
            contact.pending == 0 && contact.hasSupplement -> "待整理 · 有待补充的回复"
            contact.pending <= threshold -> "待整理  ${contact.pending} / $threshold 条"
            else -> "待整理  ${contact.pending} 条"
        }
        header.progress.max = threshold
        header.progress.progress = contact.pending.coerceAtMost(threshold)
        if (MemoryStorage.enabled(this) && contact.status.isBlank() && contact.lastOrganized == 0L) {
            header.status.text = "满 $threshold 条自动整理"
        }
    }

    override fun onStart() {
        super.onStart()
        MemoryStorage.prefs(this).registerOnSharedPreferenceChangeListener(this)
        lifecycleScope.launch(Dispatchers.IO) {
            dev.jev.wechatmood.core.MyVoiceTasks.retireLegacyJobs(this@MemoryActivity)
            ContactLearning.resume(this@MemoryActivity)
        }
        render()
    }
    override fun onStop() {
        MemoryStorage.prefs(this).unregisterOnSharedPreferenceChangeListener(this)
        refresh?.cancel()
        super.onStop()
    }
    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putString("contact", selected)
        state.putBoolean("show_profile", showProfile)
    }
    override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) = render()

    private fun change(action: () -> Unit) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching(action) }
            if (result.isFailure) Toast.makeText(this@MemoryActivity, "保存失败，请重试", Toast.LENGTH_SHORT).show()
            render()
        }
    }

    private fun applyFilter(enabled: Boolean) {
        val contact = current
        contacts = if (contact == null) {
            FuzzyMatcher.filter(allContacts, contactQuery) { person ->
                listOf(
                    person.label,
                    person.rawName,
                    person.talker,
                    person.account,
                    if (person.group) "群聊" else "私聊",
                    if (showProfile) person.book.facts.values.joinToString(" ") { "${it.topic} ${it.text}" } else person.ownStyle,
                )
            }
        } else allContacts
        facts = if (contact != null && showProfile) {
            FuzzyMatcher.filter(allFacts, factQuery) { fact ->
                listOf(fact.topic, fact.text, fact.quote, fact.speaker)
            }
        } else emptyList()
        header.empty.isVisible = rows.count == 0 && header.listTitle.isVisible
        val activeQuery = if (contact == null) contactQuery else factQuery
        header.empty.text = when {
            activeQuery.isNotBlank() -> "没有找到匹配的内容"
            contact != null -> if (contact.group) "还没有整理出群成员的近况、打算、偏好或约定。" else "还没有整理出这位联系人的近况、打算、偏好或约定。"
            enabled -> "先打开微信私聊或群聊，再回到这里选择会话并开启记录。"
            else -> "开启随聊天积累，再打开微信私聊或群聊，即可在这里选择要记录的会话。"
        }
        rows.notifyDataSetChanged()
    }

    private fun render() {
        refresh?.cancel()
        refresh = lifecycleScope.launch {
            allContacts = withContext(Dispatchers.IO) { MemoryStorage.contacts(this@MemoryActivity, track) }
            val contact = allContacts.find { it.key == selected }
            current = contact
            if (contact == null) {
                selected = null
                showProfile = initialProfile
            }
            leaveContact.isEnabled = contact != null
            ui.title.text = contact?.label ?: if (showProfile) "用户档案" else "口吻"
            ui.rename.isVisible = contact != null || !showProfile
            ui.rename.text = if (contact == null) "通用口吻" else "改备注"
            val showSearch = contact == null || showProfile
            ui.searchLayout.isVisible = showSearch
            if (showSearch) {
                val targetQuery = if (contact == null) contactQuery else factQuery
                ui.searchInput.hint = if (contact == null) "搜索联系人或群聊" else "搜索档案记录"
                if (ui.searchInput.text?.toString().orEmpty() != targetQuery) {
                    syncingSearch = true
                    ui.searchInput.setText(targetQuery)
                    ui.searchInput.setSelection(targetQuery.length)
                    syncingSearch = false
                }
            }
            header.profile.isVisible = contact != null
            header.styles.isVisible = !showProfile
            header.settings.isVisible = contact == null
            header.thresholdLabel.text = if (showProfile) "档案积累" else "口吻积累"
            val enabled = MemoryStorage.enabled(this@MemoryActivity)
            header.enabledSwitch.isChecked = enabled
            val threshold = ContactLearning.threshold(this@MemoryActivity, track)
            if (!draggingThreshold) {
                header.thresholdSlider.value = threshold.toFloat()
                header.thresholdValue.text = "$threshold 条"
            }
            if (contact != null) {
                syncingTrackToggle = true
                header.trackToggle.check(if (showProfile) R.id.trackProfile else R.id.trackStyle)
                syncingTrackToggle = false
                header.account.text = "${if (contact.group) "群聊" else "私聊"} · 微信账号 ${contact.account}"
                header.contactCapture.isChecked = enabled && contact.captureEnabled
                header.contactCapture.isEnabled = enabled
                val showCaptureHint = !enabled || !contact.captureEnabled
                header.captureHintRow.isVisible = showCaptureHint
                header.captureStatus.isVisible = showCaptureHint
                header.enableGlobalCapture.isVisible = !enabled
                header.captureStatus.text = when {
                    !enabled -> "随聊天积累已关闭"
                    !contact.captureEnabled -> "此会话记录已关闭"
                    else -> ""
                }
                header.count.text = when {
                    contact.pending == 0 && contact.hasSupplement -> "待整理 · 有待补充的回复"
                    contact.pending <= threshold -> "待整理  ${contact.pending} / $threshold 条"
                    else -> "待整理  ${contact.pending} 条"
                }
                header.count.contentDescription = if (showProfile) {
                    "${header.count.text}，按本会话记录的文字、语音转文字和图片消息计数，查看待整理明细"
                } else {
                    "${header.count.text}，按本会话记录的本人原写文字消息计数，查看待整理明细"
                }
                header.progress.max = threshold
                header.progress.progress = contact.pending.coerceAtMost(threshold)
                header.status.text = when {
                    !enabled -> "积累已关闭"
                    contact.status == "待配置回复模型" -> "请先在「模型配置」中保存回复模型，再点立即整理。"
                    contact.status == "整理失败，稍后重试" -> "上次整理失败，原文已保留。点「立即整理」重试后可查看本次结果。"
                    contact.status.isNotBlank() -> contact.status
                    contact.lastOrganized > 0 -> "上次整理 · " + dates.format(Date(contact.lastOrganized))
                    else -> "满 $threshold 条自动整理"
                }
                header.notice.text = contact.notice
                header.notice.isVisible = enabled && contact.notice.isNotBlank()
                header.flush.isVisible = enabled && (contact.pending > 0 || contact.hasSupplement)
                header.flush.isEnabled = contact.status != "正在整理"
                header.stylesTitle.text = "我的口吻"
                header.ownStyle.text = contact.ownStyle.ifBlank { "还在积累你的表达习惯，点「编辑」可直接手写" }
                header.deleteOwnStyle.isVisible = contact.ownStyle.isNotBlank()
            }
            allFacts = if (showProfile) contact?.book?.facts?.values?.sortedByDescending { it.time }.orEmpty() else emptyList()
            header.listTitle.isVisible = contact == null || showProfile
            header.listTitle.text = if (contact == null) "联系人与群聊" else "用户档案"
            val changedPage = displayed && displayedContact != selected
            applyFilter(enabled)
            if (changedPage) {
                ui.list.setSelectionFromTop(if (contact == null) listPosition else 0, if (contact == null) listOffset else 0)
                ui.list.animatePageEntry(contact != null)
            }
            displayedContact = selected
            displayed = true
        }
    }

    private fun detail(contact: MemoryStorage.Contact, fact: MemoryFact) {
        fun change(value: String?) {
            if (!MemoryStorage.correct(this, contact.key, fact, value)) {
                Toast.makeText(this, "这条档案记录已有更新，请重新打开", Toast.LENGTH_SHORT).show()
                render()
            }
        }
        MaterialAlertDialogBuilder(this).setTitle(fact.topic)
            .setMessage(buildString {
                append(fact.text)
                (fact.proposal ?: fact.question)?.let { append("\n\n" + dates.format(Date(it.time)) + " · " + it.speaker + "\n「" + it.text + "」") }
                append("\n\n" + dates.format(Date(fact.time)) + " · " + fact.speaker + "\n「" + fact.quote + "」")
            })
            .setPositiveButton("纠正") { _, _ -> edit("纠正档案记录", fact.text, 120) { change(it) } }
            .setNeutralButton("忘掉") { _, _ ->
                MaterialAlertDialogBuilder(this).setTitle("忘掉这条档案记录？").setMessage(fact.text)
                    .setNegativeButton("取消", null).setPositiveButton("忘掉") { _, _ -> change(null) }.show()
            }.setNegativeButton("关闭", null).show()
    }

    private fun buildOutlinedInput(value: String, hintText: String, limit: Int, multiLine: Boolean): Pair<FrameLayout, TextInputEditText> {
        val dp = resources.displayMetrics.density
        val padH = (20 * dp).toInt()
        val padTop = (12 * dp).toInt()
        val layout = TextInputLayout(this, null, com.google.android.material.R.attr.textInputOutlinedStyle).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            setBoxCornerRadii(12 * dp, 12 * dp, 12 * dp, 12 * dp)
            boxBackgroundColor = getColor(R.color.panel_surface)
            setBoxStrokeColorStateList(getColorStateList(R.color.input_box_stroke))
            isHintEnabled = false
        }
        val input = TextInputEditText(layout.context).apply {
            filters = arrayOf(InputFilter.LengthFilter(limit))
            hint = hintText
            textSize = 15f
            setTextColor(getColor(R.color.text_primary))
            if (multiLine) {
                minLines = 3
                maxLines = 8
                isSingleLine = false
                gravity = android.view.Gravity.TOP or android.view.Gravity.START
            } else {
                isSingleLine = true
            }
            setText(value)
            setSelection(length())
        }
        layout.addView(input, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val box = FrameLayout(this).apply {
            setPadding(padH, padTop, padH, 0)
            addView(layout, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        return box to input
    }

    private fun editStyle(contact: MemoryStorage.Contact) {
        val (box, input) = buildOutlinedInput(
            value = contact.ownStyle,
            hintText = "写下你在这段聊天里的句长、标点习惯、常用词或语气",
            limit = 600,
            multiLine = true,
        )
        MaterialAlertDialogBuilder(this).setTitle("编辑我的表达").setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val next = input.text?.toString()?.trim().orEmpty().takeIf { it.isNotEmpty() }
                change { MemoryStorage.updateStyle(this, contact.key, next) }
            }.show()
    }

    private fun deleteStyle(contact: MemoryStorage.Contact) {
        MaterialAlertDialogBuilder(this).setTitle("删除我的表达？")
            .setMessage("会清空当前会话已记录的「我的表达」和本人原话范本，后续可重新积累或手动填写。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                change { MemoryStorage.updateStyle(this, contact.key, null) }
            }.show()
    }

    private fun edit(title: String, value: String, limit: Int, save: (String) -> Unit) {
        val (box, input) = buildOutlinedInput(
            value = value,
            hintText = title,
            limit = limit,
            multiLine = false,
        )
        MaterialAlertDialogBuilder(this).setTitle(title).setView(box)
            .setNegativeButton("取消", null).setPositiveButton("保存") { _, _ ->
                input.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let(save)
            }.show()
    }
}
