package jp.n624.takupoke.android.timetable

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import java.io.File
import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.android.shell.AppNavigation
import jp.n624.takupoke.android.shell.ContentView
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.Navigator
import jp.n624.takupoke.android.testing.AppContent
import jp.n624.takupoke.android.testing.SampleData
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.await
import jp.n624.takupoke.android.testing.onMain
import jp.n624.takupoke.android.testing.scrollList
import jp.n624.takupoke.android.testing.shows
import jp.n624.takupoke.android.testing.tap
import jp.n624.takupoke.android.testing.waitUntil
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.mapping.MappingRule
import jp.n624.takupoke.core.mapping.MappingRules
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.materials.MaterialRecord
import jp.n624.takupoke.core.materials.MaterialSource
import jp.n624.takupoke.core.notifications.ScheduleUpdateNotice
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFEventClassification
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.PDFSchoolEvent
import jp.n624.takupoke.core.personal.PersonalEventsState
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.SpecialScheduleRecord
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.timetable.TimetableSchedule
import kotlinx.serialization.json.Json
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

    private var app = TestData()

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

    private fun holidays(days: LongRange): TimetableSources {
        val events = days.map { offset ->
            PDFSchoolEvent(
                monday.plusDays(offset).toString(), "全クラス", "架空休業$offset", 1,
                classification = PDFEventClassification(PDFEventClassification.EventType.noClass), apiTag = "行事（授業なし）",
            )
        }
        val analysis = PDFAnalysis(
            kind = MaterialKind.events, sourceDigest = "fictional", sourceName = "fictional", parsedAt = Instant.EPOCH,
            schoolYear = 2032, lessons = emptyList(), events = events, notices = emptyList(),
        )
        return sources.copy(
            materials = sources.materials.copy(changeAnalysis = null),
            events = EventsSource(load = SourceLoad(ready = true), analysis = analysis),
        )
    }

    @Test
    fun aHolidayOnlyWeekEndsAtItsCards() {
        show(holidays(0L..4L))
        scrollTo("timetable-week-grid")
        fun bottom(tag: String): Float {
            val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
            return node.positionInRoot.y + node.size.height
        }
        assertEquals(bottom("timetable-event-架空休業0"), bottom("timetable-week-grid"), 1f)
    }

    @Test
    fun departingWeekKeepsItsColumnsUntilTheSlideEnds() {
        show(holidays(5L..6L))
        scrollTo("timetable-week-grid")
        compose.onNodeWithTag("timetable-day-${monday.plusDays(6)}").performScrollTo()
        val grid = compose.onNodeWithTag("timetable-week-grid").fetchSemanticsNode()
        val scroll = grid.config[SemanticsProperties.HorizontalScrollAxisRange]
        val released = compose.runOnIdle { scroll.value() }
        assertTrue(released > 0f)

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { state.week = monday.plusWeeks(1) }
            compose.mainClock.advanceTimeBy(64)
            compose.runOnIdle {
                assertEquals(released, scroll.value(), 0f)
                state.week = monday
            }
            compose.mainClock.advanceTimeBy(320)
            compose.runOnIdle {
                assertEquals(released, scroll.value(), 0f)
                state.week = monday.plusWeeks(1)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.runOnIdle { assertEquals(0f, scroll.value(), 0f) }
    }

    @Test
    fun aNewAcademicHalfUpdatesAnOpenWeekAndPicker() {
        val last = LocalDate.of(2026, 9, 30)
        val first = last.plusDays(1)
        val screen = TimetableScreenState(last.minusDays(1))
        screen.week = LocalDate.of(2026, 9, 7)
        screen.pickingWeek = true
        screen.refreshToday(last)
        assertEquals(LocalDate.of(2026, 9, 7), screen.week)
        assertTrue(screen.pickingWeek)
        screen.refreshToday(first)
        assertEquals(first, screen.anchor)
        assertEquals(LocalDate.of(2026, 9, 28), screen.week)
        assertEquals(false, screen.pickingWeek)
        val content = TimetableSources().content(listOf(className), false, true, first)
        assertEquals(LocalDate.of(2027, 3, 29), content.reachableWeeks(screen.anchor).endInclusive)
    }

    @Test
    fun restoredWeekKeepsASelectionOnlyInTheSameHalf() {
        var today = LocalDate.of(2026, 9, 30)
        val visible = mutableStateOf(true)
        lateinit var screen: TimetableScreenState
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            if (visible.value) holder.SaveableStateProvider("week") { screen = TimetableScreenState.remembered { today } }
        }
        val selected = LocalDate.of(2026, 9, 7)
        compose.runOnIdle { screen.week = selected }
        compose.runOnIdle { visible.value = false }
        compose.runOnIdle { visible.value = true }
        compose.runOnIdle {
            assertEquals(selected, screen.week)
            visible.value = false
        }
        compose.runOnIdle {
            today = today.plusDays(1)
            visible.value = true
        }
        compose.runOnIdle {
            assertEquals(today, screen.anchor)
            assertEquals(LocalDate.of(2026, 9, 28), screen.week)
        }
    }

    @Test
    fun savedTabsRestoreTheSelectedWeekInANewProcessUntilThePeriodIsReplaced() = restoreTabs(relaunch = true)

    @Test
    fun savedTabsRestoreTheSelectedWeekInTheSameProcessUntilThePeriodIsReplaced() = restoreTabs(relaunch = false)

    private fun restoreTabs(relaunch: Boolean) {
        val restoration = StateRestorationTester(compose)
        onMain {
            app.data.preferences.setupPresented.value = true
            app.data.preferences.timetableSelectedClasses.value = className
            app.data.enterForeground()
        }
        restoration.setContent {
            AppContent(remember { app.data }) { ContentView(remember { AppNavigation() }) }
        }
        compose.tap("tab-timetable")
        compose.await("timetable-week-calendar")
        val previous = compose.onAllNodesWithTag("timetable-week-previous").fetchSemanticsNodes().isNotEmpty()
        compose.tap(if (previous) "timetable-week-previous" else "timetable-week-next")
        val selected = SampleData.monday.plusWeeks(if (previous) -1L else 1L)
        scrollTo("timetable-week-grid")
        compose.onNodeWithTag("timetable-day-$selected").assertExists()

        assertTrue(app.data.state.value.schoolDataGeneration > 0)
        fun restore() {
            if (relaunch) app = app.relaunched() else onMain { app.data.enterBackground() }
            restoration.emulateSavedInstanceStateRestore()
            onMain { app.data.enterForeground() }
            waitUntil("the timetable files reopen") {
                app.data.state.value.foregroundPeriodVerified && app.data.materials.state.value.ready
            }
        }
        restore()
        compose.tap("tab-timetable")
        scrollTo("timetable-week-grid")
        compose.onNodeWithTag("timetable-day-$selected").assertExists()

        app.data.database.school.write("sample", byteArrayOf(1))
        File(app.context.noBackupFilesDir, "school-data-period.json").writeText(
            Json.encodeToString(SchoolDataPeriod.serializer(), SchoolDataPeriod(SampleData.today.minusMonths(6))),
        )
        restore()
        compose.tap(shows("あとで"))
        compose.tap("tab-timetable")
        scrollTo("timetable-week-grid")
        compose.onNodeWithTag("timetable-day-${SampleData.monday}").assertExists()
    }

    private fun specialSources(kind: SpecialScheduleKind, lessons: List<SpecialScheduleLesson>): TimetableSources {
        val digest = "a".repeat(64)
        val analysis = SpecialScheduleAnalysis(
            kind = kind, sourceDigest = digest, sourceName = "fictional.pdf", parsedAt = Instant.EPOCH, schoolYear = 2032,
            coveredDates = lessons.map { it.date }.distinct(), coveredClasses = listOf(className), periodTimes = emptyMap(), lessons = lessons,
        )
        val record = SpecialScheduleRecord(kind, "fictional.pdf", "fictional.pdf", 10, digest, Instant.EPOCH, analysis)
        return sources.copy(specials = sources.specials.copy(ready = true, records = mapOf(kind to record)))
    }

    @Test
    fun specialNotificationsSkipHiddenSubjectsByPrefixAndMapping() {
        val days = listOf(monday.plusDays(1), monday.plusDays(3), monday.plusDays(8))
        val subjects = listOf("留架空試験A", "架空試験B", "架空試験C")
        val rules = MappingRules(
            listOf(MappingRule(subjects[1], "架空正式試験B", listOf(className), internationalStudent = true)), emptyList(), emptyList(),
        )
        for (kind in SpecialScheduleKind.entries) {
            val lessons = days.zip(subjects) { day, subject ->
                SpecialScheduleLesson(day.toString(), className, 1, 1, 1, "09:00〜09:40", listOf(subject), 1)
            }
            val loaded = specialSources(kind, lessons)
            val digest = loaded.specials.records.getValue(kind).digest
            val update = checkNotNull(ScheduleUpdateNotice(ScheduleUpdateNotice.Kind.valueOf(kind.name).identifier, digest))
            fun open(international: Boolean) {
                val content = TimetableContent(loaded.schedule(true), rules, listOf(className), international, monday)
                state.showUpdate(update, monday, loaded, content, "2032")
            }
            open(false)
            assertEquals(monday.plusWeeks(1), state.week)
            assertEquals(days.last(), state.focus)
            assertEquals(null, state.message)
            open(true)
            assertEquals(days.first(), state.focus)
        }
    }

    @Test
    fun mergedExamDisclosureShowsBothInstructions() {
        val lessons = (1..2).map { period ->
            SpecialScheduleLesson(
                monday.toString(), className, period, period, period, if (period == 1) "09:00〜09:40" else "09:50〜10:30",
                listOf("架空試験", "架空教員", "架空教室", "架空持ち物$period"), 1,
            )
        }
        show(specialSources(SpecialScheduleKind.exam, lessons))
        scrollTo("timetable-week-grid")
        compose.onNodeWithTag("timetable-card-$monday-1").performScrollTo().performClick()
        compose.onNodeWithText("元のセルの記載").performScrollTo().performClick()
        for (lesson in lessons) {
            compose.onNodeWithText(lesson.lines.last(), substring = true).performScrollTo().assertIsDisplayed()
        }
    }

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
    fun weekendTodayRequestKeepsNormalModeAndOpensTheContainingWeek() {
        val sunday = monday.plusDays(6)
        val weekend = TimetableScreenState(sunday)
        val withWeekend = sources.copy(events = holidays(5L..6L).events)
        settings.includesChanges.value = false
        compose.setContent {
            AppContent(app.data) {
                CompositionLocalProvider(LocalNavigator provides Navigator()) {
                    TimetableScreen(withWeekend, settings, PersonalEventsState(), destinations, { sunday }, weekend, todayRequested = true)
                }
            }
        }
        compose.onNodeWithTag("timetable-layer-changes").assertIsNotSelected()
        compose.onNodeWithTag("timetable-week-calendar").assertContentDescriptionEquals("4月12日から4月18日")
        scrollTo("timetable-week-grid")
        compose.onNodeWithTag("timetable-day-2032-04-12").assertExists()
        compose.onNodeWithTag("timetable-day-2032-04-18").assertExists()
        assertEquals(monday, weekend.week)
        assertEquals(false, settings.includesChanges.value)
    }

    @Test
    fun weekAndModeControlsUseTheCurrentWording() {
        show()
        for (text in listOf("表示クラス", "週の時間割", "前週", "翌週")) {
            compose.onNodeWithText(text).performScrollTo().assertIsDisplayed()
        }
        val changes = compose.onNode(hasTestTag("timetable-layer-changes") and hasText("変更"))
        changes.assertIsSelected().performClick().assertIsNotSelected()
        for (text in listOf("前の週", "次の週", "変更を反映")) compose.onNodeWithText(text).assertDoesNotExist()
    }

    @Test
    fun separatePeriodsStaySeparateInTheDetail() = checkPeriod("1,3", "1・3限", listOf(1, 3))

    @Test
    fun unsupportedPeriodKeepsItsRawText() = checkPeriod("1,?", "1,?", null)

    @Test
    fun blankPeriodIsUnrecorded() = checkPeriod("", "記載なし", null)

    private fun checkPeriod(raw: String, label: String, periods: List<Int>?) {
        val analysis = checkNotNull(sources.materials.changeAnalysis)
        val change = analysis.records.single().copy(period = raw)
        show(sources.copy(materials = sources.materials.copy(changeAnalysis = analysis.copy(records = listOf(change)))))
        compose.scrollList("timetable-list", hasTestTag("change-range-all"))
        compose.onNodeWithTag("change-range-all").performClick().assertIsSelected()
        assertEquals("全件", settings.changeRange.value)
        compose.scrollList("timetable-list", hasTestTag("change-list-row"))
        compose.onAllNodesWithTag("change-list-row").assertCountEquals(1)
        if (periods == null) compose.onNodeWithText("時間割・ホームに未反映").assertExists()
        compose.onNodeWithTag("change-list-row").performClick()
        compose.onNode(hasText("時限") and hasText(label)).performScrollTo().assertIsDisplayed()
        val selection = (state.detail as TimetableDetail.Change).selection
        assertEquals(raw, selection.change.period)
        assertEquals(periods, selection.change.detailPeriods)
        val expected = if (periods == null) emptyList() else listOf(lesson(1, "架空科目A"), lesson(3, "架空科目B"))
        assertEquals(expected, selection.baseLessons)
        assertTrue(selection.baseSpecialLessons.isEmpty())
        assertTrue(selection.relatedChanges.isEmpty())
        val warning = compose.onNodeWithText("対象時限を特定できないため、時間割とホームには反映していません。")
        if (periods == null) warning.performScrollTo().assertIsDisplayed() else warning.assertDoesNotExist()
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
