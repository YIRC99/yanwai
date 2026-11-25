package dev.jev.wechatmood.hook

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Host entry wiring only; actual long-press dispatch remains a device acceptance check. */
class ReplyEntrySafetyTest {
    private val sourceRoot = File("src/main/java/dev/jev/wechatmood")
    private fun source(name: String) = File(sourceRoot, "hook/$name.kt").readText()

    @Test fun `automatic preview tick prepares replies and both entries render bubbles without a modal chooser`() {
        val preview = source("ChatReplyPreview")
        val tick = preview.substringAfter("fun update(").substringBefore("private fun eligible(")
        assertTrue(tick.contains("read(it, page.messages.last().text.trim())"))
        assertTrue(tick.contains("render(result, t)"))
        assertTrue(preview.substringAfter("suspend fun openExisting").contains("render(result, t)"))
        assertTrue(preview.contains("bubbles.show("))
        assertFalse(preview.contains("AlertDialog"))
        assertFalse(preview.contains("setSingleChoiceItems"))
    }

    @Test fun `outside tap parks an active reply and reopening restores the same drawer`() {
        val ui = source("ReplyHostUi")
        val cancel = ui.substringAfter("override fun cancel()").substringBefore("dialog = window")
        assertTrue(cancel.contains("hide()"))
        assertTrue(cancel.contains("super.cancel()"))
        val open = ui.substringAfter("private fun openDrawer(").substringBefore("openingJob = scope.launch")
        assertTrue(open.contains("restoreDrawer"))
        assertTrue(ui.substringAfter("fun hide()").contains("session.cancel()"))
    }

    @Test fun `production does not install native grid injection or duplicate entry implementations`() {
        val forbidden = listOf("NativeReplyPlus", "ReplyPlusEntry", "ReplyPlusItems", "ReplyPlusLabels",
            "ReplyPlusOwnership", "ReplyPlusRebuildGuard", "suggestReplyFromPlus")
        sourceRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val text = file.readText()
            forbidden.forEach { symbol -> assertFalse("${file.name} still contains $symbol", text.contains(symbol)) }
        }
    }

    @Test fun `independent plus row is updated and cleared with its owning chat`() {
        val reply = source("ReplyHostUi")
        assertTrue(reply.contains("plusEntry.update(footer())"))
        assertTrue(reply.substringAfter("fun hide()").contains("plusEntry.clear()"))
        assertTrue(reply.contains("ReplyPlusRow(activity, createAnalysisControl, ::editor) { open() }"))
    }

    @Test fun `expanded plus row mounts on the window without moving native panel content`() {
        val row = source("ReplyPlusRow")
        assertTrue(row.contains("activity.window.decorView as? FrameLayout"))
        assertTrue(row.contains("host.addView("))
        assertTrue(row.contains("Gravity.RIGHT"))
        assertTrue(row.contains("getLocalVisibleRect"))
        assertTrue(row.contains("removeOnGlobalLayoutListener"))
        for (operation in listOf("XposedBridge", "setAdapter(", "setOnItemClickListener(",
            "removeView(panel)", "removeView(content)", "panel.addView(", "found.addView(")) {
            assertFalse("Must not rewrite native grid: $operation", row.contains(operation))
        }
    }

    @Test fun `analysis control lives in plus row and retains long press actions`() {
        val host = source("HostUi")
        assertFalse(host.contains("ActionBarContainer"))
        assertFalse(host.contains("header.addView"))
        assertTrue(source("ReplyPlusRow").contains("row.addView(createAnalysisControl()"))
        assertTrue(host.contains("setOnLongClickListener { showActions(); true }"))
        assertTrue(host.contains("帮我回 / 上次建议"))
        assertTrue(host.contains("0 -> replyUi.open()"))
        assertTrue(host.contains("fun suggestReply(focusMessageId: Long? = null, imageDataUri: String? = null) = replyUi.open(focusMessageId, imageDataUri)"))
        assertTrue(source("MessageMenu").contains("MessageSniffer.suggestReply(view, it)"))
        assertTrue(source("MessageSniffer").contains("ui?.suggestReply(target.messageId, image) == true"))
    }

    @Test fun `app guide directs users to the plus row analysis control`() {
        val guide = File("src/main/res/layout/activity_main.xml").readText()
        assertFalse(guide.contains("点微信「＋」里的「帮我回」"))
        assertFalse(guide.contains("右上角「分析」"))
        assertTrue(guide.contains("长按横条左侧「分析」"))
        assertTrue(guide.contains("帮我回 / 上次建议"))
    }
}
