package dev.jev.wechatmood.usage

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.BuildConfig
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.SettingsTransport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal object TokenUsageMonitor {
    const val RECORD = "token_usage_record"
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()
    private val delivery = Executors.newSingleThreadScheduledExecutor { Thread(it, "yanwai-usage-sync") }
    private var scheduled = false
    private lateinit var database: UsageDatabase
    @Volatile private var context: Context? = null

    @Synchronized fun init(ctx: Context) {
        if (context != null) return
        val app = ctx.applicationContext ?: ctx
        database = UsageDatabase(app)
        context = app
        if (app.packageName != BuildConfig.APPLICATION_ID) scheduleDelivery(app)
    }

    /** Called on the HTTP worker, once per response, before application-level parsing/retries. */
    fun record(model: String, usage: TokenUsage, scope: UsageScope) {
        val app = context ?: return
        try {
            database.insert(UsageEvent(UUID.randomUUID().toString(), System.currentTimeMillis(), model.take(256), usage, scope))
            if (app.packageName == BuildConfig.APPLICATION_ID) {
                revision.update { it + 1 }
                BudgetNotifier.checkAsync(app)
            } else {
                scheduleDelivery(app)
            }
        } catch (e: Exception) {
            MoodLog.w("TOKEN_USAGE_WRITE_FAILED ${e.javaClass.simpleName}")
        }
    }

    fun snapshot(
        query: UsageQuery,
        prices: Map<String, ModelPrice> = emptyMap(),
        budget: BudgetConfig = BudgetConfig(),
    ) = database.snapshot(query, prices, budget)

    fun budgetMeters(
        ctx: Context,
        prices: Map<String, ModelPrice>,
        budget: BudgetConfig,
        today: LocalDate,
        month: YearMonth,
        zone: ZoneId,
    ): List<BudgetMeter> {
        init(ctx)
        return database.budgetMeters(prices, budget, today, month, zone)
    }

    @Synchronized private fun scheduleDelivery(app: Context, delaySeconds: Long = 0L) {
        if (scheduled) return
        scheduled = true
        delivery.schedule({
            synchronized(this) { scheduled = false }
            try {
                val batch = database.pending()
                for (event in batch) {
                    val data = Bundle().apply {
                        putLong("at", event.at)
                        putString("model", event.model)
                        putString("kind", event.scope.kind.name)
                        putString("chat", event.scope.key)
                        putString("label", event.scope.label)
                        putString("action", event.scope.action)
                        event.usage.input?.let { putLong("input", it) }
                        event.usage.output?.let { putLong("output", it) }
                        event.usage.cached?.let { putLong("cached", it) }
                        event.usage.total?.let { putLong("total", it) }
                    }
                    val ack = SettingsTransport.call(app, RECORD, event.id, data)
                    check(ack?.getBoolean("saved") == true)
                    database.delivered(event.id)
                }
                if (batch.isNotEmpty()) scheduleDelivery(app)
            } catch (e: Exception) {
                MoodLog.w("TOKEN_USAGE_SYNC_PENDING ${e.javaClass.simpleName}")
                scheduleDelivery(app, delaySeconds = 60)
            }
        }, delaySeconds, TimeUnit.SECONDS)
    }

    /** Called by the module's UID-checked provider or bound service. UUID makes a lost ack replayable. */
    fun receive(id: String?, data: Bundle): Bundle {
        val eventId = UUID.fromString(id).toString()
        val model = requireNotNull(data.getString("model")).take(256)
        fun count(key: String) = data.getLong(key, -1L).takeIf { it >= 0L }
        val at = data.getLong("at")
        require(at > 0L)
        val kind = ChatKind.read(data.getString("kind"))
        val scope = UsageScope(kind, data.getString("chat").orEmpty().take(100),
            data.getString("label").orEmpty().take(80).ifBlank { kind.title }, data.getString("action").orEmpty().take(40))
        database.insert(UsageEvent(eventId, at, model, TokenUsage(count("input"), count("output"),
            count("cached"), count("total")), scope))
        revision.update { it + 1 }
        context?.let(BudgetNotifier::checkAsync)
        return Bundle().apply { putBoolean("saved", true) }
    }
}
