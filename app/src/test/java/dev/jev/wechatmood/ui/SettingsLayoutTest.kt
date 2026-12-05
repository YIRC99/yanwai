package dev.jev.wechatmood.ui

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/** Resource contracts: choices remain accessible, keys stay out of saved view state. */
class SettingsLayoutTest {
    @Test fun pendingImagesKeepTheirAspectRatioAndOfferAnAccessiblePreviewTarget() {
        val image = elements("pending_message_row").single { it.getAttribute("android:id") == "@+id/image" }
        assertEquals("true", image.getAttribute("android:adjustViewBounds"))
        assertEquals("fitCenter", image.getAttribute("android:scaleType"))
        assertEquals("48dp", image.getAttribute("android:minWidth"))
        assertEquals("48dp", image.getAttribute("android:minHeight"))
        assertEquals("true", image.getAttribute("android:focusable"))
        assertEquals("gone", image.getAttribute("android:visibility"))
        assertTrue(image.getAttribute("android:contentDescription").contains("图片"))
    }

    @Test fun conversationCaptureAndModelNoticesHaveSeparateAccessibleStatusFields() {
        val views = elements("conversation_learning_header").associateBy { it.getAttribute("android:id").substringAfterLast("/") }
        listOf("captureStatus", "status", "notice", "thresholdLabel").forEach { id ->
            assertTrue("Missing field $id", views.containsKey(id))
        }
        listOf("captureStatus", "status", "notice").forEach { id ->
            assertEquals("polite", views.getValue(id).getAttribute("android:accessibilityLiveRegion"))
        }
        assertFalse(elements("conversation_learning_header").any {
            it.getAttribute("android:text").contains("口吻和用户档案共用此设置")
        })
        assertTrue(elements("activity_memory").any { it.getAttribute("android:id") == "@+id/searchInput" })
        assertTrue(elements("activity_todo").any { it.getAttribute("android:id") == "@+id/searchInput" })
        assertEquals("gone", views.getValue("notice").getAttribute("android:visibility"))
        assertEquals("记录此会话的消息", views.getValue("contactCapture").getAttribute("android:text"))
        listOf("editOwnStyle", "deleteOwnStyle").forEach { id ->
            assertTrue("Missing style action $id", views.containsKey(id))
        }
        listOf("peerStyle", "editPeerStyle", "deletePeerStyle").forEach { id ->
            assertFalse("Unexpected peer style view $id", views.containsKey(id))
        }
    }

    @Test fun learningIsAPrimaryHomeCardAndBothModelsShareOneSettingsEntry() {
        val views = elements("activity_main").associateBy { it.getAttribute("android:id").substringAfterLast("/") }
        val analysis = views.getValue("entryAnalysis")
        val icons = listOf("entryMyVoice", "entryMemory", "entryAnalysis", "entryReply").map { id ->
            val card = views.getValue(id)
            assertSame(analysis.parentNode, card.parentNode)
            assertEquals("@style/Yanwai.FeatureCard", card.getAttribute("style"))
            assertEquals(1, card.getElementsByTagName("TextView").length)
            (card.getElementsByTagName("ImageView").item(0) as Element).getAttribute("android:src")
        }
        assertEquals(4, icons.distinct().size)
        assertEquals("口吻", views.getValue("entryMyVoice").getAttribute("android:contentDescription"))
        assertEquals("用户档案", views.getValue("entryMemory").getAttribute("android:contentDescription"))
        val todoCard = views.getValue("entryTodo")
        assertSame(analysis.parentNode, todoCard.parentNode)
        assertEquals("@style/Yanwai.FeatureCard", todoCard.getAttribute("style"))
        assertEquals("待办提醒", todoCard.getAttribute("android:contentDescription"))
        assertEquals("@drawable/feature_todo",
            (todoCard.getElementsByTagName("ImageView").item(0) as Element).getAttribute("android:src"))
        assertFalse(elements("activity_my_voice").any { it.getAttribute("android:id") == "@+id/autoLearn" })
        assertTrue(elements("conversation_learning_header").any { it.getAttribute("android:id") == "@+id/thresholdSlider" })
        assertFalse(views.containsKey("buttonOpenWechat"))
        assertSame(views.getValue("aboutPanel"), views.getValue("openModels").parentNode)
        listOf("openAnalysisModel", "openReplyModelShortcut").forEach {
            assertSame(views.getValue("modelSettingsPanel"), views.getValue(it).parentNode)
        }
    }
    @Test fun analysisAndReplyHaveSeparateFormsWithNoStandaloneJevDestination() {
        val main = elements("activity_main").associateBy { it.getAttribute("android:id") }
        val analysis = main.getValue("@+id/analysisModelPanel")
        assertSame(analysis, main.getValue("@+id/analysisOptions").parentNode)
        assertSame(analysis, main.getValue("@+id/jevConnection").parentNode)
        assertSame(analysis, main.getValue("@+id/analysisModelSettings").parentNode)
        assertSame(main.getValue("@+id/replyModelPanel"), main.getValue("@+id/replySettings").parentNode)
        assertFalse(main.containsKey("@+id/modelTabs"))
    }

