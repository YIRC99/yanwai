package dev.jev.wechatmood.memory

import android.content.Context
import android.os.Bundle
import dev.jev.wechatmood.core.AnalysisCacheKey
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.SettingsTransport
import dev.jev.wechatmood.reply.ReplyContactKey
import dev.jev.wechatmood.reply.ReplyContext
import org.json.JSONArray
import org.json.JSONObject

/** Lives in the module App. The host can access only a verified contact under its own UID. */
object MemoryStorage {
    const val FILE = "conversation_memory_v1"
    private const val ENABLED = "enabled"
    private const val EPOCH = "epoch"
    fun prefs(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    fun enabled(ctx: Context) = prefs(ctx).getBoolean(ENABLED, true)

    @Synchronized fun enable(ctx: Context, value: Boolean) {
        val prefs = prefs(ctx)
        check(prefs.edit().putBoolean(ENABLED, value).putLong(EPOCH, prefs.getLong(EPOCH, 0) + 1).commit())
    }

    data class Contact(val key: String, val label: String, val account: String, val book: MemoryBook)
    fun contacts(ctx: Context): List<Contact> {
        val rows = prefs(ctx).all
        return rows.mapNotNull { (key, value) ->
            if (!key.startsWith("book.") || value !is String) return@mapNotNull null
            val j = JSONObject(value)
            val book = MemoryBook.read(j.getString("book"))
            if (book.facts.isEmpty()) return@mapNotNull null
            Contact(key, j.optString("alias").ifBlank { j.optString("name").ifBlank { j.getString("talker") } }, j.getString("account"), book)
        }.sortedByDescending { it.book.facts.values.maxOf { f -> f.time } }
    }

    @Synchronized fun rename(ctx: Context, key: String, name: String) {
        val prefs = prefs(ctx)
        val row = prefs.getString(key, null)?.let(::JSONObject) ?: return
        check(prefs.edit().putString(key, row.put("alias", name.trim().take(64)).toString()).commit())
    }

    @Synchronized fun correct(ctx: Context, contact: String, expected: MemoryFact, text: String?): Boolean {
        val prefs = prefs(ctx)
        val row = prefs.getString(contact, null)?.let(::JSONObject) ?: return false
        val book = MemoryBook.read(row.getString("book"))
        if (book.facts[expected.key] != expected) return false
        if (text == null) book.forget(expected.key) else {
            require(text.isNotBlank() && text.trim().length <= 120)
            book.facts[expected.key] = expected.copy(text = text.trim(), manual = true)
        }
        return prefs.edit().putString(contact, row.put("book", book.json()).toString()).commit()
    }

    @Synchronized fun dispatch(ctx: Context, uid: Int, method: String, account: String?, extras: Bundle?): Bundle {
        val args = requireNotNull(extras)
        val talker = args.getString("talker")
        val contact = requireNotNull(ReplyContactKey.of(account, talker))
        val key = "book." + AnalysisCacheKey.digest(uid.toString(), contact.value)
        val prefs = prefs(ctx)
        val epoch = prefs.getLong(EPOCH, 0)
        if (!enabled(ctx)) return Bundle()
        val row = prefs.getString(key, null)?.let(::JSONObject) ?: JSONObject()
            .put("talker", talker).put("account", AnalysisCacheKey.digest(uid.toString(), requireNotNull(account)).take(8))
        val book = MemoryBook.read(row.optString("book").takeIf { it.isNotEmpty() })
        if (method == "memory_read") return Bundle().apply {
            putBoolean("enabled", true)
            putBoolean("needsName", row.optString("name").isBlank() && row.optString("alias").isBlank())
            putLong(EPOCH, epoch)
            val relevant = MemoryTurn.relevant(book.facts.values, args.getString("search").orEmpty().take(4096), args.getLong("at"))
            putString("facts", JSONArray(relevant.map { it.json() }).toString())
            putLongArray("seen", book.seen.toLongArray())
        }
        require(method == "memory_apply")
        if (args.getLong(EPOCH, -1) != epoch) return Bundle()
        val updates = JSONArray(requireNotNull(args.getString("changes")))
        require(updates.length() <= 24)
        val changes = updates.objects().map {
            val fact = MemoryFact.read(it)
            require(fact.topic.length in 1..64 && fact.text.length <= 120 && fact.quote.length in 1..160 &&
                fact.messageId > 0 && fact.time > 0 && !fact.manual && fact.speaker in setOf("我", "对方"))
            fact.proposal?.let { source ->
                require(source.id > 0 && source.id != fact.messageId && source.time in 1..fact.time &&
                    source.speaker in setOf("我", "对方") && source.text.length in 1..160)
            }
            MemoryChange(fact, it.optBoolean("remove"))
        }
        val checked = args.getLongArray("checked")?.toList().orEmpty()
        require(checked.size <= 24)
        args.getString("name")?.takeIf { it.isNotBlank() }?.let { row.put("name", it.take(64)) }
        book.apply(changes, checked)
        check(prefs.edit().putString(key, row.put("book", book.json()).toString()).commit())
        return Bundle()
    }
}

class HostMemory private constructor(val turn: MemoryTurn, private val context: Context,
    private val account: String, private val talker: String, private val epoch: Long, private val needsName: Boolean) {
    fun save() {
        if (turn.checked.isEmpty() && turn.changes.isEmpty()) return
        runCatching {
            SettingsTransport.call(context, "memory_apply", account, Bundle().apply {
                putString("talker", talker)
                putLong("epoch", epoch)
                if (needsName && turn.changes.isNotEmpty()) putString("name",
                    dev.jev.wechatmood.hook.ReplyDatabaseHistory.contactLabel(account, talker))
                putLongArray("checked", turn.checked.toLongArray())
                putString("changes", JSONArray(turn.changes.map { it.fact.json().put("remove", it.remove) }).toString())
            })
        }.onFailure { MoodLog.w("MEMORY_SAVE_FAILED " + it.javaClass.simpleName) }
    }

    companion object {
        private var host: Context? = null
        fun init(ctx: Context) { host = ctx.applicationContext }
        fun analysis(input: AnalysisInput): HostMemory? {
            val sources = input.context.filter { it.quoted == null && it.voice == null }.map {
                MemoryMessage(it.messageId, it.createdAt, it.speaker, it.text)
            } + if (input.quoted == null && input.voice == null) listOf(
                MemoryMessage(input.messageId, input.createdAt, input.speaker, input.text)) else emptyList()
            return open(host ?: return null, input.accountScope, input.talker, sources)
        }
        fun reply(ctx: Context, account: String?, page: ReplyContext): HostMemory? = open(ctx, account, page.talker,
            page.messages.filter { it.voice == null && !it.text.startsWith("【引用") }.map {
                MemoryMessage(it.id, it.time, it.speaker, it.text)
            })
        private fun open(ctx: Context, account: String?, talker: String, messages: List<MemoryMessage>): HostMemory? {
            if (ReplyContactKey.of(account, talker) == null) return null
            val sources = messages.filter { it.time > 0 && it.id > 0 && it.speaker in setOf("我", "对方") && it.text.isNotBlank() }
                .distinctBy { it.id }
            if (sources.isEmpty()) return null
            return runCatching {
                val data = SettingsTransport.call(ctx, "memory_read", account, Bundle().apply {
                    putString("talker", talker)
                    putString("search", MemoryTurn.searchText(sources))
                    putLong("at", sources.maxOf { it.time })
                })
                if (data?.getBoolean("enabled") != true) return null
                val facts = JSONArray(data.getString("facts")).objects().map(MemoryFact::read)
                val seen = data.getLongArray("seen")?.toSet().orEmpty()
                HostMemory(MemoryTurn(facts, sources.filter { it.id !in seen }.takeLast(24), sources),
                    ctx.applicationContext, requireNotNull(account), talker, data.getLong("epoch"), data.getBoolean("needsName"))
            }.onFailure { MoodLog.w("MEMORY_READ_FAILED " + it.javaClass.simpleName) }.getOrNull()
        }
    }
}
