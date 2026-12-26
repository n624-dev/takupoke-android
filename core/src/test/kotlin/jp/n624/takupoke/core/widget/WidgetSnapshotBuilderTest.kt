package jp.n624.takupoke.core.widget

import jp.n624.takupoke.core.events.SchoolEventsPayload
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.personal.PersonalEvent
import jp.n624.takupoke.core.personal.PersonalEventDay
import jp.n624.takupoke.core.personal.PersonalEventExactStyle
import jp.n624.takupoke.core.personal.PersonalEventWidgetPriority
import jp.n624.takupoke.core.personal.PersonalEventsModel
import jp.n624.takupoke.core.personal.WidgetPersonalEvents
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.times.TimetableTimes
import jp.n624.takupoke.core.widget.WidgetSnapshotBuilder.Outcome
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WidgetSnapshotBuilderTest {
    private val sources = WidgetSnapshotSources(
        scheduleReady = true, countdownsLoaded = true, namesSettled = true, timesSettled = true,
        timetable = null as PDFAnalysis?, changes = null, events = null, specials = emptyList(), payloads = emptyMap(), rules = null,
        times = null, countdowns = emptyList(), classes = listOf("1_1"), changeClasses = emptyList(), international = false,
    )

    private fun build(at: String, from: WidgetSnapshotSources = sources): WidgetSnapshot =
        assertIs<Outcome.Ready>(WidgetSnapshotBuilder.capture(from, Instant.parse(at))).input.build()

    @Test
    fun unavailableSourcesNeverReplaceTheSnapshot() {
        val now = Instant.parse("2026-12-15T00:00:00Z")
        val unready = listOf(
            sources.copy(scheduleReady = false), sources.copy(countdownsLoaded = false), sources.copy(namesSettled = false),
            sources.copy(timesSettled = false), sources.copy(personal = PersonalEventsModel.WidgetEvents.Pending),
            sources.copy(scheduleReady = false, classes = emptyList()),
        )
        for (value in unready) assertEquals(Outcome.NotReady, WidgetSnapshotBuilder.capture(value, now))
        assertEquals(Outcome.NoClass, WidgetSnapshotBuilder.capture(sources.copy(classes = emptyList()), now))
    }

    @Test
    fun theDaysRunFromMondayThroughThirteenDaysAfterToday() {
        val days = build("2026-12-16T00:00:00Z").days
        assertEquals("2026-12-14", days.first().day)
        assertEquals("2026-12-29", days.last().day)
        assertTrue(days.none { it.outsidePeriod })
        assertEquals(
            setOf("2026-12-14", "2026-12-21", "2026-12-28").map(LocalDate::parse).toSet(),
            WidgetSnapshotBuilder.weeks(Instant.parse("2026-12-16T00:00:00Z")),
        )
    }

    @Test
    fun emptyMondayRowsDoNotBorrowTuesdaysLaterClocks() {
        val monday = LocalDate.of(2032, 4, 5)
        fun lesson(day: Int, period: Int) = PDFLesson("1_1", day, period, TimetableLessonNames("架空科目$period"), "", 1)
        val timetable = PDFAnalysis(
            kind = MaterialKind.timetable, sourceDigest = "fictional", sourceName = "fictional.pdf", parsedAt = Instant.EPOCH,
            schoolYear = 2032, term = "前期", lessons = listOf(lesson(1, 3), lesson(2, 1), lesson(2, 2)),
            events = emptyList(), notices = emptyList(),
        )
        val clocks = listOf("09:30", "10:15", "11:00", "11:45", "12:30", "13:15", "14:00", "14:45", "15:30")
        val periods = clocks.zipWithNext().mapIndexed { index, (start, end) -> TimetableTimes.Period(index + 1, start, end) }
        val times = TimetableTimes(1, listOf(TimetableTimes.Day(monday.plusDays(1).toString(), periods))).validated()
        val start = Instant.parse("2032-04-05T10:35:00+09:00")
        val event = PersonalEvent("a", "架空予定", "", null, PersonalEvent.Span.Timed(start, start.plusSeconds(1200)))
        val personal = WidgetPersonalEvents(
            mapOf(monday to PersonalEventDay.items(listOf(event), monday)), PersonalEventExactStyle.frame, PersonalEventWidgetPriority.upcoming,
        )
        val input = sources.copy(timetable = timetable, times = times, personal = PersonalEventsModel.WidgetEvents.Events(personal))
        val week = build(start.toString(), input).days.take(5)
        assertEquals(575 until 620, week[0].periods?.get(1)?.range)
        assertEquals(615 until 660, week[1].periods?.get(1)?.range)
        val layout = WidgetSnapshot.weekLayout(week, 238.0, 2.0, personal.style)
        val box = layout.boxes.first().single()
        assertTrue(box.y >= layout.origins[2] && box.bottom <= layout.origins[2] + layout.row)
    }

    @Test
    fun nothingOfThePeriodIsKeptAfterItsLastDay() {
        // 2027-03-31 is a Wednesday.
        val days = build("2027-03-30T00:00:00Z").days
        assertEquals("2027-03-31", days.last { !it.outsidePeriod }.day)
        assertEquals(listOf("2027-04-01", "2027-04-02"), days.filter { it.outsidePeriod }.map { it.day })
    }

    @Test
    fun onlyEventsThatHaveNotEndedAreListedByDate() {
        fun event(start: String, end: String, title: String) = SchoolEventsPayload.Event(start, end, title, tag = "")
        val payload = SchoolEventsPayload(
            "v1", 2026, "0".repeat(64), null,
            listOf(
                event("2026-12-20", "2026-12-20", "架空行事C"), event("2026-12-01", "2026-12-14", "架空行事A"),
                event("2026-12-10", "2026-12-15", "架空行事B"),
            ),
        )
        val events = build("2026-12-15T00:00:00Z", sources.copy(payloads = mapOf(2026 to payload))).events
        assertEquals(listOf("架空行事B", "架空行事C"), events.map { it.title })
    }
}
