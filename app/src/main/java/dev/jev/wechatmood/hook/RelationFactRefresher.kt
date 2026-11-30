package dev.jev.wechatmood.hook

import android.content.Context
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.RelationFactBridge
import dev.jev.wechatmood.reply.FactExtractor
import dev.jev.wechatmood.reply.RelationFact
import dev.jev.wechatmood.reply.ReplyContactKey
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.ReplySettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 关系档案的一次整理：读最近历史、抽取、按联系人写回。
 *
 * 请求跑在模块自己的 scope 上，不挂在任何一个面板的生命周期里：
 * 点完「整理一次」就关掉窗口、切去别的聊天，请求仍然会跑完并落库；
 * 下次打开档案页就能看到结果。同一联系人同时只允许一个请求。
 */
internal object RelationFactRefresher {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val running = mutableMapOf<String, Job>()
    private val lock = Any()
    /** 失败过的联系人冷却半小时：抽不出正文时别每次进聊天都再花一次钱。 */
    private val failures = mutableMapOf<String, Long>()
    private const val FAILURE_COOLDOWN_MS = 30 * 60_000L

    fun recentFailure(key: ReplyContactKey): Boolean = synchronized(lock) {
        val at = failures[key.value] ?: return@synchronized false
        if (System.currentTimeMillis() - at > FAILURE_COOLDOWN_MS) {
            failures.remove(key.value)
            false
        } else true
    }

    /** facts 是合并后的有效条目；nothingNew 表示增量模式下没有比水位更新的消息。 */
    data class Result(val facts: List<RelationFact>, val scanned: Int, val nothingNew: Boolean)

    /**
     * 一次整理用的页面快照：账号、联系人和消息取自同一时刻。
     * 抽取任务只认这份快照，之后用户切到别的聊天也不会把 B 的消息记到 A 名下。
     */
    data class Snapshot(val account: String, val talker: String, val messages: List<ReplyMessage>)

    fun isRunning(key: ReplyContactKey): Boolean = synchronized(lock) { running[key.value]?.isActive == true }

    /** 快照与目标联系人必须一致；不一致就整次作废，不能把 B 的消息按 A 的键写下去。 */
    internal fun verify(key: ReplyContactKey, snapshot: Snapshot) {
        check(ReplyContactKey.of(snapshot.account, snapshot.talker) == key) { "聊天已切换，本次整理已取消" }
    }

    /** 已在跑同一联系人时返回 false，UI 据此提示“正在整理”而不是再发一次请求。 */
    fun launch(context: Context, key: ReplyContactKey, settings: ReplySettings,
        limit: Int = ModulePrefs.relationFactLimit(),
        incremental: Boolean = ModulePrefs.relationFactIncremental(),
        snapshot: Snapshot? = null,
        onDone: (Result?, Throwable?) -> Unit): Boolean {
        synchronized(lock) { if (running[key.value]?.isActive == true) return false }
        val app = context.applicationContext ?: context
        val job = scope.launch {
            try {
                val result = refresh(app, key, settings, limit, incremental, snapshot)
                synchronized(lock) { failures.remove(key.value) }
                onDone(result, null)
            } catch (e: CancellationException) {
                throw e
            } catch (error: Throwable) {
                synchronized(lock) { failures[key.value] = System.currentTimeMillis() }
                MoodLog.w("RELATION_FACT_REFRESH_FAILED " + error.javaClass.simpleName)
                onDone(null, error)
            } finally {
                synchronized(lock) { running.remove(key.value) }
            }
        }
        synchronized(lock) { running[key.value] = job }
        return true
    }

