package dev.jev.wechatmood.memory

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import dev.jev.wechatmood.core.AnalysisCacheKey
import java.io.File

/** Private, per-conversation previews. Call mutations under the MemoryStorage lock. */
internal object MemoryImages {
    private val tokenPattern = Regex("[a-f0-9]{64}")
    private fun directory(ctx: Context, key: String): File {
        require(key.matches(Regex("book\\.[a-f0-9]{64}")))
        return File(File(ctx.filesDir, "pending_images"), key)
    }

    fun store(ctx: Context, key: String, uri: String): String {
        require(uri.length <= 200_000 && uri.startsWith("data:image/jpeg;base64,"))
        val bytes = Base64.decode(uri.substringAfter(','), Base64.NO_WRAP)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth in 1..2048 && bounds.outHeight in 1..2048 && bounds.outMimeType == "image/jpeg")
        val token = AnalysisCacheKey.digest(uri)
        val dir = directory(ctx, key)
        check(dir.isDirectory || dir.mkdirs())
        val target = File(dir, token)
        if (!target.isFile) {
            val temp = File.createTempFile("pending-", ".tmp", dir)
            try {
                temp.outputStream().use { it.write(bytes) }
                check(temp.renameTo(target))
            } finally { temp.delete() }
        }
        return token
    }

    fun read(ctx: Context, key: String, token: String): ByteArray? {
        if (!tokenPattern.matches(token)) return null
        val file = File(directory(ctx, key), token)
        return runCatching { if (file.length() in 1..150_000) file.readBytes() else null }.getOrNull()
    }

    fun dataUri(ctx: Context, key: String, token: String): String? = read(ctx, key, token)?.let {
        "data:image/jpeg;base64," + Base64.encodeToString(it, Base64.NO_WRAP)
    }

    fun prune(ctx: Context, key: String, queue: ConversationQueue) {
        val keep = queue.pendingDetails().mapNotNull { it.message.image }.toSet()
        directory(ctx, key).listFiles()?.filter { it.isFile && it.name !in keep }?.forEach { it.delete() }
    }
}
