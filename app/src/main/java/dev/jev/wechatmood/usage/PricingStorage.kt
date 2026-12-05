package dev.jev.wechatmood.usage

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

internal object PricingStorage {
    private const val FILE = "yanwai_model_pricing"
    private const val KEY_PRICES = "prices_json"
    private const val KEY_BUDGET = "budget_json"
    private const val KEY_DAILY_ALERT = "budget_alert_day"
    private const val KEY_MONTHLY_ALERT = "budget_alert_month"

    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun prices(context: Context): Map<String, ModelPrice> {
        val raw = prefs(context).getString(KEY_PRICES, null) ?: return emptyMap()
        return runCatching {
            val array = JSONArray(raw)
            buildMap {
                for (i in 0 until array.length()) {
                    val item = ModelPrice.fromJson(array.getJSONObject(i)) ?: continue
                    put(ModelPrice.normalizeKey(item.model), item)
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun find(context: Context, model: String): ModelPrice? =
        prices(context)[ModelPrice.normalizeKey(model)]

    fun savePrice(context: Context, price: ModelPrice) {
        val all = prices(context).toMutableMap()
        all[ModelPrice.normalizeKey(price.model)] = price
        writePrices(context, all.values.sortedBy { it.model.lowercase() })
    }

    fun removePrice(context: Context, model: String) {
        val all = prices(context).toMutableMap()
        if (all.remove(ModelPrice.normalizeKey(model)) != null) {
            writePrices(context, all.values.sortedBy { it.model.lowercase() })
        }
    }

    private fun writePrices(context: Context, list: List<ModelPrice>) {
        val array = JSONArray()
        list.forEach { array.put(it.toJson()) }
        prefs(context).edit().putString(KEY_PRICES, array.toString()).apply()
        revision.update { it + 1 }
    }

    fun budget(context: Context): BudgetConfig {
        val raw = prefs(context).getString(KEY_BUDGET, null) ?: return BudgetConfig()
        return runCatching { BudgetConfig.fromJson(JSONObject(raw)) }.getOrDefault(BudgetConfig())
    }

    fun saveBudget(context: Context, config: BudgetConfig) {
        prefs(context).edit()
            .putString(KEY_BUDGET, config.toJson().toString())
            .remove(KEY_DAILY_ALERT)
            .remove(KEY_MONTHLY_ALERT)
            .apply()
        revision.update { it + 1 }
    }

    fun alertedDay(context: Context): String? = prefs(context).getString(KEY_DAILY_ALERT, null)
    fun markDayAlerted(context: Context, day: String) {
        prefs(context).edit().putString(KEY_DAILY_ALERT, day).apply()
    }

    fun alertedMonth(context: Context): String? = prefs(context).getString(KEY_MONTHLY_ALERT, null)
    fun markMonthAlerted(context: Context, month: String) {
        prefs(context).edit().putString(KEY_MONTHLY_ALERT, month).apply()
    }
}
