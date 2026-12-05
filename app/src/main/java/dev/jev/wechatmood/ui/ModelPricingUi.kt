package dev.jev.wechatmood.ui

import android.app.TimePickerDialog
import android.content.Context
import android.content.res.ColorStateList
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
import dev.jev.wechatmood.databinding.DialogTimeRuleBinding
import dev.jev.wechatmood.usage.BudgetConfig
import dev.jev.wechatmood.usage.ModelPrice
import dev.jev.wechatmood.usage.PriceCurrency
import dev.jev.wechatmood.usage.PriceFormatter
import dev.jev.wechatmood.usage.PricingStorage
import dev.jev.wechatmood.usage.TimePriceRule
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

        val rules = existing?.timeRules.orEmpty().toMutableList()
        val dp = context.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).roundToInt()

        fun renderRules() {
            ui.timeRulesList.removeAllViews()
            ui.timeRulesList.isVisible = rules.isNotEmpty()
            ui.timeRulesHint.text = if (rules.isEmpty()) {
                "未添加时全天按 100% 计费；支持添加多个时段（低价折扣或高峰上浮）。"
            } else {
                "命中多个时段时按顺序取第一条；其余时间按 100% 计费。点时段可修改。"
            }
            rules.forEachIndexed { idx, rule ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.surface_panel)
                    setPadding(px(12), px(8), px(6), px(8))
                    isClickable = true
                    isFocusable = true
                }
                val (fgColor, bgColor) = when {
                    rule.percent < 100 -> R.color.status_success to R.color.status_success_bg
                    rule.percent > 100 -> R.color.status_warning to R.color.status_warning_bg
                    else -> R.color.status_neutral to R.color.status_neutral_bg
                }
                val info = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                val line1 = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                line1.addView(TextView(context).apply {
                    text = rule.windowLabel()
                    textSize = 14f
                    fontFeatureSettings = "tnum"
                    setTextColor(context.getColor(R.color.text_primary))
                })
                line1.addView(TextView(context).apply {
                    text = "${rule.percent}% 计费"
                    textSize = 11f
                    setTextColor(context.getColor(fgColor))
                    setBackgroundResource(R.drawable.badge_pill)
                    backgroundTintList = ColorStateList.valueOf(context.getColor(bgColor))
                    setPadding(px(8), px(2), px(8), px(2))
                }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = px(8) })
                info.addView(line1)
                info.addView(TextView(context).apply {
                    text = if (rule.useBeijingTime) "北京时间 (UTC+8)" else "手机本地时区"
                    textSize = 11f
                    setTextColor(context.getColor(R.color.text_secondary))
                    setPadding(0, px(2), 0, 0)
                })
                row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))

                val removeBtn = TextView(context).apply {
                    text = "删除"
                    textSize = 12f
                    gravity = Gravity.CENTER
                    minHeight = px(36)
                    setPadding(px(10), 0, px(10), 0)
                    setTextColor(context.getColor(R.color.status_error))
                    val out = android.util.TypedValue()
                    context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, out, true)
                    setBackgroundResource(out.resourceId)
                    setOnClickListener {
                        rules.removeAt(idx)
                        renderRules()
                    }
                }
                row.addView(removeBtn)
                row.setOnClickListener {
                    openTimeRuleEditor(context, rule) { updated ->
                        rules[idx] = updated
                        renderRules()
                    }
                }
                ui.timeRulesList.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                    if (idx > 0) topMargin = px(8)
                })
            }
        }

        ui.addTimeRule.setOnClickListener {
            openTimeRuleEditor(context, null) { added ->
                rules.add(added)
                renderRules()
            }
        }
        renderRules()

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

                PricingStorage.savePrice(
                    context,
                    ModelPrice(
                        model = targetModel,
                        currency = currency,
                        inputPerMillion = inputVal,
                        cachedPerMillion = cachedVal,
                        outputPerMillion = outputVal,
                        timeRules = rules.toList(),
                    ),
                )
                Toast.makeText(context, "已保存单价", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                onChanged()
            }
        }
        dialog.show()
    }

    private fun openTimeRuleEditor(context: Context, existing: TimePriceRule?, onSave: (TimePriceRule) -> Unit) {
        val ui = DialogTimeRuleBinding.inflate(LayoutInflater.from(context))
        var startMinute = existing?.startMinute ?: 30
        var endMinute = existing?.endMinute ?: 510

        fun refreshTimeButtons() {
            ui.startTimeButton.text = "开始 ${TimePriceRule.formatMinute(startMinute)}"
            ui.endTimeButton.text = "结束 ${TimePriceRule.formatMinute(endMinute)}"
        }

        fun refreshPercentHint() {
            val pct = ui.percentInput.text?.toString()?.trim()?.toIntOrNull()
            ui.percentHint.text = when {
                pct == null || pct !in TimePriceRule.MIN_PERCENT..TimePriceRule.MAX_PERCENT ->
                    "请填写 ${TimePriceRule.MIN_PERCENT}–${TimePriceRule.MAX_PERCENT} 之间的整数"
                pct < 100 -> "按原价 $pct% 计费（优惠 ${100 - pct}%）"
                pct > 100 -> "按原价 $pct% 计费（上浮 ${pct - 100}%）"
                else -> "按原价 100% 计费"
            }
        }

        ui.percentInput.setText((existing?.percent ?: 50).toString())
        ui.beijingTimeSwitch.isChecked = existing?.useBeijingTime ?: true
        refreshTimeButtons()
        refreshPercentHint()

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
        listOf(ui.quick50 to 50, ui.quick75 to 75, ui.quick120 to 120, ui.quick150 to 150).forEach { (btn, pct) ->
            btn.setOnClickListener {
                ui.percentInput.setText(pct.toString())
                ui.percentInput.setSelection(ui.percentInput.length())
            }
        }
        ui.percentInput.doAfterTextChanged {
            ui.percentLayout.error = null
            refreshPercentHint()
        }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(if (existing == null) "添加计费时段" else "编辑计费时段")
            .setView(ui.root)
            .setPositiveButton("确定", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (startMinute == endMinute) {
                    Toast.makeText(context, "开始时间与结束时间不能相同", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val pct = ui.percentInput.text?.toString()?.trim()?.toIntOrNull()
                if (pct == null || pct !in TimePriceRule.MIN_PERCENT..TimePriceRule.MAX_PERCENT) {
                    ui.percentLayout.error = "请填写 ${TimePriceRule.MIN_PERCENT}–${TimePriceRule.MAX_PERCENT} 的百分比"
                    return@setOnClickListener
                }
                onSave(TimePriceRule(startMinute, endMinute, pct, ui.beijingTimeSwitch.isChecked))
                dialog.dismiss()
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