    @Test fun replyPageOffersRoleManagementAndKeepsOnlyUsefulInstructions() {
        val nodes = elements("activity_main")
        assertFalse(nodes.any { it.getAttribute("android:text").contains("不需要额外开启许可") })
        assertTrue(nodes.any { it.getAttribute("android:id") == "@+id/replyHelp" })
        assertTrue(nodes.any { it.getAttribute("android:id") == "@+id/roleManager" })
    }
    @Test fun analysisPageDoesNotContainCredentialsOrConditionalModelForms() {
        val nodes = elements("intent_settings")
        assertFalse("Model credentials belong on a dedicated page", nodes.any {
            it.getAttribute("android:inputType") == "textPassword"
        })
        listOf("openModelSettings", "openDisplay").forEach { id ->
            assertTrue("Missing detail entry $id", nodes.any { it.getAttribute("android:id") == "@+id/$id" })
        }
        assertFalse(nodes.any { it.tagName.endsWith("MaterialButtonToggleGroup") })
    }

    @Test fun manualReplyDoesNotRequireAnExtraPermissionSwitch() {
        assertFalse(elements("reply_settings").any { it.getAttribute("android:id") == "@+id/replyConsent" })
    }
    private fun elements(name: String): List<Element> {
        val file = File("src/main/res/layout/$name.xml")
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("*")
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    @Test fun oneAnalysisPickerOffersJevAndEveryLanguageModelService() {
        val picker = elements("analysis_options").single { it.getAttribute("android:id") == "@+id/analysisChoice" }
        assertEquals("none", picker.getAttribute("android:inputType"))
        val choices = AnalysisModelChoice.choices
        assertEquals(1, choices.count { it == AnalysisModelChoice.Jev })
        assertEquals(1, choices.count { it == AnalysisModelChoice.SharedReply })
        assertEquals(dev.jev.wechatmood.reply.ReplyProvider.entries.toSet(),
            choices.filterIsInstance<AnalysisModelChoice.LanguageModel>().map { it.provider }.toSet())
    }

    @Test fun analysisAndReplyShareTheCredentialFieldsAndHideIdleListFeedback() {
        listOf("analysis_model_settings", "reply_settings").forEach { layout ->
            val form = elements(layout)
            assertEquals(1, form.count { it.tagName == "include" && it.getAttribute("layout") == "@layout/model_connection_fields" })
        }
        val fields = elements("model_connection_fields")
        val ids = fields.map { it.getAttribute("android:id").substringAfterLast("/") }
        assertTrue(ids.indexOf("apiKey") in 0 until ids.indexOf("providerConsole"))
        assertTrue(ids.indexOf("model") in 0 until ids.indexOf("fetchModels"))
        assertEquals("gone", fields.single { it.getAttribute("android:id") == "@+id/modelsStatus" }.getAttribute("android:visibility"))
    }

    @Test fun diagnosticSwitchRestoresFromPreferencesOnly() {
        val toggle = elements("activity_main").single { it.getAttribute("android:id") == "@+id/switchExplore" }
        assertEquals("false", toggle.getAttribute("android:saveEnabled"))
    }

    @Test fun secretsNeverEnterAndroidSavedViewState() {
        listOf("activity_main", "intent_settings", "model_connection_fields").forEach { layout ->
            elements(layout).filter { it.getAttribute("android:inputType") == "textPassword" }.forEach {
                assertEquals("$layout must not persist keys in instance state", "false", it.getAttribute("android:saveEnabled"))
                assertEquals("no", it.getAttribute("android:importantForAutofill"))
            }
        }
    }

    @Test fun cardDisplayControlsHaveOneHomeOutsideModelForms() {
        val controls = listOf("showIntent", "showConcern", "showTone", "inlineAnalysis")
        val modelForms = elements("intent_settings") + elements("reply_settings")
        assertFalse(modelForms.any { it.getAttribute("android:id").removePrefix("@+id/") in controls })
        controls.forEach { id ->
            assertEquals(1, elements("activity_main").count { it.getAttribute("android:id") == "@+id/$id" })
        }
    }

    @Test fun themeOverridesMaterial3SurfaceContainersAndDialogTheme() {
        val items = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/values/themes.xml"))
            .getElementsByTagName("item")
        val names = (0 until items.length).map { (items.item(it) as Element).getAttribute("name") }.toSet()
        listOf(
            "colorSurfaceContainerLow",
            "colorSurfaceContainer",
            "colorSurfaceContainerHigh",
            "materialAlertDialogTheme",
            "materialSwitchStyle",
            "sliderStyle",
        ).forEach { attr ->
            assertTrue("Missing botanical theme override for $attr", attr in names)
        }
    }

    @Test fun contactDetailAndTodoProvideQuickSwitchingAndFilteringControls() {
        val memoryHeader = elements("conversation_learning_header")
            .associateBy { it.getAttribute("android:id").substringAfterLast("/") }
        listOf("trackToggle", "trackStyle", "trackProfile", "enableGlobalCapture").forEach { id ->
            assertTrue("Missing contact detail control $id", memoryHeader.containsKey(id))
        }
        val todoHeader = elements("todo_header")
            .associateBy { it.getAttribute("android:id").substringAfterLast("/") }
        listOf("filterGroup", "filterAll", "filterPending", "filterScheduled", "filterDismissed").forEach { id ->
            assertTrue("Missing todo filter control $id", todoHeader.containsKey(id))
        }
        val editorNodes = elements("activity_reply_role_editor")
            .associateBy { it.getAttribute("android:id").substringAfterLast("/") }
        val scroll = editorNodes.getValue("editorScroll")
        var parent = editorNodes.getValue("back").parentNode
        while (parent != null) {
            assertNotSame("Back button must remain anchored outside editorScroll", scroll, parent)
            parent = parent.parentNode
        }
    }

    @Test fun usageCalendarDialogIsScrollableAndAvoidsGreedyEmptyViewPlaceholders() {
        val nodes = elements("token_usage_calendar_dialog")
        assertEquals("ScrollView", nodes.first().tagName)
        val grid = nodes.single { it.getAttribute("android:id") == "@+id/calendarGrid" }
        assertEquals("vertical", grid.getAttribute("android:orientation"))
        val visuals = File("src/main/java/dev/jev/wechatmood/ui/UsageVisuals.kt").readText()
        assertFalse(
            "Bare View(ctx) with wrap_content consumes AT_MOST dialog height and collapses calendar rows",
            visuals.contains("line.addView(View(ctx), weight())"),
        )
        assertTrue(visuals.contains("Space(ctx)"))
    }
}
