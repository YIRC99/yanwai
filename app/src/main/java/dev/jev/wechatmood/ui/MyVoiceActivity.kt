package dev.jev.wechatmood.ui

import android.content.SharedPreferences
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import java.text.DateFormat
import java.util.Date
import dev.jev.wechatmood.core.MyVoiceTasks
import dev.jev.wechatmood.core.ReplyEnvironment
import dev.jev.wechatmood.R
import dev.jev.wechatmood.databinding.ActivityMyVoiceBinding
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.*

class MyVoiceActivity : AppCompatActivity() {
    private lateinit var ui: ActivityMyVoiceBinding
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var keys = emptyList<String>()
    private var key = ""
    private var tab = 0
    private var editing = false
    private var editingDraft = ""
    private var previewJob: Job? = null
    private val edits = mutableMapOf<String, String>()
    private val draftOrigins = mutableMapOf<String, String>()
    private var shown = MyVoice()
    private var shownAccount = ""
    private var shownText = ""
    private var lessons = emptyList<VoiceLesson>()
    private val prefs by lazy { getSharedPreferences(MyVoiceTasks.FILE, MODE_PRIVATE) }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> render() }
    private val dates = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    private val leaveEditor = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() { closeEditor() }
    }

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        ui = ActivityMyVoiceBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ViewCompat.setOnApplyWindowInsetsListener(ui.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        onBackPressedDispatcher.addCallback(this, leaveEditor)
        ui.conversationLearning.setOnClickListener {
            startActivity(android.content.Intent(this, MemoryActivity::class.java))
        }
        key = saved?.getString("account").orEmpty()
        saved?.getString("edit")?.let { edits[key] = it }
        editing = saved?.getBoolean("editing") == true
        editingDraft = saved?.getString("editingDraft").orEmpty()
        if (edits.containsKey(key)) draftOrigins[key] = editingDraft
        tab = saved?.getInt("tab") ?: 0
        listOf("我的口吻", "学习记录", "试回").forEach { ui.tabs.addTab(ui.tabs.newTab().setText(it), false) }
        ui.tabs.getTabAt(tab)?.select()
        ui.tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(item: TabLayout.Tab) {
                val forward = item.position > tab
                tab = item.position
                hideKeyboard()
                render()
                listOf(ui.overview, ui.history, ui.noHistory, ui.trial)
                    .firstOrNull { it.isVisible }?.animatePageEntry(forward)
            }
            override fun onTabUnselected(item: TabLayout.Tab) = Unit
            override fun onTabReselected(item: TabLayout.Tab) = Unit
        })
        ui.back.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        ui.accounts.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val selected = keys.getOrNull(position) ?: return
                if (key == selected) return
                key = selected
                editing = false
                clearPreview()
                ui.incoming.setText("忙了一天，刚到家。")
                render()
            }
        }
        ui.incoming.setText(saved?.getString("incoming") ?: "忙了一天，刚到家。")
        ui.incoming.doAfterTextChanged { clearPreview() }
        ui.styleEditor.doAfterTextChanged {
            if (editing) {
                if (it.toString() == shown.draft.ifBlank { shown.active }) {
                    edits.remove(key)
                    draftOrigins.remove(key)
                } else {
                    edits[key] = it.toString()
                    draftOrigins[key] = editingDraft
                }
            }
            ui.save.isEnabled = !it.isNullOrBlank()
        }
        if (editing && saved != null) {
            shown = MyVoiceTasks.read(this, key)
            ui.styleEditor.setText(saved.getString("editorText", currentText()))
            val end = ui.styleEditor.length()
            ui.styleEditor.setSelection(saved.getInt("cursorStart").coerceIn(0, end), saved.getInt("cursorEnd").coerceIn(0, end))
        }
        ui.autoLearn.setOnClickListener { act {
            val account = key
            val voice = MyVoiceTasks.read(this, account)
            if (voice.automatic.since > 0) {
                MyVoiceTasks.toggleAuto(this, account, false)
            } else {
                val model = MyVoiceTasks.settings(this)
                check(model.isConfigured) { "请先配置回复模型" }
                MaterialAlertDialogBuilder(this).setTitle("为这个微信账号开启自动学习？")
                    .setMessage("从现在起积累你新发的原创文字和紧邻的来信。攒够 80 条本人发言后，将相关话轮发给当前配置的回复模型整理；以后每轮至少间隔 24 小时。新口吻会直接用于回复。")
                    .setNegativeButton("取消", null).setPositiveButton("开启") { _, _ -> act {
                        MyVoiceTasks.toggleAuto(this, account, true)
                    } }.show()
            }
        } }
        ui.edit.setOnClickListener { openEditor(currentText()) }
        ui.save.setOnClickListener { act {
            val text = ui.styleEditor.text.toString().trim()
            require(text.isNotEmpty()) { "请填写口吻说明" }
            MyVoiceTasks.change(this, key) { voice ->
                voice.copy(active = text, explicitStyle = text, draft = if (voice.draft == editingDraft) "" else voice.draft)
            }
            edits.remove(key)
            draftOrigins.remove(key)
            closeEditor()
            toast("已保存，下次生成回复时生效")
        } }
        ui.preview.setOnClickListener { preview() }
        ui.more.setOnClickListener { openMenu() }
        ui.history.adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = lessons.size
            override fun getItem(position: Int) = lessons[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, recycled: View?, parent: android.view.ViewGroup): View {
                val row = recycled ?: layoutInflater.inflate(android.R.layout.simple_list_item_2, parent, false)
                val entry = getItem(position)
                val status = when { entry.pending -> "待完成"; entry.error.isNotEmpty() -> "失败"; else -> "已完成" }
                row.findViewById<android.widget.TextView>(android.R.id.text1).text = dates.format(Date(entry.created)) + " · " + status
                row.findViewById<android.widget.TextView>(android.R.id.text2).text = if (entry.autoUntil > 0)
                    "自动 · 80 条本人发言 · " + entry.model
                else "手动 · 实读 " + entry.count + " / " + entry.limit + " 条 · " + entry.model
                return row
            }
        }
        ui.history.setOnItemClickListener { _, _, position, _ ->
            val entry = lessons[position]
            val dialog = MaterialAlertDialogBuilder(this).setTitle("学习记录 · " + dates.format(Date(entry.created)))
                .setMessage(if (entry.pending) "正在等待学习结果" else entry.error.ifEmpty { entry.summary }).setNegativeButton("关闭", null)
            if (entry.summary.isNotEmpty()) dialog.setPositiveButton("编辑这份口吻") { _, _ ->
                openEditor(entry.summary, if (entry.summary == shown.draft) shown.draft else "")
            }
            dialog.show()
        }
    }

    private fun openMenu() {
        val voice = MyVoiceTasks.read(this, key)
        android.widget.PopupMenu(this, ui.more).apply {
            if (voice.active.isNotBlank()) menu.add("查看生效口吻").setOnMenuItemClickListener {
                MaterialAlertDialogBuilder(this@MyVoiceActivity).setTitle("生效口吻").setMessage(voice.active)
                    .setPositiveButton("关闭", null).show()
                true
            }
            if (voice.samples.isNotEmpty()) {
                menu.add("管理原话样本").setOnMenuItemClickListener { manageSamples(); true }
                menu.add("重新分析原话").setOnMenuItemClickListener { confirmAnalysis(voice.samples, true); true }
            }
            menu.add("清除口吻和记录").setOnMenuItemClickListener {
                val account = key
                MaterialAlertDialogBuilder(this@MyVoiceActivity).setTitle("清除这份口吻和全部学习记录？")
                    .setNegativeButton("取消", null).setPositiveButton("清除") { _, _ -> act {
                        edits.remove(account)
                        draftOrigins.remove(account)
                        clearPreview()
                        MyVoiceTasks.delete(this@MyVoiceActivity, account)
                        render()
                    } }.show()
                true
            }
        }.show()
    }

    override fun onStart() {
        super.onStart()
        prefs.registerOnSharedPreferenceChangeListener(listener)
        MyVoiceTasks.resume(this)
        render()
    }
    override fun onStop() { prefs.unregisterOnSharedPreferenceChangeListener(listener); super.onStop() }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
    override fun onSaveInstanceState(state: Bundle) {
        state.putString("account", key)
        state.putBoolean("editing", editing)
        state.putString("editingDraft", if (editing) editingDraft else draftOrigins[key])
        if (editing) {
            state.putString("editorText", ui.styleEditor.text.toString())
            state.putInt("cursorStart", ui.styleEditor.selectionStart)
            state.putInt("cursorEnd", ui.styleEditor.selectionEnd)
        }
        state.putInt("tab", tab)
        state.putString("incoming", ui.incoming.text.toString())
        edits[key]?.let { state.putString("edit", it) }
        super.onSaveInstanceState(state)
    }

    private fun currentText(voice: MyVoice = shown) =
        edits[key] ?: voice.draft.ifBlank { voice.active }

    private fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(ui.root.windowToken, 0)
        ui.root.requestFocus()
    }

    private fun openEditor(text: String, origin: String = draftOrigins[key] ?: shown.draft) {
        editingDraft = origin
        editing = true
        ui.styleEditor.setText(text)
        render()
        ui.editor.animatePageEntry(forward = true)
        ui.styleEditor.requestFocus()
    }

    private fun closeEditor() {
        hideKeyboard()
        editing = false
        ui.tabs.getTabAt(0)?.select()
        clearPreview()
        render()
        ui.overview.animatePageEntry(forward = false)
    }

    private fun clearPreview() {
        previewJob?.cancel()
        previewJob = null
        ui.example.text = ""
        ui.example.isVisible = false
        ui.previewChoices.removeAllViews()
        ui.preview.isEnabled = key.isNotBlank() && ui.incoming.text.isNotBlank() && currentText().isNotBlank()
    }

    private fun render() {
        val accounts = MyVoiceTasks.accounts(this)
        if (key !in accounts) { key = accounts.firstOrNull().orEmpty(); editing = false }
        if (keys != accounts) {
            keys = accounts
            ui.accounts.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
                keys.map { "账号 · " + it.takeLast(8) })
            if (key.isNotEmpty()) ui.accounts.setSelection(keys.indexOf(key))
        }
        val voice = MyVoiceTasks.read(this, key)
        shown = voice
        val text = currentText(voice)
        val appliedText = voice.writingStyle(text)
        if (shownAccount != key || shownText != appliedText) clearPreview()
        shownText = appliedText
        shownAccount = key
        ui.title.text = if (editing) "编辑口吻" else "口吻"
        leaveEditor.isEnabled = editing
        ui.accounts.isVisible = keys.size > 1 && !editing
        ui.more.isVisible = key.isNotEmpty() && !editing
        ui.tabs.isVisible = !editing && key.isNotEmpty()
        ui.editor.isVisible = editing
        ui.overview.isVisible = !editing && (key.isEmpty() || tab == 0)
        ui.trial.isVisible = !editing && key.isNotEmpty() && tab == 2
        ui.history.isVisible = !editing && key.isNotEmpty() && tab == 1 && voice.lessons.isNotEmpty()
        ui.noHistory.isVisible = !editing && key.isNotEmpty() && tab == 1 && voice.lessons.isEmpty()
        if (lessons != voice.lessons.asReversed()) {
            lessons = voice.lessons.asReversed()
            (ui.history.adapter as? android.widget.BaseAdapter)?.notifyDataSetChanged()
        }
        val pending = voice.lessons.count { it.pending }
        ui.status.text = when {
            key.isEmpty() -> "请先打开微信聊天，识别账号后即可开启自动学习。也可在「帮忙回复」中点「一键学习口吻」。"
            pending > 0 || voice.ticket.isNotEmpty() -> "有学习任务正在处理"
            voice.error.isNotEmpty() -> voice.error
            else -> "已记录 " + voice.lessons.size + " 次学习"
        }
        val label = when {
            edits.containsKey(key) -> "编辑中的口吻"
            voice.draft.isNotBlank() -> "待采用的口吻"
            voice.active.isNotBlank() -> "生效口吻"
            else -> "尚未生成口吻"
        }
        ui.autoLearn.isVisible = key.isNotEmpty()
        ui.autoLearn.text = if (voice.automatic.since > 0) "关闭自动学习" else "开启自动学习"
        ui.autoProgress.isVisible = voice.automatic.since > 0
        ui.autoProgress.text = "已积累 ${voice.automatic.samples.size} 条本人发言 · 满 80 条后按间隔整理"
        ui.words.isVisible = voice.phrases.isNotEmpty()
        ui.wordsTitle.isVisible = voice.phrases.isNotEmpty()
        ui.fixedStyle.isVisible = voice.explicitStyle.isNotEmpty() && voice.explicitStyle != voice.active
        ui.fixedStyle.text = "手动指定（优先使用）\n" + voice.explicitStyle
        ui.words.text = voice.vocabulary()
        ui.styleTitle.text = label
        ui.styleTitle.isVisible = key.isNotBlank()
        ui.currentStyle.text = text
        ui.edit.isVisible = key.isNotBlank()
        ui.trialLabel.text = "试回使用：" + label
        ui.preview.isEnabled = previewJob?.isActive != true && text.isNotBlank() && ui.incoming.text.isNotBlank()
    }
    private fun manageSamples() {
        val words = MyVoiceTasks.read(this, key).samples
        val included = BooleanArray(words.size) { true }
        MaterialAlertDialogBuilder(this).setTitle("保留哪些原话")
            .setMultiChoiceItems(words.toTypedArray(), included) { _, i, on -> included[i] = on }
            .setNegativeButton("取消", null).setNeutralButton("补写一条") { _, _ ->
                val input = EditText(this).apply {
                    hint = "写一句最像自己的回复"
                    filters = arrayOf(android.text.InputFilter.LengthFilter(MyVoice.MAX_WORD))
                }
                MaterialAlertDialogBuilder(this).setTitle("补写原话").setView(input).setNegativeButton("取消", null)
                    .setPositiveButton("继续") { _, _ ->
                        val added = input.text.toString().trim()
                        if (added.isEmpty()) toast("原话不能为空") else confirmAnalysis(listOf(added), replace = false)
                    }.show()
            }.setPositiveButton("用所选重新分析") { _, _ ->
                confirmAnalysis(words.filterIndexed { i, _ -> included[i] }, replace = true, previous = words)
            }.show()
    }

    private fun confirmAnalysis(words: List<String>, replace: Boolean, previous: List<String> = words) = act {
        require(words.isNotEmpty()) { "请至少保留一条原话" }
        val account = key
        val config = MyVoiceTasks.settings(this)
        check(config.isConfigured) { "请先配置回复模型" }
        MaterialAlertDialogBuilder(this).setTitle("重新学习口吻")
            .setMessage("将选定的样本发给 " + config.model + "，整理完成后自动用于回复。")
            .setNegativeButton("取消", null).setPositiveButton("开始分析") { _, _ -> act {
                MyVoiceTasks.resubmit(this, account, words, config, if (replace) previous else null)
            } }.show()
    }

    private fun preview() = act {
        val style = currentText().trim()
        val account = key
        val config = MyVoiceTasks.settings(this)
        check(config.isConfigured) { "请先配置回复模型" }
        val message = ui.incoming.text.toString().trim()
        val prompt = shown.writingStyle(style)
        require(message.isNotEmpty() && style.isNotEmpty()) { "请填写来信并准备口吻" }
        hideKeyboard()
        clearPreview()
        ui.example.text = "正在试回…"
        ui.example.isVisible = true
        ui.preview.isEnabled = false
        previewJob = scope.launch {
            try {
                val page = ReplyContext("preview", listOf(ReplyMessage(1, "对方", 0, message)), personalStyle = prompt,
                    ambient = ReplyEnvironment.snapshot(this@MyVoiceActivity))
                val reply = ReplyHttpClient().generate(config, page, "", "", "")
                if (key == account && shown.writingStyle(currentText().trim()) == prompt) showPreview(reply)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (key == account) ui.example.text = e.message ?: "试回失败" }
            finally { if (isActive) ui.preview.isEnabled = currentText().isNotBlank() && ui.incoming.text.isNotBlank() }
        }
    }

    private fun showPreview(reply: ReplySuggestion) {
        ui.example.isVisible = false
        val list = ui.previewChoices
        list.removeAllViews()
        fun dp(value: Int) = (resources.displayMetrics.density * value + .5f).toInt()
        for (index in reply.parts.indices) {
            val bubbles = reply.bubbles(index)
            list.addView(TextView(this).apply {
                text = "回复 ${index + 1} · ${bubbles.size} 条"
                setTextColor(getColor(R.color.text_secondary))
                textSize = 13f
                setPadding(0, dp(14), 0, dp(4))
            })
            for (bubble in bubbles) {
                val message = TextView(this).apply {
                    text = bubble
                    textSize = 16f
                    setTextColor(getColor(R.color.text_primary))
                    setBackgroundResource(R.drawable.surface_panel)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    setTextIsSelectable(true)
                }
                list.addView(message, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(3) })
            }
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    private inline fun act(block: () -> Unit) {
        try { block() } catch (e: Exception) { toast(e.message ?: "操作失败，请重试") }
    }
}
