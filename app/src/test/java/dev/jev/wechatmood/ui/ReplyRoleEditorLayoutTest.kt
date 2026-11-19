package dev.jev.wechatmood.ui

import dev.jev.wechatmood.reply.ContactBackground
import dev.jev.wechatmood.reply.ReplyRelationship
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class ReplyRoleEditorLayoutTest {
    @Test fun roleFieldsBelongToThePrivateEditorAndUseStoreLimits() {
        val activities = elements("src/main/AndroidManifest.xml", "activity")
        val editor = activities.single { it.getAttribute("android:name") == ".ui.ReplyRoleEditorActivity" }
        assertEquals("false", editor.getAttribute("android:exported"))

        val managerIds = elements("src/main/res/layout/role_manager.xml").map { it.getAttribute("android:id") }
        val fields = elements("src/main/res/layout/activity_reply_role_editor.xml")
            .associateBy { it.getAttribute("android:id") }
        mapOf("@+id/roleName" to ReplyRelationship.MAX_CUSTOM_LENGTH, "@+id/roleBackground" to ContactBackground.MAX_LENGTH)
            .forEach { (id, limit) ->
                assertTrue("Inline editor field $id returned to the list", id !in managerIds)
                assertEquals(limit.toString(), fields.getValue(id).getAttribute("android:maxLength"))
            }
    }

    private fun elements(path: String, tag: String = "*"): List<Element> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(path))
        val nodes = document.getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }
}
