package dev.jev.wechatmood.ui

import android.app.Dialog
import android.content.SharedPreferences
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jev.wechatmood.R
import dev.jev.wechatmood.databinding.PendingMessageRowBinding
import dev.jev.wechatmood.memory.MemoryStorage
import dev.jev.wechatmood.memory.PendingDetail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

class PendingMessagesDialog : DialogFragment(), SharedPreferences.OnSharedPreferenceChangeListener {
    companion object {
        private const val CONTACT = "contact"
        private const val TAG = "pending_messages"

        fun open(manager: FragmentManager, key: String) {
            if (manager.findFragmentByTag(TAG) == null) {
                PendingMessagesDialog().apply { arguments = bundleOf(CONTACT to key) }.showNow(manager, TAG)
            }
        }
    }

    private val key by lazy { requireNotNull(requireArguments().getString(CONTACT)) }
    private val dates = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    private var refresh: Job? = null
    private var details: List<PendingDetail>? = null
    private val rows = object : BaseAdapter() {
        override fun getCount() = maxOf(1, details.orEmpty().size)
        override fun getItem(position: Int) = details?.getOrNull(position)
        override fun getItemId(position: Int) = getItem(position)?.message?.id ?: 0L
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = false

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView?.let(PendingMessageRowBinding::bind)
                ?: PendingMessageRowBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            val detail = getItem(position)
            row.source.isVisible = detail != null
            if (detail == null) {
                row.root.gravity = Gravity.CENTER_HORIZONTAL
                row.body.setBackgroundResource(0)
                row.body.text = if (details == null) "正在读取…" else "当前没有待整理的消息"
            } else {
                val message = detail.message
                val own = message.speaker == "我"
                row.root.gravity = if (own) Gravity.RIGHT else Gravity.LEFT
                row.body.setBackgroundResource(if (own) R.drawable.pending_bubble_own else R.drawable.pending_bubble_peer)
                val width = parent.width - parent.paddingLeft - parent.paddingRight - row.root.paddingLeft - row.root.paddingRight
                if (width > 0) row.body.maxWidth = (width * 0.85f).toInt()
                row.source.text = buildString {
                    append(message.speaker).append(" · ").append(dates.format(Date(message.time)))
                    if (detail.supplementalReply) append(" · 待补充的回复")
                    if (!message.complete) append(" · 部分原文")
                }
                row.body.text = message.text
            }
            return row.root
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        MaterialAlertDialogBuilder(requireContext()).setTitle("待整理明细").setAdapter(rows, null)
            .setPositiveButton("关闭", null).create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }

    override fun onStart() {
        super.onStart()
        MemoryStorage.prefs(requireContext()).registerOnSharedPreferenceChangeListener(this)
        load()
    }

    override fun onStop() {
        MemoryStorage.prefs(requireContext()).unregisterOnSharedPreferenceChangeListener(this)
        refresh?.cancel()
        details = null
        rows.notifyDataSetChanged()
        super.onStop()
    }

    override fun onSharedPreferenceChanged(prefs: SharedPreferences, changed: String?) {
        if (changed == null || changed == key) load()
    }

    private fun load() {
        refresh?.cancel()
        val context = requireContext().applicationContext
        val contact = key
        refresh = lifecycleScope.launch {
            details = withContext(Dispatchers.IO) { MemoryStorage.pendingDetails(context, contact) }
            rows.notifyDataSetChanged()
        }
    }
}
