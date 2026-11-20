package dev.jev.wechatmood.ui

import android.content.SharedPreferences
import android.os.Bundle
import android.text.InputFilter
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jev.wechatmood.databinding.ActivityMemoryBinding
import dev.jev.wechatmood.memory.MemoryFact
import dev.jev.wechatmood.memory.MemoryStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

class MemoryActivity : AppCompatActivity(), SharedPreferences.OnSharedPreferenceChangeListener {
    private lateinit var ui: ActivityMemoryBinding
    private var selected: String? = null
    private var displayedContact: String? = null
    private var displayed = false
    private var refresh: Job? = null
    private val dates = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    private val leaveContact = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() { selected = null; render() }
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
        onBackPressedDispatcher.addCallback(this, leaveContact)
        ui.back.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        ui.enabledSwitch.isChecked = MemoryStorage.enabled(this)
        ui.enabledSwitch.setOnCheckedChangeListener { _, enabled -> MemoryStorage.enable(this, enabled) }
        ui.list.emptyView = ui.empty
    }

    override fun onStart() {
        super.onStart()
        MemoryStorage.prefs(this).registerOnSharedPreferenceChangeListener(this)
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
    }
    override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) = render()

    private fun render() {
        refresh?.cancel()
        refresh = lifecycleScope.launch {
            val contacts = withContext(Dispatchers.IO) { MemoryStorage.contacts(this@MemoryActivity) }
            val contact = contacts.find { it.key == selected }
            if (contact == null) selected = null
            leaveContact.isEnabled = contact != null
            ui.title.text = contact?.label ?: "对话记忆"
            ui.rename.visibility = if (contact == null) View.GONE else View.VISIBLE
            ui.enabledSwitch.visibility = if (contact == null) View.VISIBLE else View.GONE
            ui.description.text = if (contact != null) "微信账号 · " + contact.account + "　点开记忆可查看依据、纠正或忘掉。"
                else if (ui.enabledSwitch.isChecked) "使用私聊分析和帮忙回复时自动记住。相关记忆会随请求提供给所选模型。"
                else "自动记忆已关闭。已有记忆仍可查看和编辑，聊天时停止读取和更新。"
            val facts = contact?.book?.facts?.values?.sortedByDescending { it.time }.orEmpty()
            val rows = if (contact == null) contacts.map {
                it.label to ("微信账号 · " + it.account + "　" + it.book.facts.size + " 条记忆")
            } else facts.map { it.text to (it.topic + " · " + dates.format(Date(it.time)) + if (it.manual) " · 已纠正" else "") }
            val changedPage = displayed && displayedContact != selected
            val position = if (changedPage) 0 else ui.list.firstVisiblePosition
            ui.list.adapter = object : ArrayAdapter<Pair<String, String>>(this@MemoryActivity,
                android.R.layout.simple_list_item_2, android.R.id.text1, rows) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                    super.getView(position, convertView, parent).also { row ->
                        row.findViewById<TextView>(android.R.id.text1).text = rows[position].first
                        row.findViewById<TextView>(android.R.id.text2).text = rows[position].second
                    }
            }
            ui.list.setSelection(position.coerceAtMost((rows.size - 1).coerceAtLeast(0)))
            if (changedPage) (if (rows.isEmpty()) ui.empty else ui.list).animatePageEntry(contact != null)
            displayedContact = selected
            displayed = true
            ui.list.setOnItemClickListener { _, _, index, _ ->
                if (contact == null) { selected = contacts[index].key; render() }
                else detail(contact, facts[index])
            }
            ui.rename.setOnClickListener {
                if (contact != null) edit("联系人备注", contact.label, 64) { MemoryStorage.rename(this@MemoryActivity, contact.key, it) }
            }
        }
    }

    private fun detail(contact: MemoryStorage.Contact, fact: MemoryFact) {
        fun change(value: String?) {
            if (!MemoryStorage.correct(this, contact.key, fact, value)) {
                Toast.makeText(this, "这条记忆已有更新，请重新打开", Toast.LENGTH_SHORT).show()
                render()
            }
        }
        MaterialAlertDialogBuilder(this).setTitle(fact.topic)
            .setMessage(buildString {
                append(fact.text)
                fact.proposal?.let { append("\n\n" + dates.format(Date(it.time)) + " · " + it.speaker + "\n「" + it.text + "」") }
                append("\n\n" + dates.format(Date(fact.time)) + " · " + fact.speaker + "\n「" + fact.quote + "」")
            })
            .setPositiveButton("纠正") { _, _ -> edit("纠正记忆", fact.text, 120) { change(it) } }
            .setNeutralButton("忘掉") { _, _ ->
                MaterialAlertDialogBuilder(this).setTitle("忘掉这条记忆？").setMessage(fact.text)
                    .setNegativeButton("取消", null).setPositiveButton("忘掉") { _, _ -> change(null) }.show()
            }.setNegativeButton("关闭", null).show()
    }

    private fun edit(title: String, value: String, limit: Int, save: (String) -> Unit) {
        val input = EditText(this).apply {
            filters = arrayOf(InputFilter.LengthFilter(limit))
            setText(value); setSelection(length())
        }
        MaterialAlertDialogBuilder(this).setTitle(title).setView(input)
            .setNegativeButton("取消", null).setPositiveButton("保存") { _, _ ->
                input.text.toString().trim().takeIf { it.isNotEmpty() }?.let(save)
            }.show()
    }
}