    suspend fun refresh(context: Context, key: ReplyContactKey, settings: ReplySettings,
        limit: Int = ModulePrefs.relationFactLimit(),
        incremental: Boolean = ModulePrefs.relationFactIncremental(),
        snapshot: Snapshot? = null): Result {
        // 快照必须和 key 对得上：账号或联系人变了，说明调用方抓的是别的聊天。
        if (snapshot != null) verify(key, snapshot)
        val live = if (snapshot != null && snapshot.messages.isNotEmpty()) {
            ReplyContext(snapshot.talker, snapshot.messages)
        } else {
            runCatching { MessageSniffer.replyContext(requireBottom = false) }.getOrNull()
                ?: error("读取聊天失败")
        }
        // 只记过 talker 的聊天，到期提醒才点得开、叫得出名字。整理是档案的主要写入路径，
        // 以前只在自动整理和档案窗口里记，走这里（「帮我回」面板点整理）写进去的档案就没有目录。
        withContext(Dispatchers.IO) {
            val name = runCatching {
                ReplyDatabaseHistory.displayNames(listOf(live.talker), relaxed = true)[live.talker]
            }.getOrNull()
            RelationFactBridge.rememberContact(context, key, live.talker, name.orEmpty())
        }
        // 页面上往往只有十几条，抽不出稳定事实；优先用本机历史补足，读不到再退回页面消息。
        // 读一整窗（最多 100 条）来看清积压：以前只读 limit 条，间隔久了中间那段会被永久跳过。
        // 带上确认过的账号，切账号后不会把另一个账号的同群消息抽进这份档案。
        val account = withContext(Dispatchers.IO) { runCatching { ReplyDatabaseHistory.replyAccount(live) }.getOrNull() }
        val window = runCatching { ReplyDatabaseHistory.load(live, ReplyContext.MAX_MESSAGES, account) }
            .getOrNull()?.messages?.takeIf { it.isNotEmpty() } ?: live.messages
        val meta = withContext(Dispatchers.IO) { RelationFactBridge.meta(context, key) }
        // 增量：只看上次水位之后的新消息；还没抽过（水位 0）时等于全量。
        val backlog = if (incremental && meta.lastMessageId > 0) {
            window.filter { it.id > meta.lastMessageId }
        } else window
        // 从积压里挑最旧的一批先消化，剩下的下次继续；水位只推进到这一批的末尾。
        val messages = if (incremental && meta.lastMessageId > 0) backlog.take(limit) else window.takeLast(limit)
        val watermark = messages.lastOrNull()?.id ?: 0
        MoodLog.i("RELATION_FACT_INPUT page=${live.messages.size} backlog=${backlog.size} " +
            "used=${messages.size} limit=$limit incremental=$incremental")
        if (messages.isEmpty()) return Result(emptyList(), 0, incremental)
        // 把已有档案一起给模型，它才能指出哪条被替换（换工作、搬家、改称呼）。
        val existing = withContext(Dispatchers.IO) { runCatching { RelationFactBridge.load(context, key) }.getOrDefault(emptyList()) }
        val extracted = withContext(Dispatchers.IO) { FactExtractor().extract(settings, messages, existing, limit = limit) }
        if (extracted.isEmpty()) {
            // 模型明确回了空数组（这段只是闲聊）：水位往前走，否则每次打开面板都重传同一批。
            // 抽不出正文的情况已经在 extract 里抛错，不会走到这里，也就不会误推进水位。
            withContext(Dispatchers.IO) {
                RelationFactBridge.saveMeta(context, key, System.currentTimeMillis(),
                    watermark.coerceAtLeast(meta.lastMessageId))
            }
            MoodLog.i("RELATION_FACT_NOTHING_NEW scanned=${messages.size} backlog=${backlog.size}")
            return Result(emptyList(), messages.size, false)
        }
        val saved = withContext(Dispatchers.IO) {
            RelationFactBridge.save(context, key, extracted, System.currentTimeMillis(),
                watermark.coerceAtLeast(meta.lastMessageId))
        }
        MoodLog.i("RELATION_FACT_SAVED count=${saved.size} replaced=${extracted.count { it.replaces.isNotEmpty() }}")
        return Result(saved, messages.size, false)
    }
}
