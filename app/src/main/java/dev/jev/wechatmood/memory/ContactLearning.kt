package dev.jev.wechatmood.memory

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.MyVoiceTasks
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyRequestFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** Receives observed chat bubbles. Each job belongs to one conversation and consent epoch. */
object ContactLearning {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = mutableMapOf<String, Job>()
    private const val THRESHOLD_KEY = "learning_threshold"

    internal fun threshold(ctx: Context) = MemoryStorage.prefs(ctx).getInt(THRESHOLD_KEY, ConversationQueue.MIN_THRESHOLD)

    internal fun setThreshold(ctx: Context, value: Int) {
        require(value in ConversationQueue.MIN_THRESHOLD..ConversationQueue.MAX_THRESHOLD step ConversationQueue.THRESHOLD_STEP)
        if (threshold(ctx) == value) return
        MemoryStorage.prefs(ctx).edit().putInt(THRESHOLD_KEY, value).apply()
        worker.launch { resume(ctx.applicationContext) }
    }

    // Called under the MemoryStorage lock after opt-out reaches disk.
    internal fun cancelAll(ctx: Context) {
        val active = jobs.values.toList()
        jobs.clear()
        active.forEach { it.cancel() }
        ContactRecoveryJob.disarm(ctx)
    }

    internal suspend fun recover(ctx: Context) {
        resume(ctx)
        val active = synchronized(MemoryStorage) { jobs.values.toList() }
        try {
            active.joinAll()
        } catch (cancelled: CancellationException) {
            active.forEach { it.cancel() }
            throw cancelled
        }
        synchronized(MemoryStorage) {
            val more = MemoryStorage.prefs(ctx).all.any { (key, value) ->
                key.startsWith("book.") && value is String &&
                    ConversationQueue.read(JSONObject(value).optJSONObject("learning")).hasWork(threshold(ctx))
            }
            if (!more) ContactRecoveryJob.disarm(ctx)
        }
    }

    fun dispatch(ctx: Context, uid: Int, method: String, account: String?, extras: Bundle?): Bundle =
        synchronized(MemoryStorage) {
            require(method == "conversation_state" || method == "conversation_collect")
            val globalSince = MemoryStorage.since(ctx)
            if (globalSince == 0L) return@synchronized state(0, 0, false)
            val args = requireNotNull(extras)
            val talker = requireNotNull(args.getString("talker"))
            require(!talker.startsWith("gh_") && talker !in setOf("filehelper", "weixin", "fmessage", "newsapp"))
            val key = MemoryStorage.key(uid, account, talker)
            val row = MemoryStorage.row(ctx, key) ?: JSONObject().put("talker", talker)
                .put("account", AnalysisCacheKey.digest(uid.toString(), requireNotNull(account)).take(8))
                .put("name", args.getString("name").orEmpty().take(64)).put("captureSince", 0)
                .also { MemoryStorage.save(ctx, key, it) }
            val since = MemoryStorage.captureSince(globalSince, row)
            if (since == 0L) return@synchronized state(0, 0, false)
            var queue = ConversationQueue.read(row.optJSONObject("learning"))
            if (method == "conversation_collect") {
                val until = args.getLong("until", -1)
                if (args.getLong("since") != since || until < 0)
                    return@synchronized state(since, queue.cursor, false)
                val payload = requireNotNull(args.getString("rows"))
                require(payload.length <= 250_000)
                val data = JSONArray(payload)
                require(data.length() <= 100)
                val rows = (0 until data.length()).mapNotNull { index ->
                    val sample = data.getJSONObject(index)
                    require(sample.getString("talker") == talker)
                    if (sample.optString("kind") == "image") {
                        require(sample.optLong("observedAt") >= since && sample.optLong("id") > 0)
                        sample.put("image", MemoryImages.store(ctx, key, sample.getString("image")))
                    }
                    ContactSample.read(sample, since)
                }
                val next = queue.append(until, rows)
                if (next != queue) {
                    if (rows.isNotEmpty()) {
                        val name = data.objects().firstOrNull { it.optString("name").isNotBlank() }?.optString("name")
                        if (!name.isNullOrBlank()) row.put("name", name.trim().take(64))
                        row.put("updated", maxOf(row.optLong("updated"), rows.maxOf { it.sent.time }))
                    }
                    save(ctx, key, row, next)
                    queue = next
                }
                MemoryImages.prune(ctx, key, queue)
                startIfReady(ctx.applicationContext, key, globalSince, queue)
                return@synchronized state(since, queue.cursor, true).apply {
                    putLongArray("acceptedIds", rows.map { it.sent.id }.toLongArray())
                }
            }
            startIfReady(ctx.applicationContext, key, globalSince, queue)
            state(since, queue.cursor, true)
        }

