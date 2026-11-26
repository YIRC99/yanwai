package dev.jev.wechatmood.memory

import org.json.JSONObject
import dev.jev.wechatmood.reply.ReplySettings
import org.junit.Assert.*
import org.junit.Test

class ConversationQueueTest {
    private fun sample(id: Long, authored: Boolean = true, before: MemoryMessage? = null,
        after: MemoryMessage? = null) = ContactSample(MemoryMessage(id, id * 1000, "我", "发出消息$id"),
        authored, before, after)
    private fun peer(id: Long) = MemoryMessage(id, id * 1000, "对方", "回应$id")
    private val firstTwenty = (1L..20L).map { sample(it) }

    @Test fun conversationCaptureRequiresGlobalConsentAndHonorsEachContactsStartTime() {
        val existing = JSONObject()
        val paused = JSONObject().put("captureSince", -250L)
        val firstSeen = JSONObject().put("captureSince", 0)
        val enabled = JSONObject().put("captureSince", 300L)
        assertEquals(100L, MemoryStorage.captureSince(100L, existing))
        assertEquals(0L, MemoryStorage.captureSince(100L, firstSeen))
        assertEquals(0L, MemoryStorage.captureSince(100L, paused))
        assertEquals(0L, MemoryStorage.captureSince(0L, enabled))
        assertEquals(300L, MemoryStorage.captureSince(100L, enabled))
        assertEquals(400L, MemoryStorage.captureSince(400L, enabled))
    }

    @Test fun pendingDetailsShowAllMessagesOnceEvenAcrossBatchBoundaries() {
        val shared = peer(2)
        val queue = ConversationQueue(pending = listOf(sample(3, before = shared), sample(1, after = shared)) +
            (4L..25L).map { sample(it) }, supplement = listOf(sample(1, after = shared)))
        val details = ConversationQueue.read(queue.json()).pendingDetails()
        assertEquals((1L..25L).toList(), details.map { it.message.id })
        assertEquals(shared.text, details.single { it.supplementalReply }.message.text)
    }

    @Test fun supplementRemainsViewableWithNoPendingOutgoingUntilProcessed() {
        val done = ConversationQueue().append(20, firstTwenty).finished(ContactBatch(firstTwenty, emptyList()))
        val late = done.append(20, listOf(sample(20, after = peer(21))))
        assertTrue(late.pending.isEmpty())
        assertEquals(listOf(20L to false, 21L to true), late.pendingDetails().map { it.message.id to it.supplementalReply })
        assertTrue(late.finished(late.batch()).pendingDetails().isEmpty())
    }

    @Test fun everySliderStepControlsTheTriggerAndPreservesAnAlreadyStartedBatch() {
        for (limit in 20..200 step 10) {
            val samples = (1L..limit.toLong()).map { sample(it) }
            val queue = ConversationQueue().append(limit.toLong(), samples.dropLast(1))
            assertFalse(queue.ready(0, limit))
            assertTrue(queue.flush().ready(0, limit))
            val full = queue.append(limit.toLong(), samples)
            assertTrue(full.ready(0, limit))
            val started = full.started(limit)
            assertEquals(limit, started.batch(limit).samples.size)
            val firstPart = started.batch(20)
            val remaining = started.finished(firstPart)
            assertEquals(limit > 20, remaining.ready(0, 200))
        }
    }

    @Test fun restoredQueueCountsDistinctOutgoingOnlyAndKeepsVisibleEvidenceLinked() {
        val a = sample(3, before = peer(2))
        val b = sample(9, authored = false, after = peer(10))
        val first = ConversationQueue().append(9, listOf(a, a, b))
        val replay = first.append(9, listOf(a.copy(after = peer(4)), b))
        val restored = ConversationQueue.read(JSONObject(replay.json().toString()))
        assertEquals(2, restored.pending.size)
        assertEquals(9L, restored.cursor)
        assertFalse(restored.ready(0))
        val batch = restored.flush().batch()
        assertEquals(setOf(3L), batch.authoredOwn)
        assertEquals(listOf(2L to 0L, 3L to 2L, 4L to 3L, 9L to 0L, 10L to 9L),
            batch.messages().map { it.id to it.previousId })
    }

