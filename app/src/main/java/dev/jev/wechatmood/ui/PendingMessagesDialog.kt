package dev.jev.wechatmood.ui

import android.app.Dialog
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.LruCache
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jev.wechatmood.R
import dev.jev.wechatmood.databinding.PendingMessageRowBinding
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.MemoryImages
import dev.jev.wechatmood.memory.MemoryStorage
import dev.jev.wechatmood.memory.PendingDetail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

class PendingMessagesDialog : DialogFragment(), SharedPreferences.OnSharedPreferenceChangeListener {
    companion object {
        private const val CONTACT = "contact"
        private const val TRACK = "track"
        private const val TAG = "pending_messages"
        private const val THUMBNAIL_BYTES = 8 * 1024 * 1024

        fun open(manager: FragmentManager, key: String, track: LearningTrack = LearningTrack.PROFILE) {
            if (manager.findFragmentByTag(TAG) == null) {
                PendingMessagesDialog().apply {
                    arguments = bundleOf(CONTACT to key, TRACK to track.name)
                }.showNow(manager, TAG)
            }
        }
    }

    private val key by lazy { requireNotNull(requireArguments().getString(CONTACT)) }
    private val track by lazy {
        arguments?.getString(TRACK)?.let { name -> runCatching { LearningTrack.valueOf(name) }.getOrNull() }
            ?: LearningTrack.PROFILE
    }
    private val dates = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    private var refresh: Job? = null
    private var details: List<PendingDetail>? = null
    private val thumbnails = object : LruCache<String, Bitmap>(THUMBNAIL_BYTES) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val missingImages = LruCache<String, Boolean>(64)
    private val imageReads = Semaphore(2)
    private val imageJobs = mutableSetOf<Job>()
    private var imagePreview: Dialog? = null
    private var previewToken: String? = null
    private var previewJob: Job? = null
    private class RowState(var imageJob: Job? = null)
    private val rows = object : BaseAdapter() {
        override fun getCount() = maxOf(1, details.orEmpty().size)
        override fun getItem(position: Int) = details?.getOrNull(position)
        override fun getItemId(position: Int) = getItem(position)?.message?.id ?: 0L
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = false

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView?.let(PendingMessageRowBinding::bind)
                ?: PendingMessageRowBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            val state = (row.root.tag as? RowState) ?: RowState().also { row.root.tag = it }
            state.imageJob?.cancel()
            state.imageJob = null
            row.image.setImageDrawable(null)
            row.image.isVisible = false
            row.image.setOnClickListener(null)
            row.image.contentDescription = null
            row.body.isVisible = true
            row.body.maxWidth = Int.MAX_VALUE
            row.source.text = ""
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
                val background = if (own) R.drawable.pending_bubble_own else R.drawable.pending_bubble_peer
                row.body.setBackgroundResource(background)
                row.image.setBackgroundResource(background)
                val width = parent.width - parent.paddingLeft - parent.paddingRight - row.root.paddingLeft - row.root.paddingRight
                if (width > 0) row.body.maxWidth = (width * 0.85f).toInt()
                val imageMax = (240 * parent.resources.displayMetrics.density).toInt()
                row.image.maxWidth = if (width > 0) minOf(imageMax, (width * 0.85f).toInt()) else imageMax
                row.source.text = buildString {
                    append(message.speaker).append(" · ").append(dates.format(Date(message.time)))
                    if (message.voice) append(" · 语音转文字")
                    if (detail.supplementalReply) append(" · 待补充的回复")
                    if (!message.complete) append(" · 部分原文")
                }
                row.body.text = message.text
                message.image?.let { token ->
                    row.image.contentDescription = "${row.source.text}，查看聊天图片"
                    row.image.setOnClickListener { preview(token, row.source.text.toString()) }
                    fun bind(bitmap: Bitmap?) {
                        row.image.setImageBitmap(bitmap)
                        row.image.isVisible = bitmap != null
                        row.body.isVisible = bitmap == null
                        row.body.text = if (bitmap == null) "图片暂不可查看" else ""
                    }
                    val bitmap = thumbnails.get(token)
                    when {
                        bitmap != null -> bind(bitmap)
                        missingImages.get(token) == true -> bind(null)
                        else -> {
                            row.body.text = "正在读取图片…"
                            val context = parent.context.applicationContext
                            val job = lifecycleScope.launch {
                                val thumbnail = withContext(Dispatchers.IO) {
                                    imageReads.withPermit {
                                        runCatching { MemoryImages.read(context, key, token)?.let { decode(it, 640) } }.getOrNull()
                                    }
                                }
                                if (thumbnail == null) missingImages.put(token, true) else thumbnails.put(token, thumbnail)
                                bind(thumbnail)
                            }
                            state.imageJob = job
                            imageJobs.add(job)
                            job.invokeOnCompletion { imageJobs.remove(job) }
                        }
                    }
                }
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
        (dialog as? androidx.appcompat.app.AlertDialog)?.listView?.apply {
            setItemsCanFocus(true)
            divider = null
            dividerHeight = 0
        }
        MemoryStorage.prefs(requireContext()).registerOnSharedPreferenceChangeListener(this)
        load()
    }

