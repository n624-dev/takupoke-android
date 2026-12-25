package jp.n624.takupoke.core.home

import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.PDFSchoolEvent
import jp.n624.takupoke.core.special.SpecialScheduleAvailability
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import jp.n624.takupoke.core.timetable.TimetablePresentation
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HomeScheduleTest {
    private val monday = LocalDate.of(2032, 4, 5)
    private val first = "1_YY"
    private val second = "1_ZZ"

    private fun timetable(vararg classes: String) = PDFAnalysis(
        kind = MaterialKind.timetable, sourceDigest = "fictional", sourceName = "fictional.pdf", parsedAt = Instant.EPOCH,
        schoolYear = 2032, term = "前期",
        lessons = classes.flatMap { name ->
            (1..2).map {
                PDFLesson(name, weekday = 1, period = it, TimetableLessonNames("架空科目A", "架空教員$name", "架空教室A"), "", page = 1)
            }
        },
        events = emptyList(), notices = emptyList(),
    )

    private fun change(className: String, note: String, targets: List<String>? = null) = ScheduleChange(
        changeDate = "2032-04-05", className = className, period = "1,2", beforeSubject = "架空科目A", afterSubject = "架空科目B",
        teacher = "架空教員B", room = "架空教室B", note = note, rawText = "", canonicalText = "",
        sourceRow = if (targets == null) null else 4, explicitTargets = targets,
    )

    private fun changes(vararg rows: ScheduleChange) = ChangeAnalysis(
        sourceDigest = "fictional", sourceName = "fictional.xlsx", defaultYear = 2032, parsedAt = Instant.EPOCH, records = rows.toList(),
    )

    private fun home(
        classes: List<String>,
        timetable: PDFAnalysis? = timetable(first, second),
        changes: ChangeAnalysis? = changes(),
        events: PDFAnalysis? = null,
        day: LocalDate = monday,
    ): HomeSchedule {
        val schedule = TimetableDaySchedule(timetable, changes, events, emptyList(), includesChanges = true)
        return HomeSchedule(TimetablePresentation(schedule, rules = null), day, classes, international = false)
    }

    @Test
    fun `equal consecutive lessons are one row that rests during breaks`() {
        val home = home(listOf(first))
        val block = home.groups.single().blocks.single()
        assertEquals(1 to 2, block.startPeriod to block.endPeriod)
        assertEquals("08:50〜10:20", home.schedule.cardTime(block, monday, first))
        assertEquals(
            listOf("2032-04-04T23:50:00Z" to "2032-04-05T00:35:00Z", "2032-04-05T00:35:00Z" to "2032-04-05T01:20:00Z"),
            home.activityIntervals.map { it.start.toString() to it.end.toString() },
        )
        assertEquals(setOf("$first:0"), home.activityIntervals.map { it.id }.toSet())
        val selection = assertIs<HomeSchedule.Selection.Lesson>(home.selection(block, first)).selection
        assertEquals(listOf(1, 2), listOf(selection.startPeriod, selection.endPeriod))
        assertEquals(monday, selection.date)
    }

    @Test
    fun `a change of several classes is listed once and linked from the others`() {
        val targets = listOf(first, second)
        val home = home(targets, changes = changes(change(first, "補講", targets), change(second, "補講", targets)))
        val (own, other) = home.groups
        assertEquals(1, own.blocks.size)
        assertTrue(own.sharedChanges.isEmpty())
        assertTrue(other.blocks.isEmpty())
        assertEquals(listOf(second), other.sharedChanges.map { it.className })
        assertFalse(other.isEmpty)
        assertEquals("架空科目B", home.names(own.blocks.single()).subject)
        assertEquals(second, home.selection(other.sharedChanges.single()).selection.change.className)
    }

    @Test
    fun `a cancelled lesson shows no subject and is never in progress`() {
        val home = home(listOf(first), changes = changes(change(first, "休講")))
        val block = home.groups.single().blocks.single()
        val text = HomeLessonText(block, home.names(block))
        assertNull(text.subject)
        assertEquals("休講", text.kind)
        assertTrue(home.activityIntervals.isEmpty())
        assertIs<GridBlock.Content.Change>(block.content)
    }

    @Test
    fun `row texts join teacher and room and name an empty change`() {
        val home = home(listOf(first))
        val block = home.groups.single().blocks.single()
        assertEquals("架空教員$first・架空教室A", HomeLessonText(block, home.names(block)).metadata)
        assertEquals("変更を確認", HomeLessonText(block, TimetableLessonNames("")).subject)
        assertEquals("", HomeLessonText(block, TimetableLessonNames("")).metadata)
        assertNull(HomeLessonText(block, home.names(block)).kind)
    }

    @Test
    fun `missing documents are not an empty day`() {
        val missing = home(listOf(first), timetable = null).groups.single()
        assertTrue(missing.missing.isNotEmpty())
        assertFalse(missing.isEmpty)
        val saturday = home(listOf(first), day = monday.plusDays(5)).groups.single()
        assertTrue(saturday.isEmpty)
    }

    @Test
    fun `events of the day are listed once in order`() {
        val events = PDFAnalysis(
            kind = MaterialKind.events, sourceDigest = "fictional", sourceName = "fictional", parsedAt = Instant.EPOCH, schoolYear = 2032,
            lessons = emptyList(),
            events = listOf("架空行事A" to "2032-04-05", "架空行事B" to "2032-04-05", "架空行事C" to "2032-04-06")
                .map { (title, date) -> PDFSchoolEvent(date, scope = "全クラス", title = title, page = 0) },
            notices = emptyList(),
        )
        assertEquals(listOf("架空行事A", "架空行事B"), home(listOf(first, second), events = events).eventTitles)
    }

    @Test
    fun `open details close for new data but not for loading`() {
        val idle = SpecialScheduleAvailability(ready = false, busy = false, failed = false, sources = emptyMap(), records = emptyMap())
        fun revision(home: HomeSchedule, specials: SpecialScheduleAvailability = idle, times: String? = null) =
            homeDetailRevision(home, false, MaterialLibraryState(), specials, times, namesRevision = null)
        val home = home(listOf(first))
        assertEquals(revision(home), revision(home(listOf(first)), idle.copy(busy = true)))
        assertNotEquals(revision(home), revision(home, times = "2"))
        assertNotEquals(revision(home), revision(home(listOf(second))))
        assertNotEquals(revision(home), revision(home(listOf(first), changes = null)))
        assertNotEquals(revision(home), revision(home(listOf(first), day = monday.plusDays(1))))
    }
}