    @Test fun thresholdConsumesExactlyOneContactBatchAndLeavesNewArrivals() {
        val initial = ConversationQueue().append(19, firstTwenty.take(19))
        assertFalse(initial.ready(100))
        val ready = initial.append(20, firstTwenty)
        assertTrue(ready.ready(100))
        val newer = ready.append(42, (21L..42L).map { sample(it) })
        val next = newer.finished(ready.batch())
        assertEquals((21L..42L).toList(), next.pending.map { it.sent.id })
        assertTrue(next.ready(100))
        val rest = next.finished(next.batch())
        assertEquals(2, rest.pending.size)
        assertFalse(rest.ready(100))
        assertEquals(42L, rest.cursor)
        assertEquals(rest, rest.append(42, firstTwenty))
    }

    @Test fun delayedNeighborOnFinalizedBoundaryCountsOnlyAsEvidenceInNextBatch() {
        val queue = ConversationQueue().append(20, firstTwenty)
        val done = queue.finished(queue.batch())
        assertTrue(done.pending.isEmpty())
        assertFalse(done.json().toString().contains("发出消息"))
        val late = sample(20, after = peer(21))
        val resumed = ConversationQueue.read(done.json()).append(20, listOf(late, late))
        assertTrue(resumed.pending.isEmpty())
        assertEquals(1, resumed.supplement.size)
        assertFalse(resumed.ready(100))
        val fresh = resumed.append(40, listOf(sample(40)))
        val manual = fresh.flush()
        assertTrue(manual.ready(100))
        assertEquals(listOf(20L to 0L, 21L to 20L, 40L to 0L), manual.batch().messages().map { it.id to it.previousId })
        val finished = manual.finished(manual.batch())
        assertTrue(finished.supplement.isEmpty())
        assertFalse(finished.json().toString().contains("回应21"))
    }

    @Test fun responseThatArrivesWhileModelRunsSurvivesSuccessAndIsDeduplicated() {
        val ready = ConversationQueue().append(20, firstTwenty)
        val batch = ready.batch()
        val late = sample(20, after = peer(21))
        val next = ready.append(20, listOf(late)).finished(batch)
        assertEquals(late, next.supplement.single())
        assertEquals(next, next.append(20, listOf(late)))
    }

    @Test fun failedManualBatchRetainsRowsAndCanRetryAfterBackoffOrOnExplicitFlush() {
        val manual = ConversationQueue().append(3, listOf(sample(3))).flush()
        val failed = manual.failed(1000, "稍后重试")
        assertFalse(failed.ready(1000))
        assertTrue(failed.ready(61_000))
        assertTrue(failed.flush().ready(1000))
        assertEquals(manual.pending, failed.pending)
        assertEquals(failed, ConversationQueue.read(failed.json()))
    }

    @Test fun noPreConsentNeighborsOrUnprovenAuthorship() {
        val clean = sample(8, before = peer(7), after = peer(9)).json().apply { remove("authored") }
        val parsed = requireNotNull(ContactSample.read(clean, 7500))
        assertNull(parsed.before)
        assertEquals(9L, parsed.after?.id)
        assertFalse(parsed.authored)
        assertNull(ContactSample.read(clean, 8500))
    }

    @Test fun newlyConfirmedOlderBubbleCountsOnceEvenAfterHigherIdsHaveCompleted() {
        val ready = ConversationQueue().append(50, (31L..50L).map { sample(it) }).started()
        val done = ConversationQueue.read(ready.finished(ready.batch()).json())
        val outOfOrder = done.append(50, listOf(sample(35), sample(27), sample(27)))
        assertEquals(listOf(27L), outOfOrder.pending.map { it.sent.id })
        assertEquals(50L, outOfOrder.cursor)
        val flushed = outOfOrder.flush().finished(outOfOrder.flush().batch())
        assertEquals(flushed, flushed.append(50, listOf(sample(27))))
    }

