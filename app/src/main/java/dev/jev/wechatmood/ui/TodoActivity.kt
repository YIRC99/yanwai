package dev.jev.wechatmood.ui

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import dev.jev.wechatmood.R
import dev.jev.wechatmood.databinding.ActivityTodoBinding
import dev.jev.wechatmood.databinding.TodoHeaderBinding
import dev.jev.wechatmood.databinding.TodoRowBinding
import dev.jev.wechatmood.todo.CalendarResult
import dev.jev.wechatmood.todo.CalendarScheduler
import dev.jev.wechatmood.todo.TodoItem
import dev.jev.wechatmood.todo.TodoNotifier
import dev.jev.wechatmood.todo.TodoStatus
import dev.jev.wechatmood.todo.TodoStorage
import dev.jev.wechatmood.todo.TodoTimePlanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.time.Instant
import java.time.ZoneId
import java.util.Calendar
import java.util.Date

class TodoActivity : AppCompatActivity(), SharedPreferences.OnSharedPreferenceChangeListener {
    companion object {
        const val EXTRA_TODO_ID = "todo_id"
    }

    private enum class Filter { ALL, PENDING, SCHEDULED, DISMISSED }

    private lateinit var ui: ActivityTodoBinding
    private lateinit var header: TodoHeaderBinding
    private var allItems = emptyList<TodoItem>()
    private var items = emptyList<TodoItem>()
    private var searchQuery = ""
    private var activeFilter = Filter.ALL
    private var refresh: Job? = null
    private var pendingOpenId: String? = null
    private var pendingScheduleId: String? = null
    private var syncingSwitch = false
    private val dates = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)

    private val notificationLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        render()
    }

    private val calendarLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val id = pendingScheduleId
        pendingScheduleId = null
        if (id != null) {
            lifecycleScope.launch {
                val item = withContext(Dispatchers.IO) { TodoStorage.find(this@TodoActivity, id) }
                if (item != null) {
                    if (CalendarScheduler.hasPermission(this@TodoActivity)) {
                        insertCalendarEvent(item)
                    } else {
                        showCalendarFallback(item, "未获得日历写入权限，可以在系统设置开启权限，或直接跳到手机日历新建。")
                    }
                }
            }
        }
    }

    private val rows = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView?.let(TodoRowBinding::bind)
                ?: TodoRowBinding.inflate(layoutInflater, parent, false)
            row.card.clipToOutline = true
            val item = items[position]
            row.statusBadge.text = when (item.status) {
                TodoStatus.PENDING -> "待确认"
                TodoStatus.SCHEDULED -> "已加入日历"
                TodoStatus.DISMISSED -> "已忽略"
            }
            val badgeBg = when (item.status) {
                TodoStatus.PENDING -> R.color.status_warning_bg
                TodoStatus.SCHEDULED -> R.color.status_success_bg
                TodoStatus.DISMISSED -> R.color.status_neutral_bg
            }
            val badgeFg = when (item.status) {
                TodoStatus.PENDING -> R.color.status_warning
                TodoStatus.SCHEDULED -> R.color.status_success
                TodoStatus.DISMISSED -> R.color.status_neutral
            }
            row.statusBadge.backgroundTintList = getColorStateList(badgeBg)
            row.statusBadge.setTextColor(getColor(badgeFg))
            row.dueText.text = dates.format(Date(item.dueAt)) + if (item.dueHint.isNotBlank()) " · ${item.dueHint}" else ""
            row.title.text = item.title
            val from = item.contactName.ifBlank { item.speaker }
            row.meta.text = buildString {
                append(from)
                if (item.detail.isNotBlank()) append(" · ").append(item.detail)
            }
            row.quote.isVisible = item.quote.isNotBlank()
            row.quote.text = "「${item.quote}」"
            return row.root
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        ui = ActivityTodoBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ViewCompat.setOnApplyWindowInsetsListener(ui.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        TodoNotifier.ensureChannel(this)
        pendingOpenId = intent?.getStringExtra(EXTRA_TODO_ID)
        activeFilter = savedInstanceState?.getString("todo_filter")
            ?.let { name -> Filter.entries.firstOrNull { it.name == name } }
            ?: Filter.ALL
        ui.back.setOnClickListener { finish() }
        header = TodoHeaderBinding.inflate(layoutInflater, ui.list, false)
        ui.list.setItemsCanFocus(true)
        ui.list.addHeaderView(header.root, null, false)
        ui.list.adapter = rows
        header.filterGroup.check(when (activeFilter) {
            Filter.ALL -> R.id.filterAll
            Filter.PENDING -> R.id.filterPending
            Filter.SCHEDULED -> R.id.filterScheduled
            Filter.DISMISSED -> R.id.filterDismissed
        })
        header.filterGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            activeFilter = when (checkedId) {
                R.id.filterPending -> Filter.PENDING
                R.id.filterScheduled -> Filter.SCHEDULED
                R.id.filterDismissed -> Filter.DISMISSED
                else -> Filter.ALL
            }
            applyFilter()
        }
        ui.searchInput.doAfterTextChanged { text ->
            searchQuery = text?.toString().orEmpty()
            applyFilter()
        }
        ui.searchInput.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) {
                WindowCompat.getInsetsController(window, ui.root).hide(WindowInsetsCompat.Type.ime())
                ui.searchInput.clearFocus()
                true
            } else false
        }
        header.enabledSwitch.setOnCheckedChangeListener { _, checked ->
            if (syncingSwitch) return@setOnCheckedChangeListener
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { TodoStorage.setEnabled(this@TodoActivity, checked) }
                if (checked && Build.VERSION.SDK_INT >= 33 && !TodoNotifier.hasPermission(this@TodoActivity)) {
                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                render()
            }
        }
        header.grantNotification.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33) {
                notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        ui.list.setOnItemClickListener { _, _, index, _ ->
            val position = index - ui.list.headerViewsCount
            items.getOrNull(position)?.let(::showTodoDialog)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingOpenId = intent.getStringExtra(EXTRA_TODO_ID)
        render()
    }

    override fun onStart() {
        super.onStart()
        TodoStorage.prefs(this).registerOnSharedPreferenceChangeListener(this)
        render()
    }

    override fun onStop() {
        TodoStorage.prefs(this).unregisterOnSharedPreferenceChangeListener(this)
        refresh?.cancel()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("todo_filter", activeFilter.name)
    }

    override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) = render()

    private fun applyFilter() {
        val pendingCount = allItems.count { it.status == TodoStatus.PENDING }
        header.filterGroup.isVisible = allItems.isNotEmpty()
        header.filterPending.text = if (pendingCount > 0) "待确认 $pendingCount" else "待确认"

        val byStatus = when (activeFilter) {
            Filter.ALL -> allItems
            Filter.PENDING -> allItems.filter { it.status == TodoStatus.PENDING }
            Filter.SCHEDULED -> allItems.filter { it.status == TodoStatus.SCHEDULED }
            Filter.DISMISSED -> allItems.filter { it.status == TodoStatus.DISMISSED }
        }
        items = FuzzyMatcher.filter(byStatus, searchQuery) { item ->
            listOf(item.title, item.contactName, item.speaker, item.detail, item.quote, item.dueHint)
        }
        val enabled = header.enabledSwitch.isChecked
        header.empty.isVisible = items.isEmpty()
        header.empty.text = when {
            searchQuery.isNotBlank() && allItems.isNotEmpty() -> "没有找到匹配的待办"
            allItems.isNotEmpty() && activeFilter != Filter.ALL -> "当前分类下暂无待办"
            enabled -> "暂无待办提醒。在微信开启意图分析或记忆记录后，对方托你办的事会自动出现在这里。"
            else -> "待办识别已关闭，开启后会在分析或记忆整理时自动捕捉待办事项。"
        }
        rows.notifyDataSetChanged()
    }

    private fun render() {
        refresh?.cancel()
        refresh = lifecycleScope.launch {
            val (enabled, loaded) = withContext(Dispatchers.IO) {
                TodoStorage.enabled(this@TodoActivity) to TodoStorage.all(this@TodoActivity)
            }
            allItems = loaded
            syncingSwitch = true
            header.enabledSwitch.isChecked = enabled
            syncingSwitch = false
            header.permissionBanner.isVisible = enabled && !TodoNotifier.hasPermission(this@TodoActivity)
            applyFilter()
            val targetId = pendingOpenId
            if (!targetId.isNullOrBlank()) {
                pendingOpenId = null
                loaded.firstOrNull { it.id == targetId }?.let(::showTodoDialog)
            }
        }
    }

    private fun showTodoDialog(item: TodoItem) {
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        var selectedDueAt = item.dueAt
        var selectedReminder = item.reminderMinutes

        fun outlinedField(label: String, hintText: String, value: String, maxLen: Int, multiLine: Boolean): Pair<TextInputLayout, TextInputEditText> {
            val layout = TextInputLayout(this, null, com.google.android.material.R.attr.textInputOutlinedStyle).apply {
                boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
                setBoxCornerRadii(12 * dp, 12 * dp, 12 * dp, 12 * dp)
                boxBackgroundColor = getColor(R.color.panel_surface)
                setBoxStrokeColorStateList(getColorStateList(R.color.input_box_stroke))
                hint = label
            }
            val edit = TextInputEditText(layout.context).apply {
                filters = arrayOf(InputFilter.LengthFilter(maxLen))
                textSize = 15f
                setTextColor(getColor(R.color.text_primary))
                if (multiLine) {
                    minLines = 2
                    maxLines = 4
                    isSingleLine = false
                    gravity = Gravity.TOP or Gravity.START
                } else {
                    isSingleLine = true
                }
                if (hintText.isNotBlank()) layout.placeholderText = hintText
                setText(value)
                setSelection(length())
            }
            layout.addView(edit, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            return layout to edit
        }

        val (titleBox, titleInput) = outlinedField("待办标题", "", item.title, 80, false)
        val (detailBox, detailInput) = outlinedField("补充安排（选填）", "", item.detail, 300, true)

        val from = item.contactName.ifBlank { item.speaker }
        val sourceCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.surface_tonal)
            setPadding(px(12), px(10), px(12), px(10))
            addView(TextView(this@TodoActivity).apply {
                text = "来自：$from"
                textSize = 12f
                setTextColor(getColor(R.color.text_secondary))
            })
            if (item.quote.isNotBlank()) {
                addView(TextView(this@TodoActivity).apply {
                    text = "「${item.quote}」"
                    textSize = 13f
                    setTextColor(getColor(R.color.text_primary))
                    setPadding(0, px(4), 0, 0)
                })
            }
        }

        val dueView = TextView(this).apply {
            textSize = 14f
            fontFeatureSettings = "tnum"
            setTextColor(getColor(R.color.text_primary))
        }
        val dueHintView = TextView(this).apply {
            textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, px(2), 0, 0)
        }
        fun refreshDueText() {
            dueView.text = "提醒时间：${dates.format(Date(selectedDueAt))}"
            val sub = buildString {
                if (!item.dueInferred && selectedDueAt == item.dueAt) append("未提具体时间，默认顺延")
                if (item.dueHint.isNotBlank()) {
                    if (isNotEmpty()) append(" · ")
                    append("时间线索：").append(item.dueHint)
                }
            }
            dueHintView.text = sub
            dueHintView.isVisible = sub.isNotBlank()
        }
        refreshDueText()

        fun pickCustomTime() {
            val cal = Calendar.getInstance().apply { timeInMillis = selectedDueAt }
            DatePickerDialog(this, { _, year, month, day ->
                TimePickerDialog(this, { _, hour, minute ->
                    val chosen = Calendar.getInstance().apply {
                        set(year, month, day, hour, minute, 0)
                        set(Calendar.MILLISECOND, 0)
                    }.timeInMillis
                    selectedDueAt = chosen
                    refreshDueText()
                }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true).show()
            }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
        }

        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            fun quickButton(label: String, action: () -> Unit) = MaterialButton(
                this@TodoActivity,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle,
            ).apply {
                text = label
                textSize = 12f
                minHeight = px(38)
                insetTop = 0
                insetBottom = 0
                cornerRadius = px(10)
                strokeColor = getColorStateList(R.color.outline_subtle)
                setTextColor(getColor(R.color.text_primary))
                setPadding(px(8), 0, px(8), 0)
                setOnClickListener { action() }
            }
            val spacing = px(6)
            addView(quickButton("改时间") { pickCustomTime() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(quickButton("+2小时") {
                selectedDueAt = TodoTimePlanner.defaultDueAt(System.currentTimeMillis())
                refreshDueText()
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = spacing })
            addView(quickButton("明早9点") {
                val zone = ZoneId.systemDefault()
                selectedDueAt = Instant.now().atZone(zone).toLocalDate().plusDays(1)
                    .atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
                refreshDueText()
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = spacing })
        }

        fun reminderLabel(minutes: Int) = when (minutes) {
            0 -> "准时提醒"
            60 -> "提前 1 小时"
            else -> "提前 $minutes 分钟"
        }
        val reminderValue = TextView(this).apply {
            text = reminderLabel(selectedReminder)
            textSize = 13f
            setTextColor(getColor(R.color.brand_primary))
        }
        val reminderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = px(44)
            isClickable = true
            isFocusable = true
            val outVal = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)
            setBackgroundResource(outVal.resourceId)
            addView(TextView(this@TodoActivity).apply {
                text = "提前提醒"
                textSize = 14f
                setTextColor(getColor(R.color.text_primary))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(reminderValue)
            addView(ImageView(this@TodoActivity).apply {
                setImageResource(R.drawable.ic_chevron)
                imageTintList = getColorStateList(R.color.text_secondary)
            }, LinearLayout.LayoutParams(px(16), px(16)).apply { marginStart = px(4) })
            setOnClickListener {
                val options = intArrayOf(0, 5, 15, 30, 60)
                val labels = arrayOf("准时提醒", "提前 5 分钟", "提前 15 分钟", "提前 30 分钟", "提前 1 小时")
                val current = options.indexOf(selectedReminder).coerceAtLeast(0)
                MaterialAlertDialogBuilder(this@TodoActivity).setTitle("日历提前提醒")
                    .setSingleChoiceItems(labels, current) { dialog, which ->
                        selectedReminder = options[which]
                        reminderValue.text = reminderLabel(selectedReminder)
                        dialog.dismiss()
                    }.show()
            }
        }

        val scheduleCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.surface_panel)
            setPadding(px(14), px(12), px(14), px(6))
            addView(dueView)
            addView(dueHintView)
            addView(timeRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(10) })
            addView(View(this@TodoActivity).apply {
                setBackgroundColor(getColor(R.color.outline_soft))
            }, LinearLayout.LayoutParams(-1, px(1).coerceAtLeast(1)).apply { topMargin = px(10) })
            addView(reminderRow)
        }

        var activeDialog: androidx.appcompat.app.AlertDialog? = null
        val saveOnlyButton = MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle,
        ).apply {
            text = "仅保存修改（暂不入日历）"
            textSize = 13f
            minHeight = px(42)
            insetTop = 0
            insetBottom = 0
            cornerRadius = px(12)
            strokeColor = getColorStateList(R.color.outline_subtle)
            setTextColor(getColor(R.color.brand_primary))
            setOnClickListener {
                val newTitle = titleInput.text?.toString()?.trim().orEmpty()
                if (newTitle.length < 2) {
                    Toast.makeText(this@TodoActivity, "请填写至少 2 个字的标题", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val newDetail = detailInput.text?.toString()?.trim().orEmpty()
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        TodoStorage.update(this@TodoActivity, item.id, newTitle, newDetail, selectedDueAt, selectedReminder)
                    }
                    Toast.makeText(this@TodoActivity, "已保存修改", Toast.LENGTH_SHORT).show()
                    activeDialog?.dismiss()
                    render()
                }
            }
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(12), px(20), px(4))
            addView(titleBox)
            addView(detailBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(10) })
            addView(sourceCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(12) })
            addView(scheduleCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(10) })
            addView(saveOnlyButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(10) })
        }
        val scroll = ScrollView(this).apply { addView(container) }

        val primaryLabel = if (item.status == TodoStatus.SCHEDULED) "再次加入日历" else "加入手机日历"
        val secondaryLabel = if (item.status == TodoStatus.PENDING) "忽略" else "删除"
        activeDialog = MaterialAlertDialogBuilder(this)
            .setTitle("核对并安排待办")
            .setView(scroll)
            .setPositiveButton(primaryLabel) { _, _ ->
                val newTitle = titleInput.text?.toString()?.trim().orEmpty()
                if (newTitle.length < 2) {
                    Toast.makeText(this, "请填写至少 2 个字的标题", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val newDetail = detailInput.text?.toString()?.trim().orEmpty()
                lifecycleScope.launch {
                    val updated = withContext(Dispatchers.IO) {
                        TodoStorage.update(this@TodoActivity, item.id, newTitle, newDetail, selectedDueAt, selectedReminder)
                    } ?: return@launch
                    scheduleIntoCalendar(updated)
                }
            }
            .setNeutralButton(secondaryLabel) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        if (item.status == TodoStatus.PENDING) TodoStorage.markDismissed(this@TodoActivity, item.id)
                        else TodoStorage.delete(this@TodoActivity, item.id)
                    }
                    TodoNotifier.cancel(this@TodoActivity, item.id)
                    render()
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun scheduleIntoCalendar(item: TodoItem) {
        if (!CalendarScheduler.hasPermission(this)) {
            pendingScheduleId = item.id
            calendarLauncher.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR))
            return
        }
        insertCalendarEvent(item)
    }

    private fun insertCalendarEvent(item: TodoItem) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { CalendarScheduler.insertEvent(this@TodoActivity, item) }
            when (result) {
                is CalendarResult.Success -> {
                    withContext(Dispatchers.IO) {
                        TodoStorage.markScheduled(this@TodoActivity, item.id, result.eventId)
                    }
                    TodoNotifier.cancel(this@TodoActivity, item.id)
                    Toast.makeText(this@TodoActivity, "已加入「${result.calendarName}」", Toast.LENGTH_SHORT).show()
                    render()
                }
                CalendarResult.PermissionDenied -> {
                    showCalendarFallback(item, "需要日历读写权限才能直接写入日程，你也可以先跳转到手机日历手动保存。")
                }
                CalendarResult.NoCalendar -> {
                    showCalendarFallback(item, "未找到可直接写入的本地日历账号，改为打开系统日历新建日程？")
                }
                is CalendarResult.Failed -> {
                    showCalendarFallback(item, "${result.reason}，改为打开系统日历新建日程？")
                }
            }
        }
    }

    private fun showCalendarFallback(item: TodoItem, message: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle("无法直接写入日历")
            .setMessage(message)
            .setPositiveButton("去系统日历新建") { _, _ ->
                runCatching {
                    startActivity(CalendarScheduler.systemCalendarIntent(item))
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) { TodoStorage.markScheduled(this@TodoActivity, item.id, 0L) }
                        TodoNotifier.cancel(this@TodoActivity, item.id)
                        render()
                    }
                }.onFailure {
                    Toast.makeText(this, "未找到系统日历应用", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("去开启权限") { _, _ ->
                runCatching {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
