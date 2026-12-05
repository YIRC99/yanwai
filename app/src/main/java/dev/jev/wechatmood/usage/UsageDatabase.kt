package dev.jev.wechatmood.usage

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

internal data class UsageSummary(
    val responses: Long, val total: Long?, val input: Long?, val output: Long?, val cached: Long?,
    val totalReports: Long, val inputReports: Long, val outputReports: Long, val cacheReports: Long,
    val pairedHits: Long?, val pairedInput: Long?,
)
internal data class UsageSnapshot(
    val summary: UsageSummary,
    val recent: List<UsageEvent>,
    val trend: List<UsagePoint>,
    val calendar: List<UsagePoint>,
    val chats: List<UsageChat>,
    val actions: List<UsageAction> = emptyList(),
    val models: List<UsageModel> = emptyList(),
    val cost: CostTotals = CostTotals(),
    val actionCosts: Map<String, CostTotals> = emptyMap(),
    val chatCosts: Map<Pair<ChatKind, String>, CostTotals> = emptyMap(),
    val modelCosts: Map<String, CostTotals> = emptyMap(),
    val recentCosts: Map<String, CallCost> = emptyMap(),
    val budgetMeters: List<BudgetMeter> = emptyList(),
    val knownModels: List<String> = emptyList(),
)