    override fun onStop() {
        MemoryStorage.prefs(requireContext()).unregisterOnSharedPreferenceChangeListener(this)
        refresh?.cancel()
        imageJobs.toList().forEach { it.cancel() }
        imageJobs.clear()
        previewJob?.cancel()
        imagePreview?.dismiss()
        imagePreview = null
        thumbnails.evictAll()
        missingImages.evictAll()
        details = null
        rows.notifyDataSetChanged()
        super.onStop()
    }

    override fun onSharedPreferenceChanged(prefs: SharedPreferences, changed: String?) {
        if (changed == null || changed == key) load()
    }

    private fun load() {
        refresh?.cancel()
        imageJobs.toList().forEach { it.cancel() }
        imageJobs.clear()
        val context = requireContext().applicationContext
        val contact = key
        refresh = lifecycleScope.launch {
            details = withContext(Dispatchers.IO) { MemoryStorage.pendingDetails(context, contact, track) }
            val images = details.orEmpty().mapNotNull { it.message.image }.toSet()
            thumbnails.snapshot().keys.filterNot { it in images }.forEach { thumbnails.remove(it) }
            missingImages.snapshot().keys.filterNot { it in images }.forEach { missingImages.remove(it) }
            if (previewToken != null && previewToken !in images) imagePreview?.dismiss()
            rows.notifyDataSetChanged()
        }
    }

    private fun preview(token: String, source: String) {
        previewJob?.cancel()
        imagePreview?.dismiss()
        val context = requireContext()
        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "$source，聊天图片"
        }
        val state = TextView(context).apply {
            text = "正在读取图片…"
            gravity = Gravity.CENTER
            setTextColor(context.getColor(R.color.text_secondary))
        }
        val content = FrameLayout(context).apply {
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            addView(image, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(state, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * 0.6f).toInt())
        }
        val preview = MaterialAlertDialogBuilder(context).setTitle("聊天图片").setView(content)
            .setPositiveButton("关闭", null).create()
        preview.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        var loadImage: Job? = null
        preview.setOnDismissListener {
            loadImage?.cancel()
            image.setImageDrawable(null)
            if (imagePreview === preview) {
                imagePreview = null
                previewToken = null
                previewJob = null
            }
        }
        imagePreview = preview
        previewToken = token
        preview.show()
        // AlertDialog owns the custom panel's layout; set its child's height after attachment.
        content.layoutParams = content.layoutParams.apply { height = (resources.displayMetrics.heightPixels * 0.6f).toInt() }
        val app = context.applicationContext
        loadImage = lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                imageReads.withPermit {
                    runCatching { MemoryImages.read(app, key, token)?.let { decode(it, 2048) } }.getOrNull()
                }
            }
            if (bitmap == null) state.text = "图片暂不可查看" else {
                image.setImageBitmap(bitmap)
                state.isVisible = false
            }
        }
        previewJob = loadImage
    }

    private fun decode(bytes: ByteArray, maximum: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maximum) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}
