package jp.n624.takupoke.android.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.android.shell.TakupokeTheme
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.home.HomeSchedule
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFEventClassification
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.PDFSchoolEvent
import jp.n624.takupoke.core.personal.PersonalEvent
import jp.n624.takupoke.core.personal.PersonalEventDay
import jp.n624.takupoke.core.special.ScheduleLoadState
import jp.n624.takupoke.core.special.SpecialScheduleAvailability
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import jp.n624.takupoke.core.timetable.TimetablePresentation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private const val CLASS_NAME = "1_ZZ"
private val monday = LocalDate.of(2032, 4, 5)

private val timetable = PDFAnalysis(
    kind = MaterialKind.timetable, sourceDigest = "fictional", sourceName = "fictional.pdf", parsedAt = Instant.EPOCH,
    schoolYear = 2032, term = "前期",
    lessons = listOf(
        PDFLesson(CLASS_NAME, 1, 1, TimetableLessonNames("架空科目A", "架空教員A", "架空教室A"), "", 1),
        PDFLesson(CLASS_NAME, 1, 3, TimetableLessonNames("架空科目B", "架空教員B", "架空教室B"), "", 1),
    ),
    events = emptyList(), notices = emptyList(),
)

private val events = PDFAnalysis(
    kind = MaterialKind.events, sourceDigest = "fictional", sourceName = "fictional", parsedAt = Instant.EPOCH, schoolYear = 2032,
    lessons = emptyList(),
    events = listOf("架空行事A", "架空行事B").map { PDFSchoolEvent("2032-04-05", scope = "全クラス", title = it, page = 0) },
    notices = emptyList(),
)

private fun changes(vararg notes: String) = ChangeAnalysis(
    sourceDigest = "fictional", sourceName = "fictional.xlsx", defaultYear = 2032, parsedAt = Instant.EPOCH,
    records = notes.map { note ->
        ScheduleChange(
            changeDate = "2032-04-05", className = CLASS_NAME, period = "3", beforeSubject = "架空科目B", afterSubject = "架空科目C",
            teacher = "架空教員C", room = "架空教室C", note = note, rawText = "", canonicalText = "",
        )
    },
)

private fun today(
    timetable: PDFAnalysis? = null,
    changes: ChangeAnalysis? = changes(),
    events: PDFAnalysis? = null,
    classes: List<String> = listOf(CLASS_NAME),
    day: LocalDate = monday,
    now: String = "2032-04-04T23:55:00Z",
    materials: ScheduleLoadState = ScheduleLoadState.ready,
): HomeTodayState {
    val schedule = TimetableDaySchedule(timetable, changes, events, emptyList(), includesChanges = true)
    return HomeTodayState(
        home = HomeSchedule(TimetablePresentation(schedule, rules = null), day, classes, international = false),
        now = Instant.parse(now),
        materials = materials,
        specials = SpecialScheduleAvailability(true, busy = false, failed = false, sources = emptyMap(), records = emptyMap()),
        eventsReady = true,
        eventsAvailable = true,
    )
}

class HomeTodayViewTest {
    @get:Rule val compose = createComposeRule()

    @Before fun useJapanese() {
        L10n.language = AppLanguage.JAPANESE
    }

    private val calls = mutableListOf<String>()
    private val selections = mutableListOf<HomeSchedule.Selection>()
    private var state by mutableStateOf(today())

