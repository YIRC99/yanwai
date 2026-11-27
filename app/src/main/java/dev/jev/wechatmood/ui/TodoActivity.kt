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
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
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

    private lateinit var ui: ActivityTodoBinding
    private lateinit var header: TodoHeaderBinding
    private var allItems = emptyList<TodoItem>()
    private var items = emptyList<TodoItem>()
    private var searchQuery = ""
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
        ui.back.setOnClickListener { finish() }
        header = TodoHeaderBinding.inflate(layoutInflater, ui.list, false)
        ui.list.setItemsCanFocus(true)
        ui.list.addHeaderView(header.root, null, false)
        ui.list.adapter = rows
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

    override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) = render()

    private fun applyFilter() {
        items = FuzzyMatcher.filter(allItems, searchQuery) { item ->
            listOf(item.title, item.contactName, item.speaker, item.detail, item.quote, item.dueHint)
        }
        val enabled = header.enabledSwitch.isChecked
        header.empty.isVisible = items.isEmpty()
        header.empty.text = when {
            searchQuery.isNotBlank() && allItems.isNotEmpty() -> "没有找到匹配的待办"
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
        val padH = (20 * dp).toInt()
        val padV = (12 * dp).toInt()
        var selectedDueAt = item.dueAt
        var selectedReminder = item.reminderMinutes

        val titleInput = EditText(this).apply {
            filters = arrayOf(InputFilter.LengthFilter(80))
            hint = "待办标题"
            setText(item.title)
            setSelection(length())
        }
        val detailInput = EditText(this).apply {
            filters = arrayOf(InputFilter.LengthFilter(300))
            hint = "补充安排或细节（选填）"
            minLines = 2
            maxLines = 4
            setText(item.detail)
        }
        val sourceView = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, (8 * dp).toInt(), 0, (4 * dp).toInt())
            val from = item.contactName.ifBlank { item.speaker }
            text = buildString {
                append("来自：").append(from)
                if (item.quote.isNotBlank()) append("\n「").append(item.quote).append('」')
            }
        }
        val dueView = TextView(this).apply {
            textSize = 14f
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, (8 * dp).toInt(), 0, (4 * dp).toInt())
        }
        fun refreshDueText() {
            dueView.text = buildString {
                append("提醒时间：").append(dates.format(Date(selectedDueAt)))
                if (!item.dueInferred && selectedDueAt == item.dueAt) append("（未提具体时间，默认顺延）")
                if (item.dueHint.isNotBlank()) append("\n时间线索：").append(item.dueHint)
            }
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
                minHeight = (36 * dp).toInt()
                setPadding((10 * dp).toInt(), 0, (10 * dp).toInt(), 0)
                setOnClickListener { action() }
            }
            val spacing = (6 * dp).toInt()
            addView(quickButton("改时间") { pickCustomTime() })
            addView(quickButton("+2小时") {
                selectedDueAt = TodoTimePlanner.defaultDueAt(System.currentTimeMillis())
                refreshDueText()
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = spacing
            })
            addView(quickButton("明早9点") {
                val zone = ZoneId.systemDefault()
                selectedDueAt = Instant.now().atZone(zone).toLocalDate().plusDays(1)
                    .atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
                refreshDueText()
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = spacing
            })
        }

        val reminderButton = MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.borderlessButtonStyle,
        ).apply {
            fun label(minutes: Int) = when (minutes) {
                0 -> "提前提醒：准时提醒"
                60 -> "提前提醒：提前 1 小时"
                else -> "提前提醒：提前 $minutes 分钟"
            }
            text = label(selectedReminder)
            setOnClickListener {
                val options = intArrayOf(0, 5, 15, 30, 60)
                val labels = arrayOf("准时提醒", "提前 5 分钟", "提前 15 分钟", "提前 30 分钟", "提前 1 小时")
                val current = options.indexOf(selectedReminder).coerceAtLeast(0)
                MaterialAlertDialogBuilder(this@TodoActivity).setTitle("日历提前提醒")
                    .setSingleChoiceItems(labels, current) { dialog, which ->
                        selectedReminder = options[which]
                        text = label(selectedReminder)
                        dialog.dismiss()
                    }.show()
            }
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, 0)
            addView(titleInput)
            addView(detailInput)
            addView(sourceView)
            addView(dueView)
            addView(timeRow)
            addView(reminderButton)
        }

        val primaryLabel = if (item.status == TodoStatus.SCHEDULED) "再次加入日历" else "加入手机日历"
        val secondaryLabel = if (item.status == TodoStatus.PENDING) "忽略" else "删除"
        MaterialAlertDialogBuilder(this)
            .setTitle("核对并安排待办")
            .setView(container)
            .setPositiveButton(primaryLabel) { _, _ ->
                val newTitle = titleInput.text.toString().trim()
                if (newTitle.length < 2) {
                    Toast.makeText(this, "请填写至少 2 个字的标题", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val newDetail = detailInput.text.toString().trim()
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
