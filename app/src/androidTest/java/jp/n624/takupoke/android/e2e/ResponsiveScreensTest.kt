package jp.n624.takupoke.android.e2e

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso
import java.util.concurrent.atomic.AtomicBoolean
import jp.n624.takupoke.android.shell.AppNavigation
import jp.n624.takupoke.android.shell.AppTab
import jp.n624.takupoke.android.shell.ContentView
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.android.testing.SampleData.addStatus
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.countdown.CountdownReminder
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.status.MonitoredService
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ResponsiveScreensTest {
    @get:Rule val compose = createComposeRule()
    private val replies = SampleData.network()
    private val test = TestData(replies)
    private val navigation = AppNavigation()

    @After fun close() = test.close()

    @OptIn(ExperimentalTestApi::class)
    @Test fun compactDisplayAndTabletKeepTheWeekAndLinksInsideTheAvailableSpace() {
        SampleData.fill(test)
        val size = mutableStateOf(DpSize(430.dp, 844.dp))
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size.value)) {
                Box(Modifier.fillMaxSize().padding(start = 16.dp, end = 24.dp).testTag("available")) {
                    AppContent(test.data) { ContentView(navigation) }
                }
            }
        }
        fun frame(tag: String) = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        for ((window, columns) in listOf(
            DpSize(430.dp, 844.dp) to 1, DpSize(820.dp, 1180.dp) to 2, DpSize(1180.dp, 820.dp) to 3,
        )) {
            compose.runOnIdle { size.value = window }
            compose.tap("tab-timetable")
            compose.scrollList("timetable-list", hasTestTag("timetable-week-grid"))
            val available = frame("available")
            val grid = frame("timetable-week-grid")
            assertTrue(grid.left >= available.left && grid.right <= available.right)
            assertTrue(grid.bottom <= frame("tab-timetable").top)
            val pane = "timetable-side-pane"
            if (columns == 1) compose.onNodeWithTag(pane).assertDoesNotExist()
            else {
                assertEquals(frame("timetable-list").right, frame(pane).left, 1f)
                assertTrue(frame(pane).right <= available.right)
            }
            compose.onNodeWithTag("timetable-card-${SampleData.monday}-1").performClick()
            val detail = frame("timetable-detail")
            if (columns > 1) assertTrue(detail.left >= frame(pane).left && detail.right <= frame(pane).right)
            compose.onNodeWithTag("timetable-detail-close").performClick()
            compose.onNodeWithTag("timetable-detail").assertDoesNotExist()
            compose.tap("tab-links")
            val links = listOf("架空リンク1", "架空リンク2", "とても長い名前を持つ架空の学習支援サービスの入口").map {
                compose.onNode(hasText(it) and hasClickAction()).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            }
            val bar = frame("tab-links")
            assertTrue(links.all { it.left >= available.left && it.right <= available.right && it.bottom <= bar.top })
            assertEquals(columns, links.map { it.left }.distinct().size)
            for ((index, link) in links.withIndex()) {
                assertEquals(links.first().width, link.width, 1f)
                if (index >= columns) assertTrue(link.top >= links[index - columns].bottom)
                if (index % columns != 0) {
                    assertTrue(links[index - 1].right <= link.left)
                    assertEquals(links[index - 1].top, link.top, 1f)
                }
            }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun reminderDaysRemainEditableAtLargeTextSizesInBothEditors() {
        SampleData.fill(test, documents = false)
        val model = test.data.countdown
        val original = model.state.value.library
        val automatic = original.automatic
        val personal = original.registrations.first()
        runBlocking {
            check(model.save(automatic.copy(enabled = true, preferences = automatic.preferences.copy(notifications = true)), original))
            check(model.save(personal.copy(preferences = personal.preferences.copy(notifications = true)), personal))
        }
        val scale = mutableStateOf(1f)
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(scale.value)) {
                AppContent(test.data) { ContentView(navigation) }
            }
        }
        compose.tap("tab-settings")
        compose.tap("countdown-settings")
        val field = compose.onNodeWithTag("countdown-reminder-days-0")
        val save = compose.onNodeWithTag("countdown-save")
        fun checkValue(text: String) {
            field.performScrollTo().assertIsDisplayed().assertIsEnabled()
            assertEquals(text, field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            val layouts = mutableListOf<TextLayoutResult>()
            field.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val line = layouts.single { it.layoutInput.text.text == text }
            assertEquals(1, line.lineCount)
            assertTrue(line.size.width <= field.fetchSemanticsNode().size.width)
        }
        for (auto in listOf(true, false)) {
            fun edit() {
                if (auto) compose.tap("countdown-automatic") else compose.tap(hasText(tr("編集")))
                compose.await("countdown-reminder-days-0")
            }
            if (!auto) compose.tap(hasTestTag("countdown-list-card") and hasText("架空の提出日"))
            edit()
            val before = model.state.value.library
            checkValue("7")
            compose.runOnIdle { scale.value = 2f }
            checkValue("7")
            field.performClick()
            for (invalid in listOf("1", "", "365001")) {
                field.performTextReplacement(invalid)
                field.assertIsFocused()
                save.assertIsNotEnabled()
                compose.onNodeWithText(tr("通知の日数・時刻を確認し、同じ条件は一つにしてください。")).performScrollTo().assertIsDisplayed()
                assertEquals(before, model.state.value.library)
            }
            val valid = if (auto) "365000" else "0"
            field.performTextReplacement(valid)
            Espresso.closeSoftKeyboard()
            checkValue(valid)
            save.assertIsEnabled().performClick()
            edit()
            checkValue(valid)
            compose.runOnIdle { scale.value = 1f }
            checkValue(valid)
            compose.tap(hasContentDescription(tr("戻る")))
        }
        val saved = model.state.value.library
        fun expected(days: Int) = listOf(CountdownReminder(days, 20, 0), CountdownReminder(1, 20, 0))
        assertEquals(expected(365000), saved.automatic.preferences.reminders)
        assertEquals(expected(0), saved.registrations.single { it.id == personal.id }.preferences.reminders)
        assertEquals(original.registrations.drop(1), saved.registrations.filter { it.id != personal.id })
    }

    private val endpoint = "https://status.n624.jp/index.json"

    private fun reports(count: Int, updates: Int): ByteArray {
        val template = runBlocking { replies.read(HttpRequest(endpoint, emptyMap()), Int.MAX_VALUE) }
        val page = Json.parseToJsonElement(template.body.decodeToString()).jsonObject
        val included = page.getValue("included").jsonArray.map { it.jsonObject }
        fun item(id: String) = included.single { it["id"] == JsonPrimitive(id) }
        fun relationship(ids: List<String>, type: String) = buildJsonObject {
            putJsonArray("data") {
                for (id in ids) addJsonObject { put("type", type); put("id", id) }
            }
        }
        val reports = (1..count).map { "report-$count-$it" }
        val data = page.getValue("data").jsonObject
        val relations = data.getValue("relationships").jsonObject
        return buildJsonObject {
            putJsonObject("data") {
                data.forEach { (key, value) -> put(key, value) }
                put("relationships", JsonObject(relations + ("status_reports" to relationship(reports, "status_report"))))
            }
            putJsonArray("included") {
                add(item("9028864"))
                add(item("9028865"))
                for (id in reports) {
                    val ids = (1..updates).map { "$id-$it" }
                    addJsonObject {
                        put("type", "status_report")
                        put("id", id)
                        put("attributes", item("active").getValue("attributes"))
                        putJsonObject("relationships") { put("status_updates", relationship(ids, "status_update")) }
                    }
                    for (update in ids) add(JsonObject(item("active-start") + ("id" to JsonPrimitive(update))))
                }
            }
        }.toString().encodeToByteArray()
    }

    @Test fun leavingDuringDecodeAndReturningShowsOnlyTheSecondResponse() {
        replies.addStatus("9028864")
        SampleData.fill(test, documents = false)
        val first = reports(400, 8)
        val second = reports(160, 6)
        val state = test.data.serviceStatus.state
        val left = AtomicBoolean()
        val headers = mapOf("Content-Type" to "application/json")
        replies.answer(endpoint) {
            Handler(Looper.getMainLooper()).post {
                left.set(state.value.checking && state.value.cache.snapshot == null)
                navigation.navigator(AppTab.settings).pop()
            }
            HttpResponse(200, headers, first)
        }
        compose.setContent { AppContent(test.data) { ContentView(navigation) } }
        compose.tap("tab-settings")
        fun open() = compose.tap(hasText(tr("利用中のデータ")) and hasClickAction())
        open()
        waitUntil("left while checking") { left.get() && !state.value.checking }
        compose.onNodeWithTag("status-data-summary").assertDoesNotExist()
        assertNull(state.value.cache.snapshot)
        replies.answer(endpoint) { HttpResponse(200, headers, second) }
        open()
        waitUntil("fresh status") { !state.value.checking && state.value.cache.snapshot != null }
        val resources = checkNotNull(state.value.cache.snapshot).resources
        assertTrue(resources.getValue(MonitoredService.authentication).incidents.isEmpty())
        val incidents = resources.getValue(MonitoredService.api).incidents
        assertEquals((1..160).map { "report-160-$it" }.sorted(), incidents.map { it.id }.sorted())
        for (incident in incidents) {
            assertEquals("架空障害A", incident.title)
            assertEquals((1..6).map { "${incident.id}-$it" }, incident.updates.map { it.id }.sorted())
            assertTrue(incident.updates.all { it.message == "架空停止A" })
        }
        compose.tap("status-service-9028864")
        compose.onNodeWithTag("status-monitor-current").assertIsDisplayed()
        compose.await("status-incident-${incidents.first().id}")
    }
}
