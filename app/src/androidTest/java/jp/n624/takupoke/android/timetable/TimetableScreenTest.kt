package jp.n624.takupoke.android.timetable

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DarkMode
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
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
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import androidx.window.layout.WindowInfoTrackerDecorator
import androidx.window.layout.WindowLayoutInfo
import java.io.File
import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.android.home.HomeDocumentActions
import jp.n624.takupoke.android.home.HomeView
import jp.n624.takupoke.android.shell.AppNavigation
import jp.n624.takupoke.android.shell.ContentView
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.Navigator
import jp.n624.takupoke.android.testing.AppContent
import jp.n624.takupoke.android.testing.SampleData
import jp.n624.takupoke.android.testing.ScreenSize
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.await
import jp.n624.takupoke.android.testing.onMain
import jp.n624.takupoke.android.testing.scrollList
import jp.n624.takupoke.android.testing.shows
import jp.n624.takupoke.android.testing.tap
import jp.n624.takupoke.android.testing.waitUntil
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeTimestamp
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.common.write
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.mapping.MappingModel
import jp.n624.takupoke.core.mapping.MappingRule
import jp.n624.takupoke.core.mapping.MappingRules
import jp.n624.takupoke.core.mapping.SavedMapping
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
import kotlinx.coroutines.flow.MutableStateFlow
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

    /** The neighbouring weeks are laid out too, so only the shown week counts. */
    private fun periods(period: Int) = compose.onAllNodes(
        hasTestTag("timetable-period-$period") and hasAnyAncestor(hasTestTag("timetable-week-grid")), useUnmergedTree = true,
    )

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
    fun lateMakeupAddsExactlyTwoRowsOnlyToItsOwnWeek() {
        val original = checkNotNull(sources.materials.changeAnalysis)
        val late = original.records.single().copy(period = "9,10", beforeSubject = "", afterSubject = "架空夜間科目", note = "補講")
        show(sources.copy(materials = sources.materials.copy(changeAnalysis = original.copy(records = listOf(late)))))
        fun checkWeek(day: LocalDate, last: Int) {
            scrollTo("timetable-week-grid")
            for (period in 1..12) {
                val count = if (period <= last) 1 else 0
                periods(period).assertCountEquals(count)
                val cards = if (period in listOf(1, 3) || period == 9 && last == 10) 1 else 0
                compose.onAllNodesWithTag("timetable-card-$day-$period").assertCountEquals(cards)
            }
            if (last == 10) {
                val group = className.replace('_', '-')
                compose.onNodeWithTag("timetable-card-$day-9").assertContentDescriptionEquals(
                    "4月12日、$group、9限から10限、補講、科目、架空夜間科目、時刻未確認、教員、架空教員C、教室、架空教室C",
                )
            }
        }
        checkWeek(monday, 10)
        scrollTo("timetable-week-next")
        compose.onNodeWithTag("timetable-week-next").performClick()
        checkWeek(monday.plusWeeks(1), 8)
        scrollTo("timetable-week-previous")
        compose.onNodeWithTag("timetable-week-previous").performClick()
        checkWeek(monday, 10)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun wideWindowsShowTheLessonBesideTheWeekAndNarrowWindowsUseASheet() {
        val size = mutableStateOf(DpSize(390.dp, 844.dp))
        compose.setContent {
            ScreenSize(size.value) {
                AppContent(app.data) {
                    CompositionLocalProvider(LocalNavigator provides Navigator()) {
                        TimetableScreen(sources, settings, PersonalEventsState(), destinations, { monday }, state)
                    }
                }
            }
        }
        for ((width, height, pane) in listOf(
            Triple(390, 844, false), Triple(700, 980, true), Triple(820, 1180, true),
            Triple(1180, 820, true), Triple(600, 800, false), Triple(400, 844, false),
        )) {
            size.value = DpSize(width.dp, height.dp)
            scrollTo("timetable-week-grid")
            compose.onAllNodesWithTag("timetable-side-pane").assertCountEquals(if (pane) 1 else 0)
            compose.onNodeWithTag("timetable-card-$monday-1").performClick()
            compose.onNodeWithTag("timetable-detail").assertIsDisplayed()
            if (pane) {
                val list = compose.onNodeWithTag("timetable-list").fetchSemanticsNode()
                val side = compose.onNodeWithTag("timetable-side-pane").fetchSemanticsNode()
                val detail = compose.onNodeWithTag("timetable-detail").fetchSemanticsNode()
                assertEquals(list.boundsInRoot.right, side.boundsInRoot.left, 1f)
                assertTrue(detail.boundsInRoot.left >= side.boundsInRoot.left)
                assertTrue(detail.boundsInRoot.right <= side.boundsInRoot.right)
            }
            compose.onNodeWithTag("timetable-detail-close").performClick()
            compose.onNodeWithTag("timetable-detail").assertDoesNotExist()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun enlargedWeekAndHolidayCardsGrowAndRestoreTheirOriginalSize() {
        val scale = mutableStateOf(1f)
        val dark = mutableStateOf(false)
        val shown = mutableStateOf(sources)
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.DarkMode(dark.value)) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(scale.value)) {
                    AppContent(app.data) {
                        CompositionLocalProvider(LocalNavigator provides Navigator()) {
                            TimetableScreen(shown.value, settings, PersonalEventsState(), destinations, { monday }, state)
                        }
                    }
                }
            }
        }
        fun size(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().size
        for (holiday in listOf(false, true)) {
            shown.value = if (holiday) holidays(0L..4L) else sources
            scrollTo("timetable-week-grid")
            val card = if (holiday) "timetable-event-架空休業0" else "timetable-card-$monday-1"
            val tags = listOf("timetable-day-$monday", card, "timetable-week-grid")
            val initial = tags.map(::size)
            dark.value = true
            scale.value = 2f
            val enlarged = tags.map(::size)
            assertTrue(enlarged[0].width > initial[0].width)
            assertTrue(enlarged[1].width > initial[1].width)
            assertTrue(enlarged[1].height > initial[1].height)
            assertTrue(enlarged[2].height > initial[2].height)
            for (period in 1..8) {
                periods(period).assertCountEquals(if (holiday) 0 else 1)
            }
            scale.value = 1f
            dark.value = false
            assertEquals(initial, tags.map(::size))
        }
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

    @Test fun calendarAndConsecutivePullsMoveExactlyOneWeekEach() {
        val start = monday.plusWeeks(4)
        state.week = start
        show()
        val calendar = compose.onNodeWithTag("timetable-week-calendar")
        scrollTo("timetable-week-calendar")
        calendar.assertContentDescriptionEquals("5月10日から5月16日").performClick()
        compose.onNodeWithTag("timetable-week-picker-confirm").assertIsEnabled()
        compose.onNodeWithText("キャンセル").performClick()
        assertEquals(start, state.week)
        compose.onNodeWithTag("timetable-week-next").performClick()
        calendar.assertContentDescriptionEquals("5月17日から5月23日")
        compose.onNodeWithTag("timetable-week-previous").performClick()
        scrollTo("timetable-week-grid")
        val grid = compose.onNodeWithTag("timetable-week-grid")
        grid.performTouchInput { swipe(centerLeft, centerLeft + Offset(width * 0.05f, 0f), 200) }
        assertEquals(start, state.week)
        // During a slide only part of the incoming grid is visible. Start on that part, but
        // drag the same distance across the viewport even when the grid is clipped.
        val distance = grid.fetchSemanticsNode().size.width * .8f
        compose.mainClock.autoAdvance = false
        try {
            for (step in 1..3) {
                grid.performTouchInput {
                    val from = Offset(width * .1f, 40f)
                    swipe(from, from + Offset(distance, 0f), 110)
                }
                compose.mainClock.advanceTimeBy(96)
                assertEquals(start.minusWeeks(step.toLong()), state.week)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        assertEquals(start.minusWeeks(3), state.week)
        val scroll = grid.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        grid.performSemanticsAction(SemanticsActions.ScrollBy) { it(scroll.maxValue(), 0f) }
        grid.performTouchInput { swipe(Offset(width * .9f, 40f), Offset(width * .1f, 40f), 200) }
        compose.waitForIdle()
        assertEquals(start.minusWeeks(2), state.week)
        scrollTo("timetable-week-calendar")
        calendar.assertContentDescriptionEquals("4月26日から5月2日")
    }

    @Test fun coverageRequiresBothSchoolYearsEvenWhenSundayAloneIsMissing() {
        val day = LocalDate.of(2029, 3, 30)
        val screen = TimetableScreenState(day)
        val years = mutableStateOf(setOf(2028))
        compose.setContent {
            AppContent(app.data) {
                CompositionLocalProvider(LocalNavigator provides Navigator()) {
                    val events = EventsSource(load = SourceLoad(ready = true), savedYears = years.value)
                    TimetableScreen(sources.copy(events = events), settings, PersonalEventsState(), destinations, { day }, screen)
                }
            }
        }
        scrollTo("timetable-week-calendar")
        compose.onNodeWithTag("timetable-week-calendar").assertContentDescriptionEquals("3月26日から4月1日")
        scrollTo("timetable-week-notice-disclosure")
        compose.onNodeWithTag("timetable-week-notice-disclosure").performClick()
        val warning = compose.onNodeWithTag("timetable-warning-events-coverage")
        for (saved in listOf(setOf(2028), setOf(2029), setOf(2028, 2029))) {
            compose.runOnIdle { years.value = saved }
            val missing = (0L..6L).map { day.minusDays(4).plusDays(it) }.filter { it.schoolYear !in saved }
            if (missing.isEmpty()) {
                warning.assertDoesNotExist()
            } else {
                warning.assertExists()
                compose.onNode(hasText(JapaneseDateDisplay.dateList(missing)) and hasAnyAncestor(hasTestTag("timetable-warning-events-coverage")))
                    .performScrollTo().assertIsDisplayed()
            }
        }
    }

    @Test fun smallAndNearLimitMappingsResolveInTheDisplayedWeek() {
        val current = mutableStateOf(sources)
        show { current.value }
        for (size in listOf(25, 9991)) {
            val fixture = MappingRules(List(size) { index ->
                MappingRule(if (index == size - 1) "架空科目A" else "略号$index", "架空正式科目$index")
            }, emptyList(), emptyList())
            val saved = SavedMapping(
                SampleData.revision("rules$size"), "v1", 2, "tag", "a".repeat(64), "2032-04-01T00:00:00Z", Instant.EPOCH, fixture,
            )
            val store = app.data.database.school
            store.write("mapping/saved", SavedMapping.serializer(), saved)
            val model = MappingModel(store, app.data.scope, app.network)
            onMain { model.loadIfNeeded() }
            waitUntil("saved rules loaded") { model.state.value.ready }
            val loaded = checkNotNull(model.current)
            assertEquals(saved, loaded)
            val rules = loaded.rules
            fun checkMemory() {
                val heap = Runtime.getRuntime()
                val used = heap.totalMemory() - heap.freeMemory()
                assertTrue("Heap after $size rules: $used", used in 1L until heap.maxMemory())
                assertTrue(android.os.Debug.getPss() > 0)
            }
            checkMemory()
            repeat(5) { batch ->
                repeat(40) { offset ->
                    val index = size - 1 - (batch * 40 + offset) % size
                    assertEquals("架空正式科目$index", rules.applying(TimetableLessonNames(
                        rules.subjects[index].alias, "", "",
                    ), className).subjectFullName)
                }
            }
            compose.runOnIdle { current.value = sources.copy(mapping = loaded) }
            scrollTo("timetable-week-grid")
            compose.onNodeWithTag("timetable-card-$monday-1").performClick()
            compose.onNode(hasText("科目") and hasText("架空正式科目${size - 1}")).performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("timetable-detail-close").performClick()
            checkMemory()
        }
    }

    private fun homeAndWeek(input: () -> TimetableSources): () -> Unit {
        val home = mutableStateOf(true)
        onMain { app.data.preferences.timetableSelectedClasses.value = className }
        compose.setContent {
            AppContent(app.data) {
                CompositionLocalProvider(LocalNavigator provides Navigator()) {
                    if (home.value) {
                        HomeView(input(), HomeDocumentActions({}, {}, {}), null, { home.value = false }, {})
                    } else {
                        // Home opens today's week even on weekends, when the tab defaults to next week.
                        TimetableScreen(input(), settings, PersonalEventsState(), destinations, { SampleData.today }, todayRequested = true)
                    }
                }
            }
        }
        return { compose.runOnIdle { home.value = false } }
    }

    private fun currentSources(): TimetableSources {
        val day = SampleData.today
        val pdf = checkNotNull(sources.timetable).copy(
            schoolYear = day.schoolYear, term = if (SchoolDataPeriod.current().half == 1) "前期" else "後期",
            lessons = listOf(lesson(1, "架空科目A").copy(weekday = day.dayOfWeek.value)),
        )
        return sources.copy(
            materials = MaterialLibraryState(pdfAnalyses = mapOf(MaterialKind.timetable.rawValue to pdf)),
            specials = sources.specials.copy(ready = true),
            events = EventsSource(SourceLoad(ready = true), savedYears = setOf(day.schoolYear)),
        )
    }

    @Test fun homeAndWeekKeepDetailsDuringChecksAndCloseOnlyOnSavedReplacement() {
        val input = mutableStateOf(currentSources())
        val week = homeAndWeek { input.value }
        val detail = compose.onNodeWithTag("timetable-detail")
        fun replace(subject: String, nextName: String) {
            detail.assertIsDisplayed()
            compose.onNode(hasText("科目") and hasText(subject)).performScrollTo().assertIsDisplayed()
            val saved = input.value
            compose.runOnIdle { input.value = saved.copy(materialsLoad = SourceLoad(ready = true, busy = true)) }
            detail.assertIsDisplayed()
            compose.runOnIdle { input.value = saved }
            detail.assertIsDisplayed()
            val pdf = checkNotNull(saved.timetable)
            val changed = pdf.copy(
                sourceDigest = nextName,
                lessons = listOf(pdf.lessons.single().copy(names = TimetableLessonNames(nextName, "架空教員A", "架空教室A"))),
            )
            compose.runOnIdle {
                input.value = saved.copy(materials = saved.materials.copy(pdfAnalyses = mapOf(MaterialKind.timetable.rawValue to changed)))
            }
            detail.assertDoesNotExist()
            compose.await(shows(nextName))
        }
        compose.onNodeWithText("学校行事は未取得です。").assertDoesNotExist()
        compose.tap("home-lesson-row")
        replace("架空科目A", "架空科目B")
        compose.runOnIdle { input.value = input.value.copy(events = input.value.events.copy(savedYears = emptySet())) }
        compose.onNodeWithText("学校行事は未取得です。").performScrollTo().assertIsDisplayed()
        week()
        scrollTo("timetable-week-grid")
        compose.onNodeWithTag("timetable-card-${SampleData.today}-1").performClick()
        replace("架空科目B", "架空科目C")
    }

    private fun roomChangeSources(kind: String?): TimetableSources {
        val before = currentSources()
        val change = ScheduleChange(
            SampleData.today.toString(), className, "1", "", "架空科目A", "架空教員A", "架空移動先B",
            "", "", "", changeKind = kind, reason = "架空点検", updated = ChangeTimestamp("2032/04/02 08:05", true),
        )
        return before.copy(materials = before.materials.copy(changeAnalysis = sources.changes!!.copy(
            defaultYear = SampleData.today.schoolYear, records = listOf(change),
        )))
    }

    @Test fun roomChangeHasBothRoomsReasonAndTimestampFromAllThreeRoutes() {
        val input = roomChangeSources(null)
        val week = homeAndWeek { input }
        val rooms = mutableListOf<Pair<List<String>?, String?>>()
        fun inspect(tag: String, label: SemanticsMatcher = shows("架空移動先B")) {
            compose.onNodeWithTag(tag).assert(label).performClick()
            compose.onNode(hasText("変更理由") and hasText("架空点検")).performScrollTo().assertIsDisplayed()
            compose.onNode(hasText("この変更の更新日時") and hasText("2032年4月2日 08:05")).performScrollTo().assertIsDisplayed()
            val room = compose.onNodeWithTag("change-detail-room").performScrollTo().assertIsDisplayed().fetchSemanticsNode().config
            rooms += room.getOrNull(SemanticsProperties.ContentDescription) to room.getOrNull(SemanticsProperties.StateDescription)
            compose.onNodeWithTag("timetable-detail-close").performClick()
        }
        inspect("home-lesson-row")
        week()
        scrollTo("timetable-week-grid")
        checkSingleLesson()
        inspect("timetable-card-${SampleData.today}-1")
        scrollTo("change-list-row")
        inspect("change-list-row", hasText("変更　架空科目A"))
        assertEquals(List(3) { listOf("教室、変更前、架空教室A、変更後、架空移動先B") to "変更前は通常時間割から補完" }, rooms)
    }

    @Test fun explicitRoomChangeAlsoNamesTheDestinationInTheList() {
        val input = roomChangeSources("教室変更")
        val week = homeAndWeek { input }
        week()
        scrollTo("timetable-week-grid")
        checkSingleLesson()
        compose.onNodeWithTag("timetable-card-${SampleData.today}-1").assert(shows("架空移動先B"))
        scrollTo("change-list-row")
        compose.onNodeWithTag("change-list-row").assert(hasText("教室変更　架空科目A　教室：架空移動先B")).performClick()
        compose.onNodeWithTag("change-detail-room").performScrollTo().assertIsDisplayed()
            .assert(hasText("変更後の教室") and hasText("架空移動先B"))
    }

    private fun checkSingleLesson() {
        for (period in 1..12) periods(period).assertCountEquals(if (period <= 8) 1 else 0)
        val cards = SemanticsMatcher("lesson card") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("timetable-card-") == true
        }
        compose.onAllNodes(cards and hasAnyAncestor(hasTestTag("timetable-week-grid"))).assertCountEquals(1)
    }

    @OptIn(ExperimentalTestApi::class)
    @Suppress("RestrictedApi", "INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
    @Test fun activeHingesMoveThePaneAndItsControlsAndFlattenAgain() {
        val size = mutableStateOf(DpSize(1180.dp, 820.dp))
        val info = MutableStateFlow(WindowLayoutInfo(emptyList()))
        val origin = android.graphics.Rect()
        fun fold(vertical: Boolean) {
            val rect = android.graphics.Rect(origin)
            if (vertical) {
                rect.left = origin.centerX() - 4
                rect.right = origin.centerX() + 4
            } else {
                rect.top = origin.centerY() - 4
                rect.bottom = origin.centerY() + 4
            }
            val hinge = object : FoldingFeature {
                override val bounds = rect
                override val isSeparating = true
                override val state = FoldingFeature.State.HALF_OPENED
                override val occlusionType = FoldingFeature.OcclusionType.FULL
                override val orientation = if (vertical) FoldingFeature.Orientation.VERTICAL else FoldingFeature.Orientation.HORIZONTAL
            }
            info.value = WindowLayoutInfo(listOf(hinge))
        }
        WindowInfoTracker.overrideDecorator(object : WindowInfoTrackerDecorator {
            override fun decorate(tracker: WindowInfoTracker): WindowInfoTracker = object : WindowInfoTracker by tracker {
                override fun windowLayoutInfo(activity: android.app.Activity) = info
            }
        })
        try {
            compose.setContent {
                ScreenSize(size.value) {
                    AppContent(app.data) {
                        CompositionLocalProvider(LocalNavigator provides Navigator()) {
                            Box(Modifier.fillMaxSize().testTag("fold-host").onGloballyPositioned {
                                val p = it.positionInWindow()
                                origin.set(p.x.toInt(), p.y.toInt(), p.x.toInt() + it.size.width, p.y.toInt() + it.size.height)
                            }) {
                                TimetableScreen(sources, settings, PersonalEventsState(), destinations, { monday }, state)
                            }
                        }
                    }
                }
            }
            fun frame(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
            val pane = "timetable-side-pane"
            val flat = frame(pane)
            val left = frame("fold-host").left
            compose.runOnIdle { fold(true) }
            val book = frame(pane)
            assertEquals(left + origin.width() / 2f + 4f, book.left, 2f)
            assertEquals(left + origin.width() / 2f - 4f, frame("timetable-list").right, 2f)
            scrollTo("timetable-week-grid")
            compose.onNodeWithTag("timetable-card-$monday-1").performClick()
            assertTrue(frame("timetable-detail").left >= book.left)
            compose.onNodeWithTag("timetable-detail-close").performClick()
            compose.runOnIdle { info.value = WindowLayoutInfo(emptyList()) }
            assertEquals(flat.left, frame(pane).left, 1f)
            compose.runOnIdle { size.value = DpSize(820.dp, 1180.dp) }
            val top = frame("fold-host").top
            compose.runOnIdle { fold(false) }
            val lower = frame(pane)
            assertEquals(top + origin.height() / 2f + 4f, lower.top, 2f)
            scrollTo("timetable-week-grid")
            assertTrue(frame("timetable-week-grid").bottom <= lower.top - 7f)
            for (tag in listOf("timetable-class-selection", "timetable-week-calendar")) {
                assertTrue(frame(tag).top >= lower.top)
            }
            compose.onNodeWithTag("timetable-week-next").performClick()
            assertEquals(monday.plusWeeks(1), state.week)
            compose.onNodeWithTag("timetable-week-calendar").assertContentDescriptionEquals("4月19日から4月25日")
            compose.runOnIdle { info.value = WindowLayoutInfo(emptyList()) }
            assertTrue(frame("timetable-week-calendar").right <= frame(pane).left)
            assertEquals(monday.plusWeeks(1), state.week)
        } finally {
            WindowInfoTracker.reset()
        }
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
