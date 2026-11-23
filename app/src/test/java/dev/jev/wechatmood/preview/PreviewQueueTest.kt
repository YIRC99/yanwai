package dev.jev.wechatmood.preview

import dev.jev.wechatmood.hook.inlineReplyOptions
import dev.jev.wechatmood.reply.ReplySuggestion
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class PreviewQueueTest {
    @Test fun incomingChatAloneProducesBothTapTargetsAndLateNotificationReusesTheJob() = runBlocking {
        val queue = PreviewQueue(this, quietMs = 0)
        val now = System.currentTimeMillis()
        val notice = Notice("联系人", "明天几点？", now)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var calls = 0
        val job = requireNotNull(queue.submit("contact", notice, 42L) {
            calls++
            started.complete(Unit)
            finish.await()
            ReplySuggestion(listOf("约两点", "三点也行"), "")
        })
        withTimeout(5000) { started.await() }
        val pending = queue.drafts.match("contact", notice.digest, now, now, 42L)
        assertNotNull(pending)
        assertNull(pending!!.reply)
        assertNull(queue.submit("contact", notice.copy(time = now + 12_000), null) { error("duplicate") })
        finish.complete(Unit)
        job.join()
        val reply = requireNotNull(queue.drafts.match("contact", notice.digest, now, now, 42L)?.reply)
        assertEquals(listOf("约两点", "三点也行"), inlineReplyOptions(reply.parts.indices.map(reply::bubbles)).map { it.text })
        assertEquals(1, calls)
    }
}
