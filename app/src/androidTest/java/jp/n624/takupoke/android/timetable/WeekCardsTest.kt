package jp.n624.takupoke.android.timetable

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.android.settings.ClassSelection
import jp.n624.takupoke.android.shell.NavigationHost
import jp.n624.takupoke.android.shell.Navigator
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.pdf.*
import jp.n624.takupoke.core.personal.PersonalEventsState
import jp.n624.takupoke.core.special.*
import jp.n624.takupoke.core.times.SavedTimetableTimes
import jp.n624.takupoke.core.times.TimetableTimes
import jp.n624.takupoke.core.timetable.ArtElective
import jp.n624.takupoke.core.timetable.ChangeRange
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class WeekCardsTest {
    @get:Rule val compose = createComposeRule()
    private val language = L10n.language
    private val app = TestData()
    private val monday = LocalDate.of(2032, 4, 12)
    private val settings = TimetableSettings(app.data.preferences).apply { selectedClasses.value = "3_IT" }
    private val state = TimetableScreenState(monday)
    private val scale = mutableStateOf(1f)
    private var factor = 0f
    private val shown = mutableStateOf(TimetableSources())
    private val grid = "timetable-week-grid"
    private val notices = "timetable-week-notice-disclosure"
    private val cards = SemanticsMatcher("lesson cards") {
        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("timetable-card-") == true
    }
    private val periods = (1..8).map {
        val hour = (it + 7).toString().padStart(2, '0')
        TimetableTimes.Period(it, "$hour:00", "$hour:45")
    }

    @After fun close() {
        app.close()
        L10n.language = language
    }

    private fun day(index: Int) = monday.plusDays(index.toLong())
    private fun lesson(period: Int, subject: String, weekday: Int = 1) =
        PDFLesson("3_IT", weekday, period, TimetableLessonNames(subject, "架空担当", "架空室"), "", 1)
    private fun event(index: Int, tag: String, weekday: Int? = null) = PDFSchoolEvent(
        day(index).toString(), "全クラス", "架空${tag.substringBefore('（')}$index", 1, apiTag = tag,
        classification = when {
            weekday != null -> PDFEventClassification(PDFEventClassification.EventType.weekdayOverride, weekday)
            tag == "行事（授業なし）" -> PDFEventClassification(PDFEventClassification.EventType.noClass)
            else -> PDFEventClassification(PDFEventClassification.EventType.special)
        },
    )

    private fun sources(
        lessons: List<PDFLesson>, events: List<PDFSchoolEvent> = emptyList(),
        changes: List<ScheduleChange> = emptyList(), exams: Map<SpecialScheduleKind, Int> = emptyMap(),
    ): TimetableSources {
        val pdf = PDFAnalysis(kind = MaterialKind.timetable, sourceDigest = "example", sourceName = "example.pdf",
            parsedAt = Instant.EPOCH, schoolYear = 2032, term = "前期", lessons = lessons, events = emptyList(), notices = emptyList())
        val records = exams.mapValues { (kind, index) ->
            val date = day(index).toString()
            val name = if (kind == SpecialScheduleKind.exam) "架空試験" else "架空返却"
            val rows = (1..2).map {
                SpecialScheduleLesson(date, "3_IT", it, it, it, if (it == 1) "08:00〜08:45" else "09:00〜09:45",
                    listOf(name, "架空担当", "架空室"), 1)
            }
            val analysis = SpecialScheduleAnalysis(kind = kind, sourceDigest = "a".repeat(64), sourceName = "example.pdf",
                parsedAt = Instant.EPOCH, schoolYear = 2032, coveredDates = listOf(date), coveredClasses = listOf("3_IT"),
                periodTimes = mapOf(1 to "08:00〜08:45", 2 to "09:00〜09:45"), lessons = rows)
            SpecialScheduleRecord(kind, "example.pdf", "example.pdf", 10, "a".repeat(64), Instant.EPOCH, analysis)
        }
        val files = records.mapValues { (kind, record) ->
            SpecialScheduleSource(kind, record.originalName, record.storedName, 10, record.digest, Instant.EPOCH)
        }
        return TimetableSources(
            materials = MaterialLibraryState(pdfAnalyses = mapOf(MaterialKind.timetable.rawValue to pdf),
                changeAnalysis = ChangeAnalysis(sourceDigest = "example", sourceName = "example.xlsx", parsedAt = Instant.EPOCH, records = changes)),
            materialsLoad = SourceLoad(ready = true),
            events = EventsSource(SourceLoad(ready = true), pdf.copy(kind = MaterialKind.events, events = events, lessons = emptyList()), setOf(2032)),
            specials = SpecialScheduleAvailability(true, false, false, files, records),
            times = SavedTimetableTimes("sample", Instant.EPOCH,
                TimetableTimes(1, (0..6).map { TimetableTimes.Day(day(it).toString(), periods) }).validated()),
        )
    }

    private fun show(value: TimetableSources) {
        L10n.language = AppLanguage.JAPANESE
        shown.value = value
        val navigator = Navigator()
        val actions = WeekActions { navigator.push("class") { ClassSelection(setupMode = false) } }
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(scale.value)) {
                factor = with(LocalDensity.current) { maxOf(1f, 11.sp.toDp().value / 11) }
                AppContent(app.data) {
                    NavigationHost(navigator) {
                        TimetableScreen(shown.value, settings, PersonalEventsState(), actions, { monday }, state)
                    }
                }
            }
        }
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun reveal(tag: String) {
        compose.scrollList("timetable-list", hasTestTag(tag))
    }
    private fun header(index: Int) = node("timetable-day-${day(index)}").fetchSemanticsNode()
    private fun card(subject: String) = compose.onNode(cards and hasContentDescription("科目、$subject、", substring = true))
    // The labels are intentionally silent in the merged tree. Measure each line before clipping.
    private fun checkLines(subject: String) {
        // The neighbouring weeks are hidden only in the merged tree.
        val inWeek = SemanticsMatcher("card of the shown week") { node ->
            val tag = node.config.getOrNull(SemanticsProperties.TestTag).orEmpty()
            (0..6).any { tag.startsWith("timetable-card-${state.week.plusDays(it.toLong())}-") }
        }
        val match = inWeek and hasContentDescription("科目、$subject、", substring = true)
        val box = compose.onNode(match, useUnmergedTree = true).fetchSemanticsNode()
        val inset = with(compose.density) { 2.dp.toPx() } - 1
        assertTrue(subject, box.children.isNotEmpty())
        for (line in box.children) {
            val offset = line.positionInRoot - box.positionInRoot
            assertTrue(subject, line.size.width > 0 && line.size.height > 0)
            assertTrue(subject, offset.x >= inset && offset.y >= inset)
            assertTrue(subject, offset.x + line.size.width <= box.size.width - inset)
            assertTrue(subject, offset.y + line.size.height <= box.size.height - inset)
        }
    }

    private fun rows(count: Int, lessons: Int) {
        reveal(grid)
        compose.onAllNodes(cards).assertCountEquals(lessons)
        for (p in 1..12) compose.onAllNodesWithTag("timetable-period-$p").assertCountEquals(if (p <= count) 1 else 0)
    }

    @Test fun changingArtUpdatesTheWeekDetailsAndChangeList() {
        settings.selectedClasses.value = "1_1"
        val shared = PDFLesson("1_1", 1, 1, TimetableLessonNames("芸術", "架空甲・架空乙・架空丙", "a・b・c"), "", 1)
        val music = ScheduleChange(monday.toString(), "1_1", "2", "", "芸術（音楽）", "", "", "補講", "", "")
        val data = sources(listOf(shared), changes = listOf(music, music.copy(className = "1_IT")))
        show(data)
        rows(8, 2)
        card("芸術（音楽・美術・書道）").assertExists()
        compose.runOnIdle { settings.art.value = "美術" }
        rows(8, 1)
        card("芸術（音楽・美術・書道）").assertDoesNotExist()
        card("芸術（美術）").assert(hasContentDescription("教員、架空乙、教室、b", substring = true)).performClick()
        compose.await("timetable-detail")
        val detail = hasAnyAncestor(hasTestTag("timetable-detail"))
        for (value in listOf("芸術（美術）", "架空乙", "b")) compose.onNode(detail and hasText(value)).assertExists()
        compose.runOnIdle { settings.art.value = "" }
        node("timetable-detail").assertDoesNotExist()
        rows(8, 2)

        val content = data.content(listOf("1_1"), false, true, monday, ArtElective.art)
        val list = TimetableChangeList(content, listOf("1_1", "1_IT"), ChangeRange.all, monday)
        assertEquals("1_IT", list.rows.single().group.single().displayClassName)
    }

    @Test fun consecutiveCardsAcrossAllSourcesExposeTheirFullDescriptions() {
        val makeup = ScheduleChange(day(5).toString(), "3_IT", "1,2", "", "架空補講", "架空担当", "架空室", "補講", "", "")
        show(sources((1..2).map { lesson(it, "架空通常") },
            listOf(event(1, "テスト"), event(2, "テスト返却"), event(6, "行事（授業なし）")),
            listOf(makeup), mapOf(SpecialScheduleKind.exam to 1, SpecialScheduleKind.examReturn to 2)))
        val subjects = mapOf(0 to "架空通常", 1 to "架空試験", 2 to "架空返却", 5 to "架空補講")
        for (font in listOf(1f, 1.5f, 1f)) {
            scale.value = font
            rows(8, 4)
            val first = node("timetable-period-1").fetchSemanticsNode()
            val second = node("timetable-period-2").fetchSemanticsNode()
            for ((index, subject) in subjects) {
                checkLines(subject)
                val kind = if (index == 5) "補講、" else ""
                val description = "4月${12 + index}日、3-IT、1限から2限、${kind}科目、$subject、時刻、08:00〜09:45、教員、架空担当、教室、架空室"
                val box = card(subject).assertHasClickAction().assertContentDescriptionEquals(description).fetchSemanticsNode()
                assertEquals(header(index).size.width, box.size.width)
                assertEquals(header(index).positionInRoot.x, box.positionInRoot.x, 1f)
                assertEquals(first.positionInRoot.y, box.positionInRoot.y, 1f)
                assertEquals(second.positionInRoot.y + second.size.height, box.positionInRoot.y + box.size.height, 1f)
                node("timetable-card-${day(index)}-2").assertDoesNotExist()
            }
            node("timetable-day-${day(6)}").performScrollTo().assertIsDisplayed()
            node("timetable-event-架空行事6").assertContentDescriptionEquals("架空行事6")
        }
        for ((index, subject) in subjects) {
            compose.tap(cards and hasContentDescription("科目、$subject、", substring = true))
            node("timetable-detail").assertIsDisplayed()
            val section = mapOf(0 to "通常の授業", 1 to "試験時間割", 2 to "試験返却時間割", 5 to "補講").getValue(index)
            compose.onNode(hasText(section) and hasAnyAncestor(hasTestTag("timetable-detail"))).assertExists()
            compose.onNode(hasText("時刻") and hasText("08:00〜09:45")).assertExists()
            compose.onNode(hasText(subject) and hasAnyAncestor(hasTestTag("timetable-detail"))).assertExists()
            node("timetable-detail-close").performClick()
        }
    }

    @Test fun onlyVisibleOverlapsDivideTheColumn() {
        settings.international.value = true
        show(sources(listOf(lesson(1, "架空単独"), lesson(2, "架空一般"), lesson(3, "架空一般"),
            lesson(2, "留架空短"), lesson(3, "留架空短"), lesson(3, "留学生向け架空長"),
            lesson(4, "架空均等"), lesson(4, "留架空均等"), lesson(5, "留架空単独"), lesson(6, "留架空単独"),
            lesson(1, "架空所属甲", 2), lesson(2, "架空所属乙", 2))))
        rows(8, 9)
        for (subject in listOf("架空単独", "留架空単独", "架空一般", "留架空短", "留学生向け架空長",
            "架空均等", "留架空均等", "架空所属甲", "架空所属乙")) checkLines(subject)
        fun box(subject: String) = card(subject).fetchSemanticsNode()
        val gap = with(compose.density) { 2.dp.toPx() }
        val width = header(0).size.width.toFloat()
        val unit = header(1).size.width.toFloat()
        assertEquals(3 * unit + 2 * gap, width, 2f)
        for (name in listOf("架空単独", "留架空単独")) assertEquals(width, box(name).size.width.toFloat(), 1f)
        val (a, b, c) = listOf("架空一般", "留架空短", "留学生向け架空長").map(::box)
        for (cell in listOf(a, b, c)) assertEquals(unit, cell.size.width.toFloat(), 1f)
        assertEquals(a.positionInRoot.y, b.positionInRoot.y, 1f)
        assertEquals(a.size.height, b.size.height)
        assertTrue(c.positionInRoot.y > b.positionInRoot.y)
        assertEquals(a.positionInRoot.y + a.size.height, c.positionInRoot.y + c.size.height, 1f)
        val ordered = listOf(a, b, c).sortedBy { it.positionInRoot.x }
        ordered.zipWithNext().forEach { (left, right) -> assertTrue(left.positionInRoot.x + left.size.width < right.positionInRoot.x) }
        val pair = listOf("架空均等", "留架空均等").map(::box)
        assertEquals(pair.first().size.width, pair.last().size.width)
        assertEquals(width, 2 * pair.first().size.width + gap, 1f)
        assertEquals(gap, pair.last().positionInRoot.x - pair.first().positionInRoot.x - pair.first().size.width, 1f)
        assertEquals(gap, header(1).positionInRoot.x - header(0).positionInRoot.x - width, 1f)
        val h = box("架空所属甲")
        val i = box("架空所属乙")
        for (cell in listOf(h, i)) {
            assertEquals(unit, cell.size.width.toFloat(), 1f)
            assertEquals(header(1).positionInRoot.x, cell.positionInRoot.x, 1f)
        }
        assertEquals(gap, i.positionInRoot.y - h.positionInRoot.y - h.size.height, 1f)
        assertTrue(a.size.height >= with(compose.density) { 146.dp.roundToPx() } - 1)
        for (p in 1..8) {
            val cell = node("timetable-empty-$monday-$p")
            if (p <= 6) cell.assertDoesNotExist() else {
                val empty = cell.fetchSemanticsNode()
                assertEquals(width, empty.size.width.toFloat(), 1f)
                assertEquals(header(0).positionInRoot.x, empty.positionInRoot.x, 1f)
            }
        }
        reveal("timetable-class-selection")
        node("timetable-class-selection").performClick()
        node("class-international").performScrollTo().assertIsOn().performClick().assertIsOff()
        compose.onNodeWithContentDescription("戻る").performClick()
        assertFalse(settings.international.value)
        rows(8, 5)
        for (index in 0..4) assertEquals(unit, header(index).size.width.toFloat(), 1f)
        compose.onAllNodes(cards and hasContentDescription("留", substring = true)).assertCountEquals(0)
        for (name in listOf("架空単独", "架空一般", "架空均等")) assertEquals(unit, box(name).size.width.toFloat(), 1f)
    }

    @Test fun systemScaleKeepsEightClocksOrOnlyTheFiveEvents() {
        val normal = (1..8).map { lesson(it, "架空$it") }
        show(sources(normal))
        rows(8, 8)
        val base = header(0).size.width
        for (holiday in listOf(false, true)) {
            if (holiday) shown.value = sources(normal, (0..4).map { event(it, "行事（授業なし）") })
            for (font in listOf(0.85f, 1f, 2f, 1f)) {
                scale.value = font
                reveal("timetable-week-calendar")
                val controls = listOf("previous", "calendar", "next").map { node("timetable-week-$it").assertIsDisplayed().fetchSemanticsNode() }
                for (control in controls) assertEquals(control.size.width.toFloat(), control.boundsInRoot.width, 1f)
                rows(if (holiday) 0 else 8, if (holiday) 0 else 8)
                if (font > 1) assertTrue(factor > 1) else assertEquals(1f, factor, 0f)
                for (index in 0..4) {
                    assertEquals(base * factor, header(index).size.width.toFloat(), 1.5f)
                    assertEquals(header(0).positionInRoot.y, header(index).positionInRoot.y, 1f)
                    val body = if (holiday) node("timetable-event-架空行事$index")
                        else if (index == 0) card("架空1") else node("timetable-empty-${day(index)}-1")
                    val top = body.fetchSemanticsNode().positionInRoot.y
                    val first = if (holiday) node("timetable-event-架空行事0") else node("timetable-period-1")
                    assertEquals(first.fetchSemanticsNode().positionInRoot.y, top, 1f)
                    assertTrue(header(index).positionInRoot.y + header(index).size.height <= top)
                    if (holiday) {
                        val size = node("timetable-event-架空行事$index").fetchSemanticsNode().size
                        assertEquals(header(index).size.width, size.width)
                        assertEquals(with(compose.density) { 72.dp.toPx() } * factor, size.height.toFloat(), 1f)
                    }
                }
                if (!holiday) periods.forEach {
                    node("timetable-period-${it.period}").assertContentDescriptionEquals("${it.period}限、${it.start}〜${it.end}")
                }
            }
        }
    }

    @Test fun weekSlidesKeepBothHeadersLevelInBothDirections() {
        show(sources(listOf(lesson(1, "架空通常")), (0..4).map { event(it, "行事（授業なし）") }))
        rows(0, 0)
        for (direction in listOf(1, -1)) {
            val from = state.week
            val to = from.plusWeeks(direction.toLong())
            val origin = node("timetable-day-$from").fetchSemanticsNode().positionInRoot
            val width = node(grid).fetchSemanticsNode().size.width
            val positions = mutableListOf<Float>()
            compose.mainClock.autoAdvance = false
            try {
                node(if (direction == 1) "timetable-week-next" else "timetable-week-previous").performClick()
                repeat(12) {
                    compose.mainClock.advanceTimeByFrame()
                    fun point(date: LocalDate) = compose.onNodeWithTag("timetable-day-$date", true).fetchSemanticsNode().positionInRoot
                    val source = point(from)
                    val target = point(to)
                    assertEquals(origin.y, source.y, 1.5f)
                    assertEquals(origin.y, target.y, 1.5f)
                    assertEquals((width * direction).toFloat(), target.x - source.x, 1.5f)
                    positions += source.x
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
            compose.waitForIdle()
            assertTrue(positions.distinct().size >= 4)
            positions.zipWithNext().forEach { (a, b) -> assertTrue((a - b) * direction >= -0.5f) }
            assertEquals(to, state.week)
            assertEquals(origin, node("timetable-day-$to").fetchSemanticsNode().positionInRoot)
        }
        rows(0, 0)
    }

    @Test fun missingTargetResetLeavesUnresolvedTimeOnlyInTheDetail() {
        settings.changeClasses.value = "4_IT"
        val change = ScheduleChange(monday.toString(), "3_IT", "1,?", "", "架空未確定", "", "", "補講", "", "")
        show(sources(listOf(lesson(1, "架空通常")), changes = listOf(change)))
        rows(8, 1)
        card("架空通常").assertExists()
        reveal("change-class-reset")
        val warning = "保存した対象クラスの一部は現在の資料にありません。選択は保持しています。"
        compose.onNodeWithText(warning).assertExists()
        node("change-class-reset").performClick()
        assertEquals("", settings.changeClasses.value)
        compose.onNodeWithText(warning).assertDoesNotExist()
        reveal("change-list-row")
        val message = "対象時限を特定できないため、時間割とホームには反映していません。"
        compose.onNodeWithText(message).assertDoesNotExist()
        node("change-list-row").assert(hasText("時間割・ホームに未反映")).performClick()
        compose.onNodeWithText(message).performScrollTo().assertIsDisplayed()
        val detail = (state.detail as TimetableDetail.Change).selection
        assertNull(detail.change.detailPeriods)
        assertTrue(detail.baseLessons.isEmpty() && detail.baseSpecialLessons.isEmpty() && detail.relatedChanges.isEmpty())
    }

    @Test fun stackedWarningsClearIndependentlyAfterRecovery() {
        val events = listOf(event(2, "テスト"), event(2, "テスト返却"), event(3, "曜日振替", 1), event(3, "曜日振替", 2))
        val normal = listOf(lesson(1, "架空通常"))
        show(sources(normal, events))
        reveal(notices)
        node(notices).performClick()
        val tags = listOf("timetable-warning-exam", "timetable-warning-examReturn", "timetable-warning-weekday")
        tags.forEach {
            reveal(it)
            node(it).assertIsDisplayed()
        }
        rows(8, 1)
        assertEquals(header(0).positionInRoot.y, header(2).positionInRoot.y, 1f)
        val top = node("timetable-period-1").fetchSemanticsNode().positionInRoot.y
        assertEquals(top, node("timetable-empty-${day(2)}-1").fetchSemanticsNode().positionInRoot.y, 1f)
        assertTrue(top - header(2).positionInRoot.y < with(compose.density) { 160.dp.toPx() })
        assertTrue(header(2).size.height < with(compose.density) { 160.dp.toPx() })
        for (period in 1..8) node("timetable-empty-${day(2)}-$period").assertExists()
        shown.value = sources(normal, events, exams =
            SpecialScheduleKind.entries.associateWith { 2 })
        rows(8, 3)
        val exams = listOf("架空試験", "架空返却").map { card(it).fetchSemanticsNode() }.sortedBy { it.positionInRoot.x }
        assertEquals(exams.first().size, exams.last().size)
        assertEquals(exams.first().positionInRoot.y, exams.last().positionInRoot.y, 1f)
        assertTrue(exams.first().positionInRoot.x + exams.first().size.width < exams.last().positionInRoot.x)
        reveal(notices)
        if (!state.noticesExpanded) node(notices).performClick()
        reveal(tags.last())
        node(tags.last()).assertExists()
        tags.take(2).forEach { node(it).assertDoesNotExist() }
        reveal("timetable-week-next")
        node("timetable-week-next").performClick()
        rows(8, 1)
        node("timetable-warning-weekday").assertDoesNotExist()
        reveal("timetable-week-previous")
        node("timetable-week-previous").performClick()
        assertFalse(state.noticesExpanded)
    }
}

internal class WeekActions(private val choose: () -> Unit = {}) : TimetableDestinations {
    override fun retryMaterials() = Unit

    override fun open(action: TimetableWeekNotice.Action) = Unit
    override fun chooseClasses() = choose()
    override fun chooseChangeClasses() = Unit

    override fun showPersonalEvents(shown: Boolean) = Unit

    @Composable
    override fun PersonalEvents(day: LocalDate, close: () -> Unit) = Text("$day")
}