    @Test fun concurrentPageOlderThanCurrentCursorStillEnrichesCompletedBoundariesExactlyOnce() {
        val first = ConversationQueue().append(50, (31L..50L).map { sample(it) }).started()
        val done = first.finished(first.batch())
        val stale = done.append(27, listOf(sample(27))).flush()
        assertEquals(50L, stale.cursor)
        val restored = ConversationQueue.read(stale.finished(stale.batch()).json())
        val later = sample(50, after = peer(51))
        val earlier = sample(27, after = peer(28))
        val wrongTime = later.copy(sent = later.sent.copy(time = 55_000))
        val supplemented = restored.append(50, listOf(wrongTime, later)).append(28, listOf(earlier)).flush()
        assertEquals(listOf(later, earlier), supplemented.supplement)
        assertEquals(50L, supplemented.cursor)
        assertTrue(supplemented.pending.isEmpty())
        val finished = ConversationQueue.read(supplemented.finished(supplemented.batch()).json())
        assertEquals(finished, finished.append(27, listOf(earlier)).append(50, listOf(later)))
    }

    @Test fun stalePageDuringRequestMergesNewRowsAndNoCompletedEvidenceReplays() {
        val first = ConversationQueue().append(60, (22L..60L step 2).map { sample(it) }).started()
        val batch = first.batch()
        val late = sample(40, after = peer(41))
        val stale = first.append(40, listOf(sample(27), late))
        val next = ConversationQueue.read(stale.finished(batch).json())
        assertEquals(listOf(27L), next.pending.map { it.sent.id })
        assertEquals(listOf(late), next.supplement)
        assertEquals(next, next.append(40, listOf(late, sample(27))))
        assertEquals(60L, next.cursor)
    }

    @Test fun incompleteFlagsSurviveStorageAndActualTruncationOverridesClaimOfCompleteness() {
        val raw = sample(8, before = peer(7), after = peer(9)).json().apply {
            put("text", "字".repeat(2010))
            getJSONObject("before").put("complete", false)
            getJSONObject("after").remove("complete")
        }
        val sample = requireNotNull(ContactSample.read(raw, 1))
        assertFalse(sample.sent.complete)
        assertFalse(requireNotNull(sample.before).complete)
        assertTrue(requireNotNull(sample.after).complete)
        val queue = ConversationQueue().append(8, listOf(sample))
        assertEquals(queue, ConversationQueue.read(queue.json()))
    }

    @Test fun longConversationFitsEscapedApiPayloadAndDrainsExactlyOriginalThreshold() {
        val config = ReplySettings.fromInput("https://example.org/v1", "test", "chat")
        val rows = (1L..23L).map { id ->
            val row = sample(id)
            row.copy(sent = row.sent.copy(text = "重复一句很长的话".repeat(200)))
        }
        var queue = ConversationQueue().append(23, rows)
        var batches = 0
        while (queue.ready(100)) {
            queue = ConversationQueue.read(queue.started().json())
            val request = ContactModelRequest.prepare(config, queue.batch(), emptyList(), "说话简明", "常用问句")
            assertTrue(request.payload.toString().length <= ContactModelRequest.MAX_CHARS)
            assertTrue(request.messages.isNotEmpty())
            queue = queue.finished(request.batch)
            batches++
        }
        assertTrue(batches > 1)
        assertEquals((21L..23L).toList(), queue.pending.map { it.sent.id })
    }

    @Test fun oneRowContainingHeavilyEscapedTextStillFitsAndProvidesOnlyTheSubmittedEvidence() {
        val config = ReplySettings.fromInput("https://example.org/v1", "test", "chat")
        val escaped = 1.toChar().toString().repeat(2000)
        val base = sample(3, before = peer(2).copy(text = escaped), after = peer(4))
        val row = base.copy(sent = base.sent.copy(text = escaped))
        val prepared = ContactModelRequest.prepare(config, ContactBatch(listOf(row), emptyList()), emptyList(), "", "")
        assertEquals(1, prepared.batch.samples.size)
        assertTrue(prepared.payload.toString().length <= ContactModelRequest.MAX_CHARS)
        assertTrue(prepared.messages.all { it.text.isNotEmpty() && it.text.length < 2000 })
        assertEquals(listOf(false, false, true), prepared.messages.map { it.complete })
    }
}