    private fun show(value: HomeTodayState) {
        state = value
        val actions = HomeTodayActions(
            openTimetable = { calls += "timetable" },
            retryLoading = { calls += "retry" },
            retrySpecials = { calls += "retrySpecials" },
            openSpecial = { calls += it.name },
            selectClass = { calls += "class" },
            select = { selections += it },
        )
        compose.setContent {
            TakupokeTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    HomeTodayView(state, actions) { Text("架空の行事の警告") }
                }
            }
        }
    }

    @Test
    fun lessonsShowTimeNamesAndTheOneInProgress() {
        show(today(timetable, events = events))
        compose.onNodeWithText("架空行事A・架空行事B").assertIsDisplayed()
        compose.onNodeWithText("架空の行事の警告").assertIsDisplayed()
        val rows = compose.onAllNodesWithTag("home-lesson-row")
        rows.assertCountEquals(2)
        rows[0].assertContentDescriptionEquals("科目、架空科目A、時刻、08:50〜09:35、教員、架空教員A、教室、架空教室A、授業中")
        rows[1].assertContentDescriptionEquals("科目、架空科目B、時刻、10:30〜11:15、教員、架空教員B、教室、架空教室B")
        compose.onAllNodesWithTag("home-lesson-in-progress", useUnmergedTree = true).assertCountEquals(1)
        rows[0].performClick()
        val lesson = (selections.single() as HomeSchedule.Selection.Lesson).selection
        assertEquals("架空科目A", lesson.lesson.names.subject)
        assertEquals(monday, lesson.date)

        // The mark follows the time.
        state = today(timetable, events = events, now = "2032-04-05T00:35:00Z")
        compose.onAllNodesWithText("授業中", useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithTag("home-lesson-row").assertCountEquals(2)
    }

    @Test
    fun clockChangesAtEachBoundaryUpdateTheSpokenAndVisibleLabel() {
        show(today(timetable, now = "2032-04-04T23:49:59Z"))
        val label = "科目、架空科目A、時刻、08:50〜09:35、教員、架空教員A、教室、架空教室A"
        fun checkLabel(active: Boolean) {
            val rows = compose.onAllNodesWithTag("home-lesson-row")
            rows.assertCountEquals(2)
            rows[0].assertContentDescriptionEquals(if (active) "$label、授業中" else label)
            rows[1].assertContentDescriptionEquals("科目、架空科目B、時刻、10:30〜11:15、教員、架空教員B、教室、架空教室B")
            compose.onAllNodesWithText("授業中", useUnmergedTree = true).assertCountEquals(if (active) 1 else 0)
        }
        checkLabel(false)
        state = today(timetable, now = "2032-04-04T23:50:00Z")
        checkLabel(true)
        state = today(timetable, now = "2032-04-05T00:35:00Z")
        checkLabel(false)
    }

    @Test
    fun lateMakeupIsOneHomeLessonWithNoInventedClock() {
        val original = changes("補講")
        val late = original.records.single().copy(period = "9,10", beforeSubject = "", afterSubject = "架空夜間科目")
        show(today(timetable, changes = original.copy(records = listOf(late))))
        val rows = compose.onAllNodesWithTag("home-lesson-row")
        rows.assertCountEquals(3)
        rows[2].assertContentDescriptionEquals("補講、科目、架空夜間科目、時刻未確認、教員、架空教員C、教室、架空教室C")
    }

    @Test
    fun identicalDoubleLessonsStaySeparateForEachClass() {
        val classes = listOf("1_1", "1_CN")
        val lessons = classes.flatMap { name ->
            (1..2).map { timetable.lessons.first().copy(className = name, period = it) }
        }
        show(today(timetable.copy(lessons = lessons), changes = null, classes = classes))
        compose.onNodeWithText("時間割変更の解析結果がありません。").performScrollTo().assertIsDisplayed()
        val rows = compose.onAllNodesWithTag("home-lesson-row")
        rows.assertCountEquals(2)
        for ((index, name) in classes.withIndex()) {
            compose.onNodeWithText(name.replace('_', '-')).performScrollTo().assertIsDisplayed()
            rows[index].performScrollTo().assertContentDescriptionEquals(
                "科目、架空科目A、時刻、08:50〜10:20、教員、架空教員A、教室、架空教室A、授業中",
            ).performClick()
            val selected = (selections[index] as HomeSchedule.Selection.Lesson).selection
            assertEquals(name, selected.lesson.className)
            assertEquals(1 to 2, selected.startPeriod to selected.endPeriod)
        }
    }

    @Test
    fun cancelledAndMakeupLessonsAreLabelled() {
        show(today(timetable, changes("休講")))
        compose.onNodeWithText("休講", useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodesWithText("架空科目B", useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithTag("home-lesson-row")[1].performClick()
        assertTrue(selections.single() is HomeSchedule.Selection.Change)
        state = today(timetable, changes("補講"))
        compose.onNodeWithText("補講", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("架空教員C・架空教室C", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun loadingFailureAndMissingClassHaveTheirOwnRows() {
        show(today(materials = ScheduleLoadState.loading))
        compose.onNodeWithText("読み込み中⋯").assertIsDisplayed()
        compose.onAllNodesWithText("授業はありません。").assertCountEquals(0)
        state = today(materials = ScheduleLoadState.failed)
        compose.onNodeWithText("再試行").performClick()
        state = today(classes = emptyList())
        compose.onNodeWithText("クラスを選択").performClick()
        compose.onNodeWithTag("home-open-timetable").performClick()
        assertEquals(listOf("retry", "class", "timetable"), calls)
    }

    @Test
    fun makeUpDayDistinguishesUnregisteredLessonsFromAnEmptyDay() {
        val event = PDFSchoolEvent(
            "2032-04-05", "全クラス", "架空補講日", page = 0, apiTag = "補講日",
            classification = PDFEventClassification(PDFEventClassification.EventType.supplementary),
        )
        val makeUp = events.copy(events = listOf(event))
        show(today(timetable, events = makeUp))
        compose.onNodeWithText("補講の登録はありません。").assertIsDisplayed()
        compose.onAllNodesWithText("授業はありません。").assertCountEquals(0)
        compose.onAllNodesWithTag("home-lesson-row").assertCountEquals(0)

        state = today(timetable, changes("補講"), makeUp)
        compose.onAllNodesWithText("補講の登録はありません。").assertCountEquals(0)
        compose.onAllNodesWithTag("home-lesson-row").assertCountEquals(1)
        val block = state.home.groups.single().blocks.single()
        assertEquals(3 to 3, block.startPeriod to block.endPeriod)
        compose.onNodeWithText("架空科目C", useUnmergedTree = true).assertIsDisplayed()

        state = today(timetable, changes = null, events = makeUp)
        compose.onNodeWithText("時間割変更の解析結果がありません。").assertIsDisplayed()
        compose.onAllNodesWithText("補講の登録はありません。").assertCountEquals(0)
        compose.onAllNodesWithText("授業はありません。").assertCountEquals(0)
    }

    @Test
    fun missingDataIsNotShownAsADayWithoutLessons() {
        show(today(timetable = null, changes = null))
        compose.onNodeWithText("通常時間割の解析結果がありません。").assertIsDisplayed()
        compose.onNodeWithText("時間割変更の解析結果がありません。").assertIsDisplayed()
        compose.onAllNodesWithText("授業はありません。").assertCountEquals(0)

        val saturday = today(timetable, day = monday.plusDays(5))
        state = saturday
        compose.onNodeWithText("授業はありません。").assertIsDisplayed()
        state = saturday.copy(eventsAvailable = false)
        compose.onNodeWithText("学校行事は未取得です。").assertIsDisplayed()
        compose.onAllNodesWithText("授業はありません。").assertCountEquals(0)
    }

    @Test
    fun specialDocumentsThatCannotBeReadKeepTheLessons() {
        val ready = today(timetable)
        show(ready.copy(specials = ready.specials.copy(ready = false, failed = true)))
        compose.onNodeWithText("試験・返却資料を再読み込み").performClick()
        assertEquals(listOf("retrySpecials"), calls)
        compose.onAllNodesWithTag("home-lesson-row").assertCountEquals(2)
    }

    @Test
    fun personalEventsAreShownEvenWithoutSchoolData() {
        val event = PersonalEvent("1", "架空の予定", "架空カレンダー", location = null, span = PersonalEvent.Span.AllDay(monday, monday))
        show(today(materials = ScheduleLoadState.failed).copy(personalEvents = listOf(PersonalEventDay.Item(event, minutes = null))))
        compose.onNodeWithText("架空の予定", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
    }
}
