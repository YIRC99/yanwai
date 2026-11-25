package dev.jev.wechatmood.core

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import java.util.UUID

/** Settings bridge restricted to this app and WeChat, where the model requests run. */
class SettingsProvider : ContentProvider() {
    override fun onCreate(): Boolean { context?.let(MoodLog::init); return true }
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle =
        dispatch(requireNotNull(context), Binder.getCallingUid(), method, arg, extras)
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    companion object {
        fun dispatch(ctx: Context, caller: Int, method: String, arg: String?, extras: Bundle?): Bundle {
            val own = caller == Process.myUid()
            val wechat = ctx.packageManager.getPackagesForUid(caller)?.contains("com.tencent.mm") == true
            if (!own && !wechat) {
                MoodLog.w("PROVIDER_CALL_DENIED uid=$caller method=$method")
                throw SecurityException("Caller is not allowed: uid=$caller")
            }
            if (arg != null && method in setOf("reply_writing_context", "conversation_state")) {
                MyVoiceTasks.register(ctx, dev.jev.wechatmood.reply.MyVoice.accountKey(caller, arg))
            }
            return when (method) {
                "preview_set", "preview_status", "preview_prepare", "preview_read", "preview_used" -> dev.jev.wechatmood.preview.PreviewContacts.call(ctx, caller, method, arg, extras)
                "reply_writing_context" -> ReplyEnvironment.bundle(ctx).apply {
                    if (arg != null) putString("style", MyVoiceTasks.read(ctx,
                        dev.jev.wechatmood.reply.MyVoice.accountKey(caller, arg)).writingStyle())
                }
                // Old host processes may still call these methods until WeChat restarts.
                "my_voice_auto_state", "my_voice_auto_collect", "my_voice_learn", "my_voice_submit" -> Bundle()
                "my_voice_get" -> Bundle().apply {
                    putString("style", MyVoiceTasks.read(ctx, dev.jev.wechatmood.reply.MyVoice.accountKey(caller, arg)).writingStyle())
                }
                "reply_limit_get", "reply_limit_put" -> {
                    val prefs = ctx.getSharedPreferences(ModulePrefs.FILE_NAME, 0)
                    val store = dev.jev.wechatmood.reply.ReplyLimitPreferences(caller,
                        { key -> runCatching { if (prefs.contains(key)) prefs.getInt(key, 100) else null }.getOrNull() },
                        { key, value -> check(prefs.edit().putInt(key, value).commit()) })
                    val account = requireNotNull(arg)
                    if (method == "reply_limit_get") Bundle().apply { putInt("limit", store.load(account)) }
                    else {
                        store.save(account, requireNotNull(extras).getInt("limit", 0))
                        Bundle().apply { putBoolean("saved", true) }
                    }
                }
                "reply_role_list", "reply_role_apply", "reply_role_put", "reply_identity_get", "reply_identity_put", "contact_background_get", "contact_background_put" -> {
                    val result = ReplyIdentityProvider.call(ctx, caller, method, arg, extras)
                    if (method == "reply_role_put") publish(ctx)
                    if (method.endsWith("_put") || method == "reply_role_apply") {
                        // A refresh notification failure must not turn a completed disk write into a save failure.
                        runCatching { ctx.contentResolver.notifyChange(ReplyIdentityProvider.CHANGES_URI, null) }
                    }
                    result
                }
                "memory_read" -> dev.jev.wechatmood.memory.MemoryStorage.dispatch(ctx, caller, method, arg, extras)
                "conversation_state", "conversation_collect" -> dev.jev.wechatmood.memory.ContactLearning.dispatch(ctx, caller, method, arg, extras)
                "cache_get", "cache_put" -> AnalysisCacheProvider.call(ctx, caller, method, arg, extras)
                "config" -> snapshot(ctx)
                "report" -> {
                    ctx.getSharedPreferences(RUNTIME_FILE, 0).edit()
                        .putString("status", arg.orEmpty().take(200))
                        .putLong("last_seen", System.currentTimeMillis()).apply {
                            extras?.getString("host_log")?.let {
                                putString("host_log", MoodLog.sanitize(it).takeLast(48 * 1024))
                                putLong("host_log_at", System.currentTimeMillis())
                            }
                        }.apply()
                    Bundle()
                }
                else -> throw IllegalArgumentException("Unknown method")
            }
        }

        val URI: Uri = Uri.parse("content://dev.jev.wechatmood.settings")
        const val RUNTIME_FILE = "wechat_runtime"
        const val KEY_REVISION = "settings_revision"
        const val KEY_GENERATION = "settings_generation"
        const val CONVERSATION_LEARNING = "conversation_learning"

        @Synchronized fun snapshot(context: Context): Bundle {
            val prefs = context.getSharedPreferences(ModulePrefs.FILE_NAME, 0)
            val generation = prefs.getString(KEY_GENERATION, null) ?: UUID.randomUUID().toString().also {
                check(prefs.edit().putString(KEY_GENERATION, it).commit())
            }
            return Bundle().apply {
                putString(KEY_GENERATION, generation)
                putBoolean(CONVERSATION_LEARNING, dev.jev.wechatmood.memory.MemoryStorage.enabled(context))
                putStringArrayList(dev.jev.wechatmood.preview.PreviewContacts.CONTACTS,
                    ArrayList(dev.jev.wechatmood.preview.PreviewContacts.contacts(context).keys))
                putLong(KEY_REVISION, prefs.getLong(KEY_REVISION, 0L))
                putLong(ReplyIdentityProvider.KEY_ROLE_REVISION, ReplyIdentityProvider.rolesRevision(context))
                putBoolean(ModulePrefs.KEY_EXPLORE, prefs.getBoolean(ModulePrefs.KEY_EXPLORE, false))
                CardDisplaySettings.KEYS.forEach { putBoolean(it, prefs.getBoolean(it, true)) }
                putString(ModulePrefs.KEY_API_BASE, prefs.getString(ModulePrefs.KEY_API_BASE, ApiSettings.DEFAULT_ENDPOINT))
                putString(ModulePrefs.KEY_API_KEY, prefs.getString(ModulePrefs.KEY_API_KEY, ""))
                putString(ModulePrefs.KEY_API_PROVIDER, prefs.getString(ModulePrefs.KEY_API_PROVIDER, null))
                putString(ModulePrefs.KEY_API_MODEL, prefs.getString(ModulePrefs.KEY_API_MODEL, ""))
                listOf(IntentSettings.KEY_ROUTE, IntentSettings.KEY_ENDPOINT, IntentSettings.KEY_API_KEY,
                    IntentSettings.KEY_MODEL, EmotionSettings.KEY_SOURCE, EmotionSettings.KEY_REUSE_REPLY).forEach { putString(it, prefs.getString(it, "")) }
                listOf(dev.jev.wechatmood.reply.ReplySettings.KEY_ENDPOINT,
                    dev.jev.wechatmood.reply.ReplySettings.KEY_API_KEY,
                    dev.jev.wechatmood.reply.ReplySettings.KEY_MODEL).forEach { putString(it, prefs.getString(it, "")) }
                putBoolean(dev.jev.wechatmood.reply.ReplySettings.KEY_CONSENT,
                    prefs.getBoolean(dev.jev.wechatmood.reply.ReplySettings.KEY_CONSENT, false))
            }
        }

        @Synchronized fun save(context: Context, edit: SharedPreferences.Editor.() -> Unit): Boolean {
            val prefs = context.getSharedPreferences(ModulePrefs.FILE_NAME, 0)
            val saved = prefs.edit().apply(edit)
                .putLong(KEY_REVISION, prefs.getLong(KEY_REVISION, 0L) + 1L).commit()
            MoodLog.i("SETTINGS_DISK_SAVE saved=$saved revision=${prefs.getLong(KEY_REVISION, 0L)}")
            if (saved) publish(context)
            return saved
        }

        fun publish(context: Context) {
            // A transport failure must not misreport a successful disk write as a failed save.
            runCatching { SettingsSync.publish(context, snapshot(context)) }
                .onFailure { MoodLog.e("SYNC_PUBLISH_FAILED 设置已落盘但同步失败", it) }
        }
    }
}
