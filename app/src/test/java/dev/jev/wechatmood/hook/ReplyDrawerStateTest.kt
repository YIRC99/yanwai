package dev.jev.wechatmood.hook

import dev.jev.wechatmood.reply.*
import org.junit.Assert.*
import org.junit.Test

class ReplyDrawerStateTest {
    private val context = ReplyContext("alice", listOf(ReplyMessage(1, "对方", 1, "明天见")))
    private val reply = RememberedReply(context, ReplySuggestion(listOf("好呀", "明天见"), "回应约定"), selectedPart = 1)

    @Test fun `pending generation finishes with the drawer parked and resumes its original result`() {
        val composition = ReplyComposition()
        val drawer = ReplyDrawerState(composition)
        assertTrue(drawer.parkIfWorking(true))
        drawer.dismissPreview()
        assertTrue(composition.accept(context, reply.suggestion, "", null, ReplyRelationship.UNSPECIFIED))
        drawer.showResults()
        assertFalse(drawer.restore(sameOwner = false, sameTarget = true))
        assertFalse(drawer.restore(sameOwner = true, sameTarget = false))
        assertTrue(drawer.restore(sameOwner = true, sameTarget = true))
        assertEquals("好呀", composition.selectedText)
        assertFalse(drawer.restore(true, true))
        assertFalse(drawer.parkIfWorking(false))
    }

    @Test fun `opening starts in the form without a usable previous reply`() {
        val empty = ReplyDrawerState(ReplyComposition())
        assertFalse(empty.showingResults)
        empty.showResults()
        assertFalse(empty.showingResults)
        assertFalse(ReplyDrawerState(ReplyComposition(reply, ReplyIdentitySetting(ReplyRelationship.FRIEND))).showingResults)
    }

    @Test fun `restoring or revisiting choices preserves the selected reply`() {
        val composition = ReplyComposition(reply)
        val drawer = ReplyDrawerState(composition)
        assertTrue(drawer.showingResults)
        drawer.edit()
        assertFalse(drawer.showingResults)
        drawer.topicsMode = true
        drawer.showResults()
        assertTrue(drawer.showingResults)
        assertFalse(drawer.topicsMode)
        assertEquals("明天见", composition.selectedText)
    }

    @Test fun `loading or unsaved edits block all actions and changed history blocks old text only`() {
        val composition = ReplyComposition(reply)
        val drawer = ReplyDrawerState(composition)
        assertTrue(drawer.canUse(working = false, dirtyRole = false))
        assertFalse(drawer.canRequest(working = true, dirtyRole = false))
        assertFalse(drawer.canUse(working = true, dirtyRole = false))
        assertFalse(drawer.canUse(working = false, dirtyRole = true))
        composition.historyLimit = 30
        assertFalse(drawer.canUse(working = false, dirtyRole = false))
        assertTrue(drawer.canRequest(working = false, dirtyRole = false))
    }
}
