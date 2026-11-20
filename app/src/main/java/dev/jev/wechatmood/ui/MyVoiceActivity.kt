package dev.jev.wechatmood.ui

import android.content.SharedPreferences
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.button.MaterialButton
import java.text.DateFormat
import java.util.Date
import dev.jev.wechatmood.core.MyVoiceTasks
import dev.jev.wechatmood.databinding.ActivityMyVoiceBinding
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.*

class MyVoiceActivity : AppCompatActivity() {
    private lateinit var ui: ActivityMyVoiceBinding
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var keys = emptyList<String>()
    private var key = ""
    private var original = ""
    private var previewJob: Job? = null
    private val edits = mutableMapOf<String, String>()
    private val prefs by lazy { getSharedPreferences(MyVoiceTasks.FILE, MODE_PRIVATE) }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> render() }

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
        key = saved?.getString("account").orEmpty()
        saved?.getString("edit")?.let { edits[key] = it }
        ui.back.setOnClickListener { finish() }
        ui.accounts.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val selected = keys.getOrNull(position) ?: return
                if (key == selected) return
                key = selected
                previewJob?.cancel()
                ui.example.isVisible = false
                render()
            }
        }
        ui.styleEditor.doAfterTextChanged {
            if (it.toString() != original) edits[key] = it.toString() else edits.remove(key)
            previewJob?.cancel()
            ui.example.isVisible = false
            ui.save.isEnabled = !it.isNullOrBlank()
            ui.preview.isEnabled = !it.isNullOrBlank()
        }
        ui.save.setOnClickListener {
            val text = ui.styleEditor.text.toString().trim()
            act {
                require(text.isNotEmpty()) { "请填写口吻说明" }
                MyVoiceTasks.change(this, key) { it.copy(active = text, draft = "") }
                edits.remove(key)
                render()
                toast("已保存，下次生成回复时生效")
            }
        }
        ui.samples.setOnClickListener { manageSamples() }
        ui.retry.setOnClickListener { confirmAnalysis(MyVoiceTasks.read(this, key).samples, replace = true) }
        ui.preview.setOnClickListener { preview() }
        ui.deleteVoice.setOnClickListener {
            val account = key
            MaterialAlertDialogBuilder(this).setTitle("清除这份口吻、学习记录和样本？")
                .setNegativeButton("取消", null).setPositiveButton("清除") { _, _ -> act {
                    MyVoiceTasks.delete(this, account)
                    edits.remove(account)
                    render()
                } }.show()
        }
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
        edits[key]?.let { state.putString("edit", it) }
        super.onSaveInstanceState(state)
    }

    private fun render() {
        val accounts = MyVoiceTasks.accounts(this)
        if (key !in accounts) key = accounts.firstOrNull().orEmpty()
        if (keys != accounts) {
            keys = accounts
            ui.accounts.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
                keys.map { "微信账号 · " + it.takeLast(8) })
            if (key.isNotEmpty()) ui.accounts.setSelection(keys.indexOf(key))
        }
        ui.accounts.isVisible = keys.size > 1
        ui.content.isVisible = key.isNotEmpty()
        if (key.isEmpty()) {
            ui.status.text = "暂无学习记录。在微信「帮忙回复」中选择聊天条数，点「一键学习口吻」，完成后可在这里查看提示词。"
            return
        }
        val voice = MyVoiceTasks.read(this, key)
        val count = voice.samples.size
        val pending = voice.lessons.count { it.pending }
        ui.status.text = when {
            pending > 0 -> "待完成的学习任务 · $pending 次"
            voice.ticket.isNotEmpty() -> "正在用 " + voice.model + " 学习 $count 条原话…"
            voice.lessons.isNotEmpty() -> if (voice.draft.isNotEmpty()) "学习提示词可编辑，保存后用于回复" else "共 " + voice.lessons.size + " 次学习"
            voice.error.isNotEmpty() -> "学习失败 · " + voice.error
            voice.draft.isNotEmpty() -> "已从 $count 条原话生成总结，可编辑后保存"
            else -> "已收录 $count 条原话"
        }
        ui.currentStyle.text = if (voice.active.isBlank()) "尚未启用通用口吻" else "当前生效\n" + voice.active
        original = voice.draft.ifBlank { voice.active }
        val editor = edits[key] ?: original
        if (ui.styleEditor.text.toString() != editor) ui.styleEditor.setText(editor)
        ui.save.isEnabled = editor.isNotBlank()
        ui.preview.isEnabled = editor.isNotBlank() && previewJob?.isActive != true
        ui.retry.isVisible = voice.ticket.isEmpty() && voice.samples.isNotEmpty()
        ui.samples.isVisible = voice.samples.isNotEmpty()
        ui.historyTitle.isVisible = voice.lessons.isNotEmpty()
        ui.history.removeAllViews()
        val dates = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        for (entry in voice.lessons.asReversed()) {
            val status = when {
                entry.pending -> "待完成"
                entry.error.isNotEmpty() -> "失败"
                else -> "已完成"
            }
            val time = dates.format(Date(entry.created))
            val row = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                isAllCaps = false
                gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                text = "$time · $status\n实读 " + entry.count + " / 最近 " + entry.limit + " 条 · " + entry.model
                setOnClickListener {
                    val sheet = MaterialAlertDialogBuilder(this@MyVoiceActivity).setTitle("学习记录 · $time")
                        .setMessage(when {
                            entry.pending -> "任务已提交，完成后会在这里显示提示词。"
                            entry.error.isNotEmpty() -> entry.error + "。可回到该聊天重新提交。"
                            else -> entry.summary
                        }).setNegativeButton("关闭", null)
                    if (entry.summary.isNotBlank()) sheet.setPositiveButton("编辑这份提示词") { _, _ ->
                        ui.styleEditor.setText(entry.summary)
                        ui.styleEditor.requestFocus()
                    }
                    sheet.show()
                }
            }
            ui.history.addView(row)
        }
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
            .setMessage("将选定的样本发给 " + config.model + "，当前口吻继续生效。")
            .setNegativeButton("取消", null).setPositiveButton("开始分析") { _, _ -> act {
                MyVoiceTasks.resubmit(this, account, words, config, if (replace) previous else null)
            } }.show()
    }

    private fun preview() = act {
        val style = ui.styleEditor.text.toString().trim()
        val account = key
        val config = MyVoiceTasks.settings(this)
        check(config.isConfigured) { "请先配置回复模型" }
        val message = "忙了一天，刚到家。"
        previewJob?.cancel()
        ui.example.text = "示例来信：$message\n正在试回…"
        ui.example.isVisible = true
        ui.preview.isEnabled = false
        previewJob = scope.launch {
            try {
                val page = ReplyContext("preview", listOf(ReplyMessage(1, "对方", 0, message)), personalStyle = style)
                val reply = ReplyHttpClient().generate(config, page, "", "", "")
                if (key == account) ui.example.text = "示例来信：$message\n试回：" + reply.parts.first()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (key == account) ui.example.text = e.message ?: "试回失败" }
            finally { ui.preview.isEnabled = !ui.styleEditor.text.isNullOrBlank() }
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    private inline fun act(block: () -> Unit) {
        try { block() } catch (e: Exception) { toast(e.message ?: "操作失败，请重试") }
    }
}
