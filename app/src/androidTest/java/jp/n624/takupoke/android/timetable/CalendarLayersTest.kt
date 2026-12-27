package jp.n624.takupoke.android.timetable

import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.database.MatrixCursor
import android.net.Uri
import android.provider.CalendarContract
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import jp.n624.takupoke.android.home.*
import jp.n624.takupoke.android.personal.*
import jp.n624.takupoke.android.shell.*
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.home.HomeSchedule
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.materials.*
import jp.n624.takupoke.core.pdf.*
import jp.n624.takupoke.core.personal.*
import jp.n624.takupoke.core.special.*
import jp.n624.takupoke.core.times.*
import jp.n624.takupoke.core.timetable.TimetablePresentation
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CalendarLayersTest {
    @get:Rule val compose = createComposeRule()
    private val app = TestData()
    private val language = L10n.language
    private val monday = LocalDate.of(2032, 4, 12)
    private val scope = MainScope()
    private val defaults = MemoryPreferences()
    private val settings = TimetableSettings(defaults).apply { selectedClasses.value = "3_IT" }
    private val page = mutableStateOf("settings")

    // A read-only provider deliberately returns other calendars too.
    private val provider = object : ContentProvider() {
        override fun onCreate() = true
        override fun insert(uri: Uri, values: ContentValues?) = error("insert")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("delete")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = error("update")
        override fun getType(uri: Uri): String? = null
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
            val result = MatrixCursor(requireNotNull(projection).toList().toTypedArray())
            if (uri == CalendarContract.Calendars.CONTENT_URI) {
                for (id in 1..3) result.addRow(arrayOf(id, "架空予定表$id", "架空", "local", "sample", null))
            } else {
                check(uri.toString().startsWith(CalendarContract.Instances.CONTENT_URI.toString()))
                check(selection?.startsWith("calendar_id IN (") == true)
                val midnight = monday.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                result.addRow(arrayOf(1, 1, midnight, midnight + 86_400_000, 1, "架空終日", null))
                fun timed(id: Int, title: String, hour: Int, minute: Int, duration: Int) {
                    val start = monday.dateInJapan(hour, minute)!!.toEpochMilli()
                    result.addRow(arrayOf(id, result.count + 1, start, start + duration * 60_000L, 0, title, "架空会議室"))
                }
                timed(1, "架空面談", 9, 0, 60)
                timed(2, "架空通院", 17, 0, 30)
                timed(2, "架空連絡", 18, 0, 5)
                timed(2, "架空夜", 19, 0, 90)
                for (name in listOf("架空講習", "架空説明会", "架空見学")) timed(3, name, 9, 0, 45)
            }
            return result
        }
    }
    private val context = object : ContextWrapper(targetContext) {
        private val resolver = ContentResolver.wrap(provider)
        override fun getContentResolver() = resolver
        override fun checkSelfPermission(permission: String) =
            if (permission == Manifest.permission.READ_CALENDAR) PackageManager.PERMISSION_GRANTED else super.checkSelfPermission(permission)
    }
    private val calendar = CalendarPersonalEventSource(context, defaults)
    private val model = PersonalEventsModel(object : PersonalEventSource by calendar {
        override fun observe(onChange: (() -> Unit)?) = Unit
    }, defaults, scope)

    @After fun close() {
        scope.cancel()
        app.close()
        L10n.language = language
    }

    private fun show() {
        L10n.language = AppLanguage.JAPANESE
        val pdf = PDFAnalysis(kind = MaterialKind.timetable, sourceDigest = "sample", sourceName = "example.pdf",
            parsedAt = Instant.EPOCH, schoolYear = 2032, term = "前期",
            lessons = listOf(1, 3).map { PDFLesson("3_IT", 1, it, TimetableLessonNames("架空授業$it"), "", 1) },
            events = emptyList(), notices = emptyList())
        val times = TimetableTimes(1, listOf(TimetableTimes.Day(monday.toString(), (1..8).map {
            val h = (it + 8).toString().padStart(2, '0')
            TimetableTimes.Period(it, "$h:00", "$h:45")
        })))
        val sources = TimetableSources(MaterialLibraryState(pdfAnalyses = mapOf(MaterialKind.timetable.rawValue to pdf)),
            SourceLoad(ready = true), times = SavedTimetableTimes("sample", Instant.EPOCH, times))
        val home = HomeSchedule(TimetablePresentation(sources.schedule(true), null), monday, listOf("3_IT"), false)
        val actions = object : TimetableDestinations {
            override fun showPersonalEvents(shown: Boolean) { model.showsInTimetable = shown }
            @Composable override fun PersonalEvents(day: LocalDate, close: () -> Unit) = PersonalEventDayView(day, model, close)
            override fun open(action: TimetableWeekNotice.Action) = Unit
            override fun retryMaterials() = Unit
            override fun chooseClasses() = Unit
            override fun chooseChangeClasses() = Unit
        }
        onMain { model.show(monday, UUID.randomUUID()) }
        compose.setContent {
            AppContent(app.data) {
                NavigationHost(remember { Navigator() }) {
                    val personal by model.state.collectAsState()
                    when (page.value) {
                        "settings" -> PersonalEventsSettingsView(model)
                        "week" -> TimetableScreen(sources, settings, personal, actions, { monday }, remember { TimetableScreenState(monday) })
                        else -> Column(Modifier.verticalScroll(rememberScrollState())) {
                            HomeTodayView(HomeTodayState(home, monday.dateInJapan(8)!!, ScheduleLoadState.ready,
                                sources.specials.copy(ready = true), true, true,
                                personalEvents = if (personal.showsOnHome) personal.items(monday) else emptyList()),
                                HomeTodayActions({}, {}, {}, {}, {}, {})) {}
                        }
                    }
                }
            }
        }
    }

    private fun toggle(id: String) = compose.onNodeWithTag("personal-events-$id").performScrollTo().performClick()
    private fun choose(id: Int) = compose.onNodeWithText("架空予定表$id").performScrollTo().performClick()
    private fun week(count: Int) {
        page.value = "week"
        compose.scrollList("timetable-list", hasTestTag("timetable-week-grid"))
        compose.onAllNodesWithTag("personal-event-box-$monday").assertCountEquals(count)
        for (p in 1..8) compose.onAllNodesWithTag("timetable-card-$monday-$p").assertCountEquals(if (p == 1 || p == 3) 1 else 0)
    }
    private fun widgets() = compose.runOnIdle { model.widgetEvents(setOf(monday)) }

    @Test fun providerChoicesIndependentlyControlHomeWeekAndWidgets() {
        show()
        compose.onNodeWithTag("personal-events-home").assertDoesNotExist()
        toggle("enabled")
        compose.await(hasText("架空予定表1"))
        week(0)
        page.value = "settings"
        choose(1).assertIsOn()
        compose.waitUntil(10_000) { model.state.value.items(monday).size == 2 }
        week(1)
        val header = compose.onNodeWithTag("personal-events-$monday")
        header.assertContentDescriptionEquals("4月12日の個人予定、2件")
        val box = compose.onNodeWithTag("personal-event-box-$monday")
        box.assertContentDescriptionEquals("架空面談")
        assertEquals("09:00〜10:00", box.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        val first = compose.onNodeWithTag("timetable-card-$monday-1").fetchSemanticsNode()
        assertTrue("架空面談" in first.config[SemanticsProperties.StateDescription])
        assertFalse(SemanticsProperties.StateDescription in compose.onNodeWithTag("timetable-card-$monday-3").fetchSemanticsNode().config)
        for (button in listOf(box, header)) {
            button.performClick()
            compose.onAllNodesWithTag("personal-event-row").assertCountEquals(2)
            compose.onNode(hasText("架空面談") and hasText("架空会議室", substring = true)).assertExists()
            compose.onNodeWithText("架空夜").assertDoesNotExist()
            compose.onNodeWithContentDescription("閉じる").performClick()
        }
        val height = header.fetchSemanticsNode().size.height
        compose.scrollList("timetable-list", hasTestTag("timetable-layer-personal"))
        compose.onNodeWithTag("timetable-layer-personal").performClick()
        week(0)
        assertTrue(header.fetchSemanticsNode().size.height > height)
        compose.scrollList("timetable-list", hasTestTag("timetable-layer-changes"))
        compose.onNodeWithTag("timetable-layer-changes").assertIsSelected()
        compose.scrollList("timetable-list", hasTestTag("timetable-layer-personal"))
        compose.onNodeWithTag("timetable-layer-personal").performClick()
        page.value = "home"
        compose.onNodeWithTag("personal-event-row").assertDoesNotExist()
        assertEquals(PersonalEventsModel.WidgetEvents.Off, widgets())
        page.value = "settings"
        toggle("home").assertIsOn()
        toggle("widgets").assertIsOn()
        toggle("widget-priority")
        compose.onNodeWithText("授業を優先").performClick()
        page.value = "home"
        compose.onNode(hasText("架空面談") and hasText("09:00〜10:00", substring = true)).assertExists()
        val snapshot = (widgets() as PersonalEventsModel.WidgetEvents.Events).value
        assertEquals(PersonalEventWidgetPriority.lessons, snapshot.priority)
        assertEquals(PersonalEventExactStyle.frame, snapshot.style)
        assertEquals(listOf("架空終日", "架空面談"), snapshot.days.getValue(monday).map { it.event.title })
        page.value = "settings"
        choose(1).assertIsOff()
        choose(2).assertIsOn()
        compose.waitUntil(10_000) { model.state.value.items(monday).any { it.event.title == "架空夜" } }
        page.value = "home"
        compose.onNodeWithText("架空夜").assertExists()
        compose.onNodeWithText("架空面談").assertDoesNotExist()
        week(3)
        val evening = listOf("架空通院", "架空連絡", "架空夜").map { compose.onNodeWithContentDescription(it).fetchSemanticsNode() }
        assertEquals(1, evening.map { it.size.width }.distinct().size)
        assertTrue(evening.zipWithNext().all { (a, b) -> a.positionInRoot.y < b.positionInRoot.y })
        assertTrue(evening.last().size.height > evening.first().size.height)
        page.value = "settings"
        choose(2)
        choose(3)
        compose.waitUntil(10_000) { model.state.value.items(monday).any { it.event.title == "架空講習" } }
        for (filled in listOf(false, true)) {
            if (filled) {
                page.value = "settings"
                toggle("exact-style")
                compose.onNodeWithText("塗りつぶし").performClick()
            }
            week(3)
            val names = listOf("架空講習", "架空説明会", "架空見学").map { compose.onNodeWithContentDescription(it).fetchSemanticsNode() }
            assertEquals(if (filled) 1 else 3, names.map { it.positionInRoot.y }.distinct().size)
            assertEquals(if (filled) 3 else 1, names.map { it.positionInRoot.x }.distinct().size)
        }
        page.value = "settings"
        toggle("enabled").assertIsOff()
        compose.onNodeWithTag("personal-events-home").assertDoesNotExist()
        week(0)
        compose.onNodeWithTag("timetable-layer-personal").assertDoesNotExist()
        page.value = "home"
        compose.onNodeWithTag("personal-event-row").assertDoesNotExist()
        assertEquals(PersonalEventsModel.WidgetEvents.Off, widgets())
    }
}
