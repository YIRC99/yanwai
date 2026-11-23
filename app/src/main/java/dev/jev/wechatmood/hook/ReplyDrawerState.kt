package dev.jev.wechatmood.hook

import dev.jev.wechatmood.reply.ReplyComposition

internal class ReplyDrawerState(private val composition: ReplyComposition) {
    var topicsMode = composition.result?.topics != null
    var showingResults = composition.result != null && composition.canUse
        private set
    private var parked = false
    var showParkedPreview = false
        private set

    fun parkIfWorking(working: Boolean): Boolean {
        parked = working
        showParkedPreview = working
        return working
    }
    fun dismissPreview() { showParkedPreview = false }
    fun restore(sameOwner: Boolean, sameTarget: Boolean): Boolean {
        if (!parked || !sameOwner || !sameTarget) return false
        parked = false
        showParkedPreview = false
        return true
    }

    fun edit() { showingResults = false }

    fun showResults() {
        val result = composition.result ?: return
        topicsMode = result.topics != null
        showingResults = true
    }

    fun canRequest(working: Boolean, dirtyRole: Boolean) =
        !working && !dirtyRole && composition.hasValidRelationship

    fun canUse(working: Boolean, dirtyRole: Boolean) =
        canRequest(working, dirtyRole) && composition.canUse
}