    private fun state(since: Long, from: Long, success: Boolean) = Bundle().apply {
        putLong("since", since)
        putLong("from", from)
        putBoolean("success", success)
    }

    fun resume(ctx: Context) = synchronized(MemoryStorage) {
        val since = MemoryStorage.since(ctx)
        if (since == 0L) return@synchronized
        for ((key, value) in MemoryStorage.prefs(ctx).all) {
            if (!key.startsWith("book.") || value !is String) continue
            val queue = ConversationQueue.read(JSONObject(value).optJSONObject("learning"))
            startIfReady(ctx.applicationContext, key, since, queue)
        }
    }

    fun flush(ctx: Context, key: String) = synchronized(MemoryStorage) {
        val since = MemoryStorage.since(ctx)
        if (since == 0L) return@synchronized
        val row = MemoryStorage.row(ctx, key) ?: return@synchronized
        val queue = ConversationQueue.read(row.optJSONObject("learning"))
        if (queue.pending.isEmpty() && queue.supplement.isEmpty()) return@synchronized
        val next = queue.flush()
        save(ctx, key, row, next)
        startIfReady(ctx.applicationContext, key, since, next)
    }

    private fun save(ctx: Context, key: String, row: JSONObject, queue: ConversationQueue) {
        if (queue.hasWork(threshold(ctx))) ContactRecoveryJob.arm(ctx)
        MemoryStorage.save(ctx, key, row.put("learning", queue.json()))
    }

    private fun startIfReady(ctx: Context, key: String, since: Long, queue: ConversationQueue) {
        val limit = threshold(ctx)
        if (queue.hasWork(limit)) ContactRecoveryJob.arm(ctx)
        if (!queue.ready(System.currentTimeMillis(), limit) || jobs.containsKey(key)) return
        val job = worker.launch(start = CoroutineStart.LAZY) {
            var drained = false
            try {
                drain(ctx, key, since)
                drained = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MoodLog.w("CONTACT_LEARNING_FAILED reason=UNKNOWN")
            } finally {
                synchronized(MemoryStorage) {
                    if (MemoryStorage.since(ctx) == since) {
                        jobs.remove(key)
                        // A new batch can become ready between the final queue read and this cleanup.
                        if (drained) {
                            val row = MemoryStorage.row(ctx, key)
                            startIfReady(ctx, key, since, ConversationQueue.read(row?.optJSONObject("learning")))
                        }
                    }
                }
            }
        }
        jobs[key] = job
        job.start()
    }

    private data class Request(val batch: ContactBatch, val known: List<MemoryFact>, val own: String,
        val talker: String, val contactName: String)

