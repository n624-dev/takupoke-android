package jp.n624.takupoke.android.timetable

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.Navigator
import jp.n624.takupoke.android.testing.AppContent
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.materials.MaterialRecord
import jp.n624.takupoke.core.materials.MaterialSource
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.personal.PersonalEventsState
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.timetable.TimetableSchedule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private val monday = LocalDate.of(2032, 4, 12)

class TimetableScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @Before fun useJapanese() {
        L10n.language = AppLanguage.JAPANESE
    }

    private val app = TestData()

    @After fun closeData() = app.close()

    private val className = TimetableSchedule.selectableClasses.first()
    private val settings = TimetableSettings(MemoryPreferences()).apply { selectedClasses.value = className }
    private val destinations = RecordingDestinations()
    private val state = TimetableScreenState(monday)

    private fun lesson(period: Int, name: String) =
        PDFLesson(className, 1, period, TimetableLessonNames(name, "架空教員A", "架空教室A"), "", 1)

    private val sources = TimetableSources(
        materials = MaterialLibraryState(
            pdfAnalyses = mapOf(
                MaterialKind.timetable.rawValue to PDFAnalysis(
                    kind = MaterialKind.timetable, sourceDigest = "fictional", sourceName = "fictional.pdf", parsedAt = Instant.EPOCH,
                    schoolYear = 2032, term = "前期", lessons = listOf(lesson(1, "架空科目A"), lesson(3, "架空科目B")),
                    events = emptyList(), notices = emptyList(),
                ),
            ),
            changeAnalysis = ChangeAnalysis(
                sourceDigest = "fictional", sourceName = "fictional.xlsx", parsedAt = Instant.EPOCH,
                records = listOf(
                    ScheduleChange("2032-04-12", className, "3", "架空科目B", "架空科目C", "架空教員C", "架空教室C", "", "", ""),
                ),
            ),
        ),
        materialsLoad = SourceLoad(ready = true),
    )

    private fun show(sources: TimetableSources = this.sources, personal: PersonalEventsState = PersonalEventsState()) =
        show(personal) { sources }

    private fun show(personal: PersonalEventsState = PersonalEventsState(), sources: () -> TimetableSources) =
        compose.setContent {
            AppContent(app.data) {
                CompositionLocalProvider(LocalNavigator provides Navigator()) {
                    TimetableScreen(sources(), settings, personal, destinations, { monday }, state)
                }
            }
        }

    private fun scrollTo(tag: String) = compose.onNodeWithTag("timetable-list").performScrollToNode(hasTestTag(tag))

    @Test
    fun lessonOpensItsDetailAndCloses() {
        show()
        scrollTo("timetable-week-grid")
        compose.onNodeWithTag("timetable-card-2032-04-12-1").performScrollTo().performClick()
        compose.onNodeWithTag("timetable-detail").assertIsDisplayed()
        assertTrue(state.detail is TimetableDetail.Lesson)
        compose.onNodeWithTag("timetable-detail-close").performClick()
        compose.waitForIdle()
        assertEquals(null, state.detail)
    }

    @Test
    fun anUpdateCheckWithoutChangesKeepsTheDetailOpen() {
        fun checked(at: Instant?) = sources.copy(
            materials = sources.materials.replacing(
                MaterialRecord(
                    MaterialKind.changes, MaterialSource(), "fictional.xlsx", "fictional.xlsx", 10, "fictional",
                    acquiredAt = Instant.EPOCH, lastAcquiredAt = at, lastCheckedAt = at,
                ),
            ),
        )
        val shown = mutableStateOf(checked(null))
        show { shown.value }
        scrollTo("change-list-row")
        compose.onAllNodesWithTag("change-list-row").onFirst().performClick()
        compose.onNodeWithTag("change-detail-subject").assertExists()

        shown.value = checked(Instant.EPOCH.plusSeconds(60))
        compose.waitForIdle()
        assertTrue(state.detail is TimetableDetail.Change)

        val analysis = checkNotNull(sources.materials.changeAnalysis).copy(parsedAt = Instant.EPOCH.plusSeconds(60))
        shown.value = sources.copy(materials = sources.materials.copy(changeAnalysis = analysis))
        compose.waitForIdle()
        assertEquals(null, state.detail)
    }

    @Test
    fun changesToggleHidesOnlyTheChangesOfTheGrid() {
        show()
        compose.onNodeWithTag("timetable-layer-changes").performClick()
        compose.waitForIdle()
        assertEquals(false, settings.includesChanges.value)
        scrollTo("change-list-row")
        compose.onAllNodesWithTag("change-list-row").assertCountEquals(1)
        // Without the calendar permission and choice there is no switch for personal events.
        compose.onAllNodesWithTag("timetable-layer-personal").assertCountEquals(0)
    }

    @Test
    fun personalToggleAppearsWhenEnabled() {
        show(personal = PersonalEventsState(enabled = true))
        compose.onNodeWithTag("timetable-layer-personal").performClick()
        assertEquals(listOf(false), destinations.personal)
    }

    @Test
    fun weekButtonsMoveByOneWeek() {
        show()
        compose.onNodeWithTag("timetable-week-next").performClick()
        compose.waitForIdle()
        assertEquals(monday.plusDays(7), state.week)
        compose.onNodeWithTag("timetable-week-previous").performClick()
        compose.waitForIdle()
        assertEquals(monday, state.week)
    }

    @Test
    fun changeRowOpensTheDifference() {
        show()
        scrollTo("change-list-row")
        compose.onAllNodesWithTag("change-list-row").onFirst().performClick()
        compose.onNodeWithTag("change-detail-subject").assertExists()
        assertTrue(state.detail is TimetableDetail.Change)
    }

    @Test
    fun missingMaterialsWarnAndLeadToTheirScreen() {
        show(TimetableSources(materialsLoad = SourceLoad(ready = true)))
        scrollTo("timetable-week-notice-disclosure")
        compose.onNodeWithTag("timetable-week-notice-disclosure").performClick()
        compose.waitForIdle()
        assertTrue(state.noticesExpanded)
        compose.onNodeWithTag("timetable-warning-timetable").assertExists()
    }

    @Test
    fun failedReadingOffersARetry() {
        show(TimetableSources(materialsLoad = SourceLoad(failed = true, message = "架空の失敗")))
        compose.onNodeWithText("架空の失敗").assertIsDisplayed()
        compose.onNodeWithTag("timetable-retry").performClick()
        assertEquals(1, destinations.retries)
    }
}

/** Remembers what the screen asked for. */
private class RecordingDestinations : TimetableDestinations {
    var retries = 0
    val personal = mutableListOf<Boolean>()

    override fun retryMaterials() {
        retries++
    }

    override fun open(action: TimetableWeekNotice.Action) = Unit
    override fun chooseClasses() = Unit
    override fun chooseChangeClasses() = Unit

    override fun showPersonalEvents(shown: Boolean) {
        personal += shown
    }

    @Composable
    override fun PersonalEvents(day: LocalDate, close: () -> Unit) = Text("$day")
}
