package jp.n624.takupoke.core.widget

import jp.n624.takupoke.core.events.SchoolEventsPayload
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.personal.PersonalEventsModel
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