internal object UsageSql {
    const val CREATE = """CREATE TABLE usage_event (
        id TEXT NOT NULL PRIMARY KEY, at_ms INTEGER NOT NULL, model TEXT NOT NULL,
        input INTEGER, output INTEGER, cached INTEGER, total INTEGER,
        kind TEXT NOT NULL DEFAULT 'UNKNOWN', chat_key TEXT NOT NULL DEFAULT '',
        label TEXT NOT NULL DEFAULT '未分类', action TEXT NOT NULL DEFAULT '')"""
    val migrateV1 = listOf("kind TEXT NOT NULL DEFAULT 'UNKNOWN'", "chat_key TEXT NOT NULL DEFAULT ''",
        "label TEXT NOT NULL DEFAULT '未分类'", "action TEXT NOT NULL DEFAULT ''").map { "ALTER TABLE usage_event ADD COLUMN $it" }
    const val INSERT = """INSERT OR IGNORE INTO usage_event(id, at_ms, model, input, output, cached, total,
        kind, chat_key, label, action) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
    const val SUMMARY = """SELECT COUNT(*), SUM(total), SUM(input), SUM(output), SUM(cached),
        COUNT(total), COUNT(input), COUNT(output), COUNT(cached),
        SUM(CASE WHEN cached BETWEEN 0 AND input THEN cached END),
        SUM(CASE WHEN cached BETWEEN 0 AND input THEN input END)
        FROM usage_event"""
    const val FIELDS = "SELECT id, at_ms, model, input, output, cached, total, kind, chat_key, label, action FROM usage_event"
    const val COST_FIELDS = "SELECT at_ms, model, input, output, cached, kind, chat_key, action FROM usage_event"
    const val RECENT_ORDER = " ORDER BY at_ms DESC, rowid DESC LIMIT 20"
    const val CHATS = "SELECT kind, chat_key, label, COUNT(*), SUM(total), MAX(at_ms) FROM usage_event"
    const val CHAT_ORDER = " GROUP BY kind, chat_key ORDER BY SUM(total) DESC, COUNT(*) DESC, label, chat_key"
    const val ACTIONS = "SELECT action, COUNT(*), SUM(total), SUM(cached) FROM usage_event"
    const val ACTION_ORDER = " GROUP BY action ORDER BY SUM(total) DESC, COUNT(*) DESC, action"
    const val MODELS = "SELECT model, COUNT(*), SUM(total) FROM usage_event"
    const val MODEL_ORDER = " GROUP BY model ORDER BY SUM(total) DESC, COUNT(*) DESC, model"
    const val KNOWN_MODELS = "SELECT model FROM usage_event WHERE model != '' GROUP BY model ORDER BY MAX(at_ms) DESC, model"

    fun where(filter: UsageFilter) = buildString {
        append(" WHERE at_ms >= ? AND at_ms < ?")
        if (filter.kind != null) append(" AND kind = ?")
        if (filter.chat != null) append(" AND chat_key = ?")
        if (filter.action != null) append(" AND action = ?")
    }
    fun args(start: Long, end: Long, filter: UsageFilter) =
        listOfNotNull(start.toString(), end.toString(), filter.kind?.name, filter.chat, filter.action).toTypedArray()

    fun buckets(bins: List<UsageBin>, filter: UsageFilter): String {
        require(bins.isNotEmpty())
        val bucket = if (bins.size == 1) "0" else buildString {
            append("CASE")
            bins.dropLast(1).forEachIndexed { index, bin -> append(" WHEN at_ms < ${bin.end} THEN $index") }
            append(" ELSE ${bins.lastIndex} END")
        }
        return "SELECT $bucket AS bucket, COUNT(*), SUM(total), SUM(input), SUM(output), SUM(cached) FROM usage_event" +
            where(filter) + " GROUP BY bucket"
    }
}

/** In the module this is the ledger. In WeChat it holds only rows awaiting delivery. */
internal class UsageDatabase(context: Context) : SQLiteOpenHelper(context, "yanwai_token_usage.db", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(UsageSql.CREATE)
        db.execSQL("CREATE INDEX usage_time ON usage_event(at_ms)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) UsageSql.migrateV1.forEach { db.execSQL(it) }
    }

    fun insert(event: UsageEvent) {
        val usage = event.usage
        writableDatabase.execSQL(UsageSql.INSERT, arrayOf<Any?>(event.id, event.at, event.model,
            usage.input, usage.output, usage.cached, usage.total, event.scope.kind.name, event.scope.key,
            event.scope.label, event.scope.action))
    }

    fun pending(): List<UsageEvent> = readableDatabase.rawQuery(
        "${UsageSql.FIELDS} ORDER BY at_ms, rowid LIMIT 32", null).use { it.events() }

    fun delivered(id: String) {
        writableDatabase.delete("usage_event", "id = ?", arrayOf(id))
    }

    fun knownModels(): List<String> = readableDatabase.rawQuery(UsageSql.KNOWN_MODELS, null).use { c ->
        buildList { while (c.moveToNext()) add(c.getString(0)) }
    }

    fun budgetMeters(
        prices: Map<String, ModelPrice>,
        budget: BudgetConfig,
        today: LocalDate,
        month: YearMonth,
        zone: ZoneId,
    ): List<BudgetMeter> {
        if (!budget.hasAnyLimit || prices.isEmpty()) return emptyList()
        val db = readableDatabase
        return buildBudgetMeters(db, prices, budget, today, month, zone)
    }

    fun snapshot(
        query: UsageQuery,
        prices: Map<String, ModelPrice> = emptyMap(),
        budget: BudgetConfig = BudgetConfig(),
    ): UsageSnapshot {
        val filter = query.filter
        val where = UsageSql.where(filter)
        val args = UsageSql.args(query.start, query.end, filter)
        val db = readableDatabase
        db.beginTransactionNonExclusive()
        try {
            val summary = db.rawQuery(UsageSql.SUMMARY + where, args).use { c ->
                check(c.moveToFirst())
                UsageSummary(c.getLong(0), c.number(1), c.number(2), c.number(3), c.number(4),
                    c.getLong(5), c.getLong(6), c.getLong(7), c.getLong(8), c.number(9), c.number(10))
            }
            val rows = db.rawQuery(UsageSql.FIELDS + where + UsageSql.RECENT_ORDER, args).use { it.events() }
            val first = if (query.period == UsagePeriod.ALL) db.rawQuery("SELECT MIN(at_ms) FROM usage_event" + where, args)
                .use { it.moveToFirst(); it.number(0) } else null
            val trend = points(db, query.trendBins(first), filter)
            val calendar = points(db, query.monthBins(), filter)
            // Keep sibling conversations available in the picker after a conversation is selected.
            val siblings = filter.copy(chat = null)
            val chats = db.rawQuery(UsageSql.CHATS + UsageSql.where(siblings) + UsageSql.CHAT_ORDER,
                UsageSql.args(query.start, query.end, siblings)).use { c -> buildList {
                while (c.moveToNext()) add(UsageChat(ChatKind.read(c.getString(0)), c.getString(1), c.getString(2),
                    c.getLong(3), c.number(4)))
            } }
            // Keep sibling features visible so tapping another feature switches cleanly.
            val actionScope = filter.copy(action = null)
            val actions = db.rawQuery(UsageSql.ACTIONS + UsageSql.where(actionScope) + UsageSql.ACTION_ORDER,
                UsageSql.args(query.start, query.end, actionScope)).use { c -> buildList {
                while (c.moveToNext()) add(UsageAction(c.getString(0), c.getLong(1), c.number(2), c.number(3)))
            } }
            val models = db.rawQuery(UsageSql.MODELS + where + UsageSql.MODEL_ORDER, args).use { c -> buildList {
                while (c.moveToNext()) add(UsageModel(c.getString(0), c.getLong(1), c.number(2)))
            } }
            val known = db.rawQuery(UsageSql.KNOWN_MODELS, null).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0)) }
            }

            // Compute exact per-event costs (including off-peak discounts) when any model price exists.
            val totalAcc = CostAccumulator()
            val modelAccs = mutableMapOf<String, CostAccumulator>()
            val actionAccs = mutableMapOf<String, CostAccumulator>()
            val chatAccs = mutableMapOf<Pair<ChatKind, String>, CostAccumulator>()
            val recentCosts = mutableMapOf<String, CallCost>()
            if (prices.isNotEmpty()) {
                db.rawQuery(UsageSql.COST_FIELDS + where, args).use { c ->
                    while (c.moveToNext()) {
                        val atMs = c.getLong(0)
                        val model = c.getString(1)
                        val usage = TokenUsage(c.number(2), c.number(3), c.number(4), null)
                        val price = prices[ModelPrice.normalizeKey(model)]
                        totalAcc.add(price, atMs, usage, query.zone)
                        modelAccs.getOrPut(model) { CostAccumulator() }.add(price, atMs, usage, query.zone)
                    }
                }
                db.rawQuery(
                    UsageSql.COST_FIELDS + UsageSql.where(actionScope),
                    UsageSql.args(query.start, query.end, actionScope),
                ).use { c ->
                    while (c.moveToNext()) {
                        val atMs = c.getLong(0)
                        val model = c.getString(1)
                        val usage = TokenUsage(c.number(2), c.number(3), c.number(4), null)
                        val action = c.getString(7)
                        val price = prices[ModelPrice.normalizeKey(model)]
                        actionAccs.getOrPut(action) { CostAccumulator() }.add(price, atMs, usage, query.zone)
                    }
                }
                db.rawQuery(
                    UsageSql.COST_FIELDS + UsageSql.where(siblings),
                    UsageSql.args(query.start, query.end, siblings),
                ).use { c ->
                    while (c.moveToNext()) {
                        val atMs = c.getLong(0)
                        val model = c.getString(1)
                        val usage = TokenUsage(c.number(2), c.number(3), c.number(4), null)
                        val kind = ChatKind.read(c.getString(5))
                        val chatKey = c.getString(6)
                        val price = prices[ModelPrice.normalizeKey(model)]
                        chatAccs.getOrPut(kind to chatKey) { CostAccumulator() }.add(price, atMs, usage, query.zone)
                    }
                }
                for (event in rows) {
                    val price = prices[ModelPrice.normalizeKey(event.model)] ?: continue
                    price.calculate(event.at, event.usage, query.zone)?.let { recentCosts[event.id] = it }
                }
            }
            val meters = if (budget.hasAnyLimit && prices.isNotEmpty()) {
                buildBudgetMeters(db, prices, budget, query.today, YearMonth.from(query.today), query.zone)
            } else emptyList()

            db.setTransactionSuccessful()
            return UsageSnapshot(
                summary = summary,
                recent = rows,
                trend = trend,
                calendar = calendar,
                chats = chats,
                actions = actions,
                models = models,
                cost = totalAcc.build(),
                actionCosts = actionAccs.mapValues { it.value.build() },
                chatCosts = chatAccs.mapValues { it.value.build() },
                modelCosts = modelAccs.mapValues { it.value.build() },
                recentCosts = recentCosts,
                budgetMeters = meters,
                knownModels = known,
            )
        } finally {
            db.endTransaction()
        }
    }

    private fun buildBudgetMeters(
        db: SQLiteDatabase,
        prices: Map<String, ModelPrice>,
        budget: BudgetConfig,
        today: LocalDate,
        month: YearMonth,
        zone: ZoneId,
    ): List<BudgetMeter> = buildList {
        budget.dailyLimit?.takeIf { it > 0.0 }?.let { limit ->
            val start = today.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val spent = rangeCost(db, start, end, prices, zone).amountIn(budget.currency)
            add(BudgetMeter("今日预算", budget.currency, spent, limit))
        }
        budget.monthlyLimit?.takeIf { it > 0.0 }?.let { limit ->
            val start = month.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val end = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val spent = rangeCost(db, start, end, prices, zone).amountIn(budget.currency)
            add(BudgetMeter("本月预算", budget.currency, spent, limit))
        }
    }

    private fun rangeCost(
        db: SQLiteDatabase,
        start: Long,
        end: Long,
        prices: Map<String, ModelPrice>,
        zone: ZoneId,
    ): CostTotals {
        val acc = CostAccumulator()
        val filter = UsageFilter()
        db.rawQuery(UsageSql.COST_FIELDS + UsageSql.where(filter), UsageSql.args(start, end, filter)).use { c ->
            while (c.moveToNext()) {
                val atMs = c.getLong(0)
                val model = c.getString(1)
                val usage = TokenUsage(c.number(2), c.number(3), c.number(4), null)
                acc.add(prices[ModelPrice.normalizeKey(model)], atMs, usage, zone)
            }
        }
        return acc.build()
    }

    private fun points(db: SQLiteDatabase, bins: List<UsageBin>, filter: UsageFilter): List<UsagePoint> {
        val points = bins.map { UsagePoint(it) }.toMutableList()
        db.rawQuery(UsageSql.buckets(bins, filter), UsageSql.args(bins.first().start, bins.last().end, filter)).use { c ->
            while (c.moveToNext()) {
                val i = c.getInt(0)
                points[i] = UsagePoint(bins[i], c.getLong(1), c.number(2), c.number(3), c.number(4), c.number(5))
            }
        }
        return points
    }

    private fun Cursor.events(): List<UsageEvent> = buildList {
        while (moveToNext()) add(UsageEvent(getString(0), getLong(1), getString(2),
            TokenUsage(number(3), number(4), number(5), number(6)),
            UsageScope(ChatKind.read(getString(7)), getString(8), getString(9), getString(10))))
    }
    private fun Cursor.number(index: Int): Long? = if (isNull(index)) null else getLong(index)
}
