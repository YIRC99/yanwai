package dev.jev.wechatmood.usage

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

internal data class UsageSummary(
    val responses: Long, val total: Long?, val input: Long?, val output: Long?, val cached: Long?,
    val totalReports: Long, val inputReports: Long, val outputReports: Long, val cacheReports: Long,
    val pairedHits: Long?, val pairedInput: Long?,
)
internal data class UsageSnapshot(val summary: UsageSummary, val recent: List<UsageEvent>)

internal object UsageSql {
    const val CREATE = """CREATE TABLE usage_event (
        id TEXT NOT NULL PRIMARY KEY, at_ms INTEGER NOT NULL, model TEXT NOT NULL,
        input INTEGER, output INTEGER, cached INTEGER, total INTEGER)"""
    const val INSERT = "INSERT OR IGNORE INTO usage_event(id, at_ms, model, input, output, cached, total) VALUES (?, ?, ?, ?, ?, ?, ?)"
    const val SUMMARY = """SELECT COUNT(*), SUM(total), SUM(input), SUM(output), SUM(cached),
        COUNT(total), COUNT(input), COUNT(output), COUNT(cached),
        SUM(CASE WHEN cached BETWEEN 0 AND input THEN cached END),
        SUM(CASE WHEN cached BETWEEN 0 AND input THEN input END)
        FROM usage_event WHERE at_ms >= ?"""
    const val FIELDS = "SELECT id, at_ms, model, input, output, cached, total FROM usage_event"
    const val RECENT = "$FIELDS WHERE at_ms >= ? ORDER BY at_ms DESC, rowid DESC LIMIT 20"
}

/** In the module this is the ledger. In WeChat it holds only rows awaiting delivery. */
internal class UsageDatabase(context: Context) : SQLiteOpenHelper(context, "yanwai_token_usage.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(UsageSql.CREATE)
        db.execSQL("CREATE INDEX usage_time ON usage_event(at_ms)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun insert(event: UsageEvent) {
        val usage = event.usage
        writableDatabase.execSQL(UsageSql.INSERT, arrayOf<Any?>(event.id, event.at, event.model,
            usage.input, usage.output, usage.cached, usage.total))
    }

    fun pending(): List<UsageEvent> = readableDatabase.rawQuery(
        "${UsageSql.FIELDS} ORDER BY at_ms, rowid LIMIT 32", null).use { it.events() }

    fun delivered(id: String) {
        writableDatabase.delete("usage_event", "id = ?", arrayOf(id))
    }

    fun snapshot(from: Long): UsageSnapshot {
        val args = arrayOf(from.toString())
        val db = readableDatabase
        db.beginTransactionNonExclusive()
        try {
            val summary = db.rawQuery(UsageSql.SUMMARY, args).use { c ->
                check(c.moveToFirst())
                UsageSummary(c.getLong(0), c.number(1), c.number(2), c.number(3), c.number(4),
                    c.getLong(5), c.getLong(6), c.getLong(7), c.getLong(8), c.number(9), c.number(10))
            }
            val rows = db.rawQuery(UsageSql.RECENT, args).use { it.events() }
            db.setTransactionSuccessful()
            return UsageSnapshot(summary, rows)
        } finally {
            db.endTransaction()
        }
    }

    private fun Cursor.events(): List<UsageEvent> = buildList {
        while (moveToNext()) add(UsageEvent(getString(0), getLong(1), getString(2),
            TokenUsage(number(3), number(4), number(5), number(6))))
    }
    private fun Cursor.number(index: Int): Long? = if (isNull(index)) null else getLong(index)
}