    private suspend fun drain(ctx: Context, key: String, since: Long) {
        var skippedInRun = false
        while (true) {
            val task = synchronized(MemoryStorage) {
                if (MemoryStorage.since(ctx) != since) return
                val row = MemoryStorage.row(ctx, key) ?: return
                val queue = ConversationQueue.read(row.optJSONObject("learning"))
                val limit = threshold(ctx)
                if (!queue.ready(System.currentTimeMillis(), limit)) return
                val started = queue.started(limit)
                save(ctx, key, row, started)
                val talker = row.optString("talker")
                val label = row.optString("alias").ifBlank { row.optString("name").ifBlank { talker } }
                Request(started.batch(limit), MemoryStorage.book(row).facts.values.toList(),
                    row.optString("ownStyle"), talker, label)
            }
            var failure = "整理失败，稍后重试"
            var skippedImages = false
            val result = try {
                val config = MyVoiceTasks.settings(ctx)
                if (!config.isConfigured) {
                    failure = "待配置回复模型"
                    MoodLog.w("CONTACT_LEARNING_REQUEST_FAILED reason=NOT_CONFIGURED")
                    null
                } else {
                    val capabilityKey = "image_unsupported." + AnalysisCacheKey.digest(config.endpoint, config.model, config.apiKey)
                    val prefs = MemoryStorage.prefs(ctx)
                    val skipImages = prefs.getBoolean(capabilityKey, false)
                    val request = ContactModelRequest.prepare(config, task.batch, task.known, task.own,
                        includeImages = !skipImages) { token -> MemoryImages.dataUri(ctx, key, token) }
                    skippedImages = skipImages && request.batch.messages().any { it.image != null }
                    val insights = if (request.messages.isEmpty()) BatchInsights(emptyList(), "") else {
                        ReplyHttpClient().request(config, request.payload, { body ->
                            ConversationBatchProtocol.parse(body, request.messages, request.batch.authoredOwn, request.known)
                        }, onImagesSkipped = {
                            skippedImages = true
                            prefs.edit().putBoolean(capabilityKey, true).apply()
                        })
                    }
                    request.batch to insights
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val safeError = e as? ReplyRequestFailure ?: ReplyRequestFailure(ReplyFailureKind.UNKNOWN)
                failure = safeError.message.orEmpty()
                MoodLog.w("CONTACT_LEARNING_REQUEST_FAILED ${safeError.diagnostic}")
                null
            }
            var committedTodos: List<Pair<String, dev.jev.wechatmood.todo.TodoDraft>> = emptyList()
            synchronized(MemoryStorage) {
                if (MemoryStorage.since(ctx) != since) return
                val row = MemoryStorage.row(ctx, key) ?: return
                val queue = ConversationQueue.read(row.optJSONObject("learning"))
                if (result == null) {
                    save(ctx, key, row, queue.failed(System.currentTimeMillis(), failure))
                    return
                }
                // A later observation can identify a candidate or a truncated source during a request.
                val (processed, insights) = result
                val current = queue.pending.associateBy { it.sent.id }
                val revised = processed.samples.any { sample ->
                    val latest = current[sample.sent.id] ?: return@any false
                    (sample.authored && !latest.authored) || (sample.sent.complete && !latest.sent.complete)
                }
                if (revised) return@synchronized
                val book = MemoryStorage.book(row)
                book.apply(insights.changes, insights.changes.map { it.fact.messageId }.distinct())
                row.put("book", book.json())
                if (insights.ownStyle.isNotBlank()) row.put("ownStyle", insights.ownStyle)
                val newSamples = processed.messages()
                    .filter { it.image == null && !it.voice && it.complete && it.speaker == "我" && it.id in processed.authoredOwn }
                    .map { it.text.trim() }
                    .filter { MemoryTurn.isGoodStyleSample(it) }
                if (newSamples.isNotEmpty()) {
                    val existing = row.optJSONArray("ownSamples")?.let { arr ->
                        (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
                    }.orEmpty()
                    val merged = (existing + newSamples).distinct().takeLast(15)
                    row.put("ownSamples", JSONArray(merged))
                }
                val now = System.currentTimeMillis()
                row.put("updated", now).put("lastOrganized", now)
                skippedInRun = skippedInRun || skippedImages
                row.put("lastNotice", if (skippedInRun) "当前模型不支持图片，已跳过本批图片。文字会继续整理。"
                    else if (processed.messages().all { it.image != null }) "图片已整理，暂无可引用的文字档案。"
                    else "")
                val remaining = queue.finished(processed)
                save(ctx, key, row, remaining)
                MemoryImages.prune(ctx, key, remaining)
                val speakers = processed.messages().associate { it.id to it.speaker }
                committedTodos = insights.todos.map { draft -> (speakers[draft.messageId] ?: "对方") to draft }
            }
            for ((speaker, draft) in committedTodos) {
                dev.jev.wechatmood.todo.TodoStorage.recordFromMemory(
                    ctx, key, task.talker, task.contactName, speaker, draft
                )?.let { item ->
                    dev.jev.wechatmood.todo.TodoNotifier.notify(ctx, item)
                }
            }
        }
    }
}
