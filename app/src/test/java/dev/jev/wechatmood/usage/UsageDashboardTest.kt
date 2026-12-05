package dev.jev.wechatmood.usage

import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.ReplySettings
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

class UsageDashboardTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = LocalDate.of(2026, 12, 5)
    private val month = YearMonth.from(today)
    private val query = UsageQuery(UsagePeriod.TODAY, today, month, today, zone, UsageFilter())
    private val midnight = query.start

    @Test fun `calendar and trend receive the same reply receipt and isolate selected day and chat`() = runBlocking {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { it.execute(UsageSql.CREATE) }
            val group = UsageScope.chat("team-key", "team@chatroom", "项目组", "帮忙回复")
            val peer = UsageScope.chat("peer-key", "peer", "小王", "意图分析")
            val otherPeer = UsageScope.chat("second-account", "peer", "小王", "帮忙回复")
            val filter = UsageFilter(ChatKind.GROUP, group.key)
            db.record("yesterday", midnight - 1, group, TokenUsage(90, 10, 80))
            db.record("private", midnight, peer, TokenUsage(200, 10, 10))
            db.record("same-name", midnight, otherPeer, TokenUsage(10, 2, 0))
            db.record("no-usage", midnight + 1, group, TokenUsage())
            db.record("app", midnight + 2, UsageScope.app("模型检测"), TokenUsage(1, 1, null))
            MockWebServer().use { server ->
                val usage = """{"prompt_tokens":100,"completion_tokens":25,"prompt_tokens_details":{"cached_tokens":60}}"""
                server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"{\"reply\":\"收到\",\"reason\":\"确认\"}"},"finish_reason":"stop"}],"usage":$usage}"""))
                val cfg = ReplySettings.fromInput(server.url("/v1").toString(), "test", "model")
                val client = ReplyHttpClient(recordUsage = { _, counters -> db.record("reply", midnight, group, counters) })
                assertEquals("收到", client.generate(cfg, ReplyContext("team@chatroom",
                    listOf(ReplyMessage(1, "同事", midnight, "下午见"))), "", "", "").text)
            }

            fun points(bins: List<UsageBin>): List<List<Long?>> {
                return db.prepareStatement(UsageSql.buckets(bins, filter)).use { stmt ->
                    UsageSql.args(bins.first().start, bins.last().end, filter).forEachIndexed { i, s -> stmt.setString(i + 1, s) }
                    stmt.executeQuery().use { result -> buildList {
                        while (result.next()) add((1..6).map { (result.getObject(it) as? Number)?.toLong() })
                    } }.sortedBy { it.first() }
                }
            }
            assertEquals(listOf(listOf(0L, 2L, 125L, 100L, 25L, 60L)), points(query.trendBins(null)))
            assertEquals(listOf(listOf(3L, 1L, 100L, 90L, 10L, 80L), listOf(4L, 2L, 125L, 100L, 25L, 60L)),
                points(query.monthBins()))
            val picked = query.copy(period = UsagePeriod.DATE, day = today.minusDays(1))
            assertEquals(listOf(listOf(5L, 1L, 100L, 90L, 10L, 80L)), points(picked.trendBins(null)))
            assertEquals(1, points(query.copy(period = UsagePeriod.ALL).trendBins(midnight)).size)
            val privateChats = UsageFilter(ChatKind.PRIVATE)
            db.prepareStatement(UsageSql.CHATS + UsageSql.where(privateChats) + UsageSql.CHAT_ORDER).use { stmt ->
                UsageSql.args(query.start, query.end, privateChats).forEachIndexed { i, s -> stmt.setString(i + 1, s) }
                stmt.executeQuery().use { result ->
                    assertTrue(result.next())
                    assertEquals("peer-key", result.getString(2))
                    assertEquals(210, result.getInt(5))
                    assertTrue(result.next())
                    assertEquals("second-account", result.getString(2))
                    assertFalse(result.next())
                }
            }
            val allToday = UsageFilter()
            db.prepareStatement(UsageSql.ACTIONS + UsageSql.where(allToday) + UsageSql.ACTION_ORDER).use { stmt ->
                UsageSql.args(query.start, query.end, allToday).forEachIndexed { i, s -> stmt.setString(i + 1, s) }
                stmt.executeQuery().use { result ->
                    val actions = buildList { while (result.next()) add(result.getString(1) to result.getInt(3)) }
                    assertEquals("意图分析", actions.first().first)
                    assertEquals(210, actions.first().second)
                    assertTrue(actions.any { it.first == "帮忙回复" && it.second == 137 })
                }
            }
            val replyOnly = UsageFilter(action = "帮忙回复")
            db.prepareStatement(UsageSql.MODELS + UsageSql.where(replyOnly) + UsageSql.MODEL_ORDER).use { stmt ->
                UsageSql.args(query.start, query.end, replyOnly).forEachIndexed { i, s -> stmt.setString(i + 1, s) }
                stmt.executeQuery().use { result ->
                    assertTrue(result.next())
                    assertEquals("model", result.getString(1))
                    assertEquals(3, result.getInt(2))
                    assertEquals(137, result.getInt(3))
                }
            }
        }
    }

    @Test fun `v1 migration retains historical and pending counters without inventing conversations`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { stmt ->
                stmt.execute("CREATE TABLE usage_event(id TEXT NOT NULL PRIMARY KEY, at_ms INTEGER NOT NULL, model TEXT NOT NULL, input INTEGER, output INTEGER, cached INTEGER, total INTEGER)")
                stmt.execute("INSERT INTO usage_event VALUES('previous', 10, 'm', 5, 3, NULL, 8)")
                for (migration in UsageSql.migrateV1) stmt.execute(migration)
                stmt.executeQuery(UsageSql.FIELDS).use { c ->
                    assertTrue(c.next())
                    assertEquals(8, c.getInt("total"))
                    assertNull(c.getObject("cached"))
                    assertEquals("UNKNOWN", c.getString("kind"))
                    assertEquals("", c.getString("chat_key"))
                }
                db.record("previous", 15, UsageScope.app("模型检测"), TokenUsage(100, 1))
                stmt.executeQuery("SELECT SUM(total), COUNT(*) FROM usage_event").use {
                    it.next(); assertEquals(8L, it.getLong(1)); assertEquals(1, it.getInt(2))
                }
            }
        }
    }

    @Test fun `bins are contiguous on DST and weeks span calendar month boundaries`() {
        val dst = LocalDate.of(2026, 11, 1)
        val fall = query.copy(day = dst, today = dst, zone = ZoneId.of("America/New_York"), period = UsagePeriod.DATE)
        val hourly = fall.trendBins(null)
        assertEquals(25 * 3600000L, hourly.last().end - hourly.first().start)
        assertTrue(hourly.zipWithNext().all { (a,b) -> a.end == b.start })
        val week = query.copy(period = UsagePeriod.WEEK).trendBins(null)
        assertEquals(7, week.size)
        assertEquals("2026-11-29", week.first().title)
        val all = query.copy(period = UsagePeriod.ALL).trendBins(midnight - 365 * 86400000L)
        assertTrue(all.size <= 7)
        assertEquals(query.end, all.last().end)
        assertEquals(29, query.copy(month = YearMonth.of(2024, 2)).monthBins().size)
    }

    private fun Connection.record(id: String, at: Long, scope: UsageScope, usage: TokenUsage) {
        prepareStatement(UsageSql.INSERT).use { stmt ->
            listOf(id, at, "model", usage.input, usage.output, usage.cached, usage.total, scope.kind.name,
                scope.key, scope.label, scope.action).forEachIndexed { i, v -> stmt.setObject(i + 1, v) }
            stmt.executeUpdate()
        }
    }
}
