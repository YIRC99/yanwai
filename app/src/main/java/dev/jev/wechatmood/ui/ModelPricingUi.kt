package dev.jev.wechatmood.ui

import android.app.TimePickerDialog
import android.content.Context
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jev.wechatmood.R
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.databinding.DialogBudgetEditorBinding
import dev.jev.wechatmood.databinding.DialogModelPricingBinding
import dev.jev.wechatmood.databinding.DialogPricingHubBinding
import dev.jev.wechatmood.usage.BudgetConfig
import dev.jev.wechatmood.usage.ModelPrice
import dev.jev.wechatmood.usage.OffPeakDiscount
import dev.jev.wechatmood.usage.PriceCurrency
import dev.jev.wechatmood.usage.PriceFormatter
import dev.jev.wechatmood.usage.PricingStorage
import kotlin.math.roundToInt

internal object ModelPricingUi {

    fun openHub(context: Context, recordedModels: List<String>) {
        val ui = DialogPricingHubBinding.inflate(LayoutInflater.from(context))
        var hubDialog: AlertDialog? = null

        fun refreshHub() {
            val prices = PricingStorage.prices(context)
            val budget = PricingStorage.budget(context)
            ui.budgetSummary.text = if (!budget.hasAnyLimit) {
                "未设置 · 点此配置日 / 月预算提醒"
            } else {
                buildList {
                    budget.dailyLimit?.let { add("日 ${PriceFormatter.format(budget.currency, it)}") }
                    budget.monthlyLimit?.let { add("月 ${PriceFormatter.format(budget.currency, it)}") }
                    add(if (budget.notifyOnExceed) "超额通知已开" else "仅界面显示")
                }.joinToString(" · ")
            }

            val candidates = collectModels(recordedModels, prices)
            ui.modelList.removeAllViews()
            ui.modelList.isVisible = candidates.isNotEmpty()
            ui.emptyModels.isVisible = candidates.isEmpty()

            val dp = context.resources.displayMetrics.density
            fun px(v: Int) = (v * dp).roundToInt()

            candidates.forEachIndexed { idx, model ->
                if (idx > 0) {
                    ui.modelList.addView(View(context).apply {
                        setBackgroundColor(context.getColor(R.color.outline_soft))
                    }, LinearLayout.LayoutParams(-1, px(1).coerceAtLeast(1)).apply {
                        marginStart = px(14)
                        marginEnd = px(14)
                    })
                }
                val saved = prices[ModelPrice.normalizeKey(model)]
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = px(58)
                    setPadding(px(14), px(10), px(12), px(10))
                    isClickable = true
                    isFocusable = true
                    val out = android.util.TypedValue()
                    context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
                    setBackgroundResource(out.resourceId)
                }
                val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                col.addView(TextView(context).apply {
                    text = model
                    textSize = 14f
                    setTextColor(context.getColor(R.color.text_primary))
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                col.addView(TextView(context).apply {
                    text = saved?.summaryText() ?: "未设单价"
                    textSize = 12f
                    setTextColor(context.getColor(if (saved != null) R.color.brand_primary else R.color.text_secondary))
                    setPadding(0, px(2), 0, 0)
                })
                row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_chevron)
                    imageTintList = context.getColorStateList(R.color.text_secondary)
                }, LinearLayout.LayoutParams(px(16), px(16)).apply { marginStart = px(6) })
                row.setOnClickListener {
                    openModelEditor(context, model) { refreshHub() }
                }
                ui.modelList.addView(row)
            }
        }

        ui.budgetRow.setOnClickListener { openBudgetEditor(context) { refreshHub() } }
        ui.addModel.setOnClickListener { openModelEditor(context, null) { refreshHub() } }
        refreshHub()

        hubDialog = MaterialAlertDialogBuilder(context)
            .setTitle("单价与预算")
            .setView(ui.root)
            .setPositiveButton("完成", null)
            .show()
        hubDialog.setCanceledOnTouchOutside(true)
    }

    fun openModelEditor(context: Context, model: String?, onChanged: () -> Unit = {}) {
        val existing = model?.let { PricingStorage.find(context, it) }
        val ui = DialogModelPricingBinding.inflate(LayoutInflater.from(context))
        val customModel = model.isNullOrBlank()
        ui.modelNameLayout.isVisible = customModel
        if (!customModel) ui.modelName.setText(model)

        var currency = existing?.currency ?: PriceCurrency.CNY
        ui.currencyGroup.check(if (currency == PriceCurrency.USD) R.id.currencyUsd else R.id.currencyCny)
        ui.currencyGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) currency = if (checkedId == R.id.currencyUsd) PriceCurrency.USD else PriceCurrency.CNY
        }

        if (existing != null) {
            ui.inputPrice.setText(ModelPrice.formatUnit(existing.inputPerMillion))
            existing.cachedPerMillion?.let { ui.cachedPrice.setText(ModelPrice.formatUnit(it)) }
            ui.outputPrice.setText(ModelPrice.formatUnit(existing.outputPerMillion))
        }

        var startMinute = existing?.offPeak?.startMinute ?: 30
        var endMinute = existing?.offPeak?.endMinute ?: 510

        fun refreshTimeButtons() {
            ui.startTimeButton.text = "开始 ${OffPeakDiscount.formatMinute(startMinute)}"
            ui.endTimeButton.text = "结束 ${OffPeakDiscount.formatMinute(endMinute)}"
        }

        fun refreshDiscountHint() {
            val pct = ui.discountPercent.text?.toString()?.trim()?.toIntOrNull()
            ui.discountHint.text = if (pct != null && pct in 1..99) {
                val label = OffPeakDiscount(enabled = true, percent = pct).discountLabel()
                "当前：$label（优惠时段按原价 $pct% 计费）"
            } else {
                "请填写 1–99 之间的整数（如 50 表示 5 折）"
            }
        }

        val offPeakEnabled = existing?.offPeak?.enabled == true
        ui.offPeakSwitch.isChecked = offPeakEnabled
        ui.offPeakBody.isVisible = offPeakEnabled
        ui.discountPercent.setText((existing?.offPeak?.percent ?: 50).toString())
        ui.beijingTimeSwitch.isChecked = existing?.offPeak?.useBeijingTime ?: true
        refreshTimeButtons()
        refreshDiscountHint()

        ui.offPeakSwitch.setOnCheckedChangeListener { _, checked ->
            ui.offPeakBody.isVisible = checked
        }
        ui.presetNight.setOnClickListener {
            startMinute = 30
            endMinute = 510
            ui.discountPercent.setText("50")
            ui.beijingTimeSwitch.isChecked = true
            refreshTimeButtons()
            refreshDiscountHint()
        }
        ui.startTimeButton.setOnClickListener {
            TimePickerDialog(context, { _, h, m ->
                startMinute = h * 60 + m
                refreshTimeButtons()
            }, startMinute / 60, startMinute % 60, true).show()
        }
        ui.endTimeButton.setOnClickListener {
            TimePickerDialog(context, { _, h, m ->
                endMinute = h * 60 + m
                refreshTimeButtons()
            }, endMinute / 60, endMinute % 60, true).show()
        }
        ui.discountPercent.doAfterTextChanged {
            ui.discountLayout.error = null
            refreshDiscountHint()
        }
        ui.inputPrice.doAfterTextChanged { ui.inputPriceLayout.error = null }
        ui.cachedPrice.doAfterTextChanged { ui.cachedPriceLayout.error = null }
        ui.outputPrice.doAfterTextChanged { ui.outputPriceLayout.error = null }
        ui.modelName.doAfterTextChanged { ui.modelNameLayout.error = null }

        val builder = MaterialAlertDialogBuilder(context)
            .setTitle(if (customModel) "添加模型单价" else model)
            .setView(ui.root)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
        if (existing != null && !customModel) {
            builder.setNeutralButton("清除单价") { _, _ ->
                PricingStorage.removePrice(context, existing.model)
                Toast.makeText(context, "已清除「${existing.model}」单价", Toast.LENGTH_SHORT).show()
                onChanged()
            }
        }
        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val targetModel = if (customModel) ui.modelName.text?.toString()?.trim().orEmpty() else model.orEmpty()
                if (targetModel.isBlank()) {
                    ui.modelNameLayout.error = "请填写模型 ID"
                    return@setOnClickListener
                }
                val inputVal = ui.inputPrice.text?.toString()?.trim()?.toDoubleOrNull()
                if (inputVal == null || inputVal < 0.0) {
                    ui.inputPriceLayout.error = "请填写有效的输入单价"
                    return@setOnClickListener
                }
                val cachedRaw = ui.cachedPrice.text?.toString()?.trim().orEmpty()
                val cachedVal = if (cachedRaw.isEmpty()) null else cachedRaw.toDoubleOrNull()
                if (cachedRaw.isNotEmpty() && (cachedVal == null || cachedVal < 0.0)) {
                    ui.cachedPriceLayout.error = "请填写有效的缓存单价或留空"
                    return@setOnClickListener
                }
                val outputVal = ui.outputPrice.text?.toString()?.trim()?.toDoubleOrNull()
                if (outputVal == null || outputVal < 0.0) {
                    ui.outputPriceLayout.error = "请填写有效的输出单价"
                    return@setOnClickListener
                }
                val offPeak = if (ui.offPeakSwitch.isChecked) {
                    if (startMinute == endMinute) {
                        Toast.makeText(context, "优惠时段的开始与结束时间不能相同", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    val pct = ui.discountPercent.text?.toString()?.trim()?.toIntOrNull()
                    if (pct == null || pct !in 1..99) {
                        ui.discountLayout.error = "请填写 1–99 的折扣比例"
                        return@setOnClickListener
                    }
                    OffPeakDiscount(
                        enabled = true,
                        startMinute = startMinute,
                        endMinute = endMinute,
                        percent = pct,
                        useBeijingTime = ui.beijingTimeSwitch.isChecked,
                    )
                } else {
                    OffPeakDiscount(enabled = false)
                }

                PricingStorage.savePrice(
                    context,
                    ModelPrice(
                        model = targetModel,
                        currency = currency,
                        inputPerMillion = inputVal,
                        cachedPerMillion = cachedVal,
                        outputPerMillion = outputVal,
                        offPeak = offPeak,
                    ),
                )
                Toast.makeText(context, "已保存单价", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                onChanged()
            }
        }
        dialog.show()
    }

    fun openBudgetEditor(context: Context, onChanged: () -> Unit = {}) {
        val existing = PricingStorage.budget(context)
        val ui = DialogBudgetEditorBinding.inflate(LayoutInflater.from(context))
        var currency = existing.currency
        ui.currencyGroup.check(if (currency == PriceCurrency.USD) R.id.currencyUsd else R.id.currencyCny)
        ui.currencyGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) currency = if (checkedId == R.id.currencyUsd) PriceCurrency.USD else PriceCurrency.CNY
        }
        existing.dailyLimit?.let { ui.dailyLimit.setText(ModelPrice.formatUnit(it)) }
        existing.monthlyLimit?.let { ui.monthlyLimit.setText(ModelPrice.formatUnit(it)) }
        ui.notifySwitch.isChecked = existing.notifyOnExceed
        ui.dailyLimit.doAfterTextChanged { ui.dailyLayout.error = null }
        ui.monthlyLimit.doAfterTextChanged { ui.monthlyLayout.error = null }

        val builder = MaterialAlertDialogBuilder(context)
            .setTitle("费用预算监控")
            .setView(ui.root)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
        if (existing.hasAnyLimit) {
            builder.setNeutralButton("清除预算") { _, _ ->
                PricingStorage.saveBudget(context, BudgetConfig(currency = currency, notifyOnExceed = ui.notifySwitch.isChecked))
                Toast.makeText(context, "已清除预算限制", Toast.LENGTH_SHORT).show()
                onChanged()
            }
        }
        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val dailyRaw = ui.dailyLimit.text?.toString()?.trim().orEmpty()
                val daily = if (dailyRaw.isEmpty()) null else dailyRaw.toDoubleOrNull()
                if (dailyRaw.isNotEmpty() && (daily == null || daily <= 0.0)) {
                    ui.dailyLayout.error = "请填写大于 0 的数字或留空"
                    return@setOnClickListener
                }
                val monthlyRaw = ui.monthlyLimit.text?.toString()?.trim().orEmpty()
                val monthly = if (monthlyRaw.isEmpty()) null else monthlyRaw.toDoubleOrNull()
                if (monthlyRaw.isNotEmpty() && (monthly == null || monthly <= 0.0)) {
                    ui.monthlyLayout.error = "请填写大于 0 的数字或留空"
                    return@setOnClickListener
                }
                PricingStorage.saveBudget(
                    context,
                    BudgetConfig(
                        currency = currency,
                        dailyLimit = daily,
                        monthlyLimit = monthly,
                        notifyOnExceed = ui.notifySwitch.isChecked,
                    ),
                )
                Toast.makeText(context, "预算设置已保存", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                onChanged()
            }
        }
        dialog.show()
    }

    private fun collectModels(recordedModels: List<String>, prices: Map<String, ModelPrice>): List<String> {
        val seen = LinkedHashMap<String, String>()
        fun add(name: String?) {
            val clean = name?.trim().orEmpty()
            if (clean.isEmpty()) return
            val key = ModelPrice.normalizeKey(clean)
            if (!seen.containsKey(key)) seen[key] = clean
        }
        recordedModels.forEach(::add)
        runCatching { ModulePrefs.replySettings().model }.getOrNull()?.let(::add)
        runCatching { ModulePrefs.analysisSettings()?.intent?.llm?.model }.getOrNull()?.let(::add)
        runCatching { ModulePrefs.analysisSettings()?.api?.model }.getOrNull()?.let(::add)
        prices.values.forEach { add(it.model) }
        return seen.values.toList()
    }
}
