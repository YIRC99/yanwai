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

/** All read-modify-write operations on contact documents use the same lock in the module process. */
object MemoryStorage {
    const val FILE = "conversation_memory_v1"
    private const val SINCE = "contact_learning_since"
    private const val LAST_EPOCH = "contact_learning_epoch"
    fun prefs(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    internal fun since(ctx: Context) = prefs(ctx).getLong(SINCE, 0)
    fun enabled(ctx: Context) = since(ctx) > 0

    @Synchronized fun enable(ctx: Context, value: Boolean) {
        if (value == enabled(ctx)) return
        val prefs = prefs(ctx)
        val edit = prefs.edit()
        if (value) {
            val epoch = maxOf(System.currentTimeMillis(), prefs.getLong(LAST_EPOCH, 0) + 1)
            edit.putLong(SINCE, epoch).putLong(LAST_EPOCH, epoch)
        } else {
            edit.remove(SINCE)
            for ((key, raw) in prefs.all) {
                if (!key.startsWith("book.") || raw !is String) continue
                val row = JSONObject(raw)
                if (row.remove("learning") != null) edit.putString(key, row.toString())
            }
        }
        check(edit.commit())
        if (!value) {
            ContactLearning.cancelAll(ctx)
            prefs.all.keys.filter { it.startsWith("book.") }.forEach { MemoryImages.prune(ctx, it, ConversationQueue()) }
        }
    }

    internal fun key(uid: Int, account: String?, talker: String?): String {
        if (talker?.endsWith("@chatroom") == true) {
            require(account != null && account.matches(Regex("[a-f0-9]{64}")))
            require(talker.matches(Regex("[A-Za-z0-9_@.\\-]{1,256}")))
            return "book." + AnalysisCacheKey.digest(uid.toString(), "memory-group", account, talker)
        }
        val contact = requireNotNull(ReplyContactKey.of(account, talker))
        return "book." + AnalysisCacheKey.digest(uid.toString(), contact.value)
    }

    internal fun row(ctx: Context, key: String) = prefs(ctx).getString(key, null)?.let(::JSONObject)
    internal fun save(ctx: Context, key: String, row: JSONObject) {
        check(prefs(ctx).edit().putString(key, row.toString()).commit())
    }
    internal fun book(row: JSONObject) = MemoryBook.read(row.optString("book").takeIf { it.isNotEmpty() })

    // Existing contacts inherit the original global start time. New contacts opt in individually.
    internal fun captureSince(globalSince: Long, row: JSONObject): Long {
        val local = row.optLong("captureSince", globalSince)
        return if (globalSince > 0 && local > 0) maxOf(globalSince, local) else 0
    }

    @Synchronized fun setCapture(ctx: Context, key: String, enabled: Boolean) {
        val row = row(ctx, key) ?: return
        val global = since(ctx)
        if (global == 0L || (captureSince(global, row) > 0) == enabled) return
        val start = maxOf(System.currentTimeMillis(), global + 1, kotlin.math.abs(row.optLong("captureSince")) + 1)
        save(ctx, key, row.put("captureSince", if (enabled) start else -start))
    }

    internal fun pendingDetails(ctx: Context, key: String): List<PendingDetail> {
        val learning = row(ctx, key)?.optJSONObject("learning") ?: return emptyList()
        return ConversationQueue.read(learning).pendingDetails()
    }

    data class Contact(val key: String, val label: String, val account: String, val book: MemoryBook,
        val pending: Int, val ownStyle: String, val peerStyle: String, val status: String,
        val lastOrganized: Long, val hasSupplement: Boolean, val captureEnabled: Boolean,
        val group: Boolean = false, val notice: String = "")

    fun contacts(ctx: Context): List<Contact> = prefs(ctx).all.mapNotNull { (key, value) ->
        if (!key.startsWith("book.") || value !is String) return@mapNotNull null
        val row = JSONObject(value)
        val learning = row.optJSONObject("learning")
        val book = book(row)
        val pending = learning?.optJSONArray("pending")?.length() ?: 0
        val own = row.optString("ownStyle")
        val peer = row.optString("peerStyle")
        val supplements = learning?.optJSONArray("supplement")?.length() ?: 0
        val lastOrganized = row.optLong("lastOrganized")
        if (book.facts.isEmpty() && pending == 0 && own.isBlank() && peer.isBlank() && supplements == 0 &&
            lastOrganized == 0L && !row.has("captureSince")) return@mapNotNull null
        val label = row.optString("alias").ifBlank { row.optString("name").ifBlank { row.getString("talker") } }
        val contact = Contact(key, label, row.getString("account"), book, pending, own, peer,
            learning?.optString("status").orEmpty(), lastOrganized, supplements > 0, row.optLong("captureSince", 1) > 0,
            row.optString("talker").endsWith("@chatroom"), row.optString("lastNotice"))
        contact to maxOf(row.optLong("updated"), book.facts.values.maxOfOrNull { it.time } ?: 0)
    }.sortedByDescending { it.second }.map { it.first }

    @Synchronized fun rename(ctx: Context, key: String, name: String) {
        val row = row(ctx, key) ?: return
        save(ctx, key, row.put("alias", name.trim().take(64)))
    }

    internal fun applyStyleUpdate(row: JSONObject, own: Boolean, text: String?) {
        val cleaned = text?.trim()?.take(600).orEmpty()
        val field = if (own) "ownStyle" else "peerStyle"
        if (cleaned.isEmpty()) {
            row.remove(field)
            if (own) row.remove("ownSamples")
        } else {
            row.put(field, cleaned)
        }
    }

    @Synchronized fun updateStyle(ctx: Context, key: String, own: Boolean, text: String?) {
        val row = row(ctx, key) ?: return
        applyStyleUpdate(row, own, text)
        save(ctx, key, row)
    }

    @Synchronized fun correct(ctx: Context, contact: String, expected: MemoryFact, text: String?): Boolean {
        val row = row(ctx, contact) ?: return false
        val book = book(row)
        if (book.facts[expected.key] != expected) return false
        if (text == null) book.forget(expected.key) else {
            require(text.isNotBlank() && text.trim().length <= 120)
            book.facts[expected.key] = expected.copy(text = text.trim(), manual = true)
        }
        return prefs(ctx).edit().putString(contact, row.put("book", book.json()).toString()).commit()
    }

    @Synchronized fun dispatch(ctx: Context, uid: Int, method: String, account: String?, extras: Bundle?): Bundle {
        require(method == "memory_read")
        if (!enabled(ctx)) return Bundle()
        val args = requireNotNull(extras)
        val talker = args.getString("talker")
        val row = row(ctx, key(uid, account, talker)) ?: return Bundle()
        val relevant = MemoryTurn.relevant(book(row).facts.values, args.getString("search").orEmpty().take(4096), args.getLong("at"))
        val samples = row.optJSONArray("ownSamples")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
        }.orEmpty()
        return Bundle().apply {
            putBoolean("enabled", true)
            putString("facts", JSONArray(relevant.map { it.json() }).toString())
            putString("ownStyle", row.optString("ownStyle"))
            putString("peerStyle", if (talker?.endsWith("@chatroom") == true) "" else row.optString("peerStyle"))
            putStringArrayList("ownSamples", ArrayList(samples))
        }
    }
}

class HostMemory private constructor(val turn: MemoryTurn) {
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
            val isGroup = talker.endsWith("@chatroom")
            if (!isGroup && ReplyContactKey.of(account, talker) == null) return null
            if (isGroup && (account == null || !account.matches(Regex("[a-f0-9]{64}")))) return null
            val sources = messages.filter { it.time > 0 && it.id > 0 && it.text.isNotBlank() &&
                (isGroup || it.speaker in setOf("我", "对方")) }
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
                val ownSamples = data.getStringArrayList("ownSamples").orEmpty()
                HostMemory(MemoryTurn(facts, emptyList(), ownStyle = data.getString("ownStyle").orEmpty(),
                    peerStyle = data.getString("peerStyle").orEmpty(), ownSamples = ownSamples))
            }.onFailure { MoodLog.w("MEMORY_READ_FAILED " + it.javaClass.simpleName) }.getOrNull()
        }
    }
}
