package jp.n624.takupoke.core.widget

import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeUnresolvedTargets
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.countdown.CountdownAutomatic
import jp.n624.takupoke.core.countdown.CountdownAvailability
import jp.n624.takupoke.core.countdown.CountdownCard
import jp.n624.takupoke.core.countdown.CountdownDates
import jp.n624.takupoke.core.countdown.CountdownEventReference
import jp.n624.takupoke.core.countdown.CountdownLookahead
import jp.n624.takupoke.core.countdown.CountdownPreferences
import jp.n624.takupoke.core.countdown.CountdownRange
import jp.n624.takupoke.core.events.SavedSchoolEvents
import jp.n624.takupoke.core.events.SchoolEventsPayload
import jp.n624.takupoke.core.events.SchoolEventsState
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFEventClassification
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.PDFSchoolEvent
import jp.n624.takupoke.core.personal.PersonalEventsModel
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.timetable.ArtElective
import jp.n624.takupoke.core.timetable.TimetableDaySchedule.DayIssue
import jp.n624.takupoke.core.widget.WidgetSnapshot.Today
import jp.n624.takupoke.core.personal.PersonalEvent
import jp.n624.takupoke.core.personal.PersonalEventDay
import jp.n624.takupoke.core.personal.PersonalEventExactStyle
import jp.n624.takupoke.core.personal.PersonalEventSettings
import jp.n624.takupoke.core.personal.PersonalEventWidgetPriority
import jp.n624.takupoke.core.personal.WidgetPersonalEvents
import jp.n624.takupoke.core.times.TimetableTimes
import jp.n624.takupoke.core.widget.WidgetSnapshotBuilder.Outcome
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WidgetSnapshotBuilderTest {
    private val sources = WidgetSnapshotSources(
        scheduleReady = true, countdownsLoaded = true, namesSettled = true, timesSettled = true,
        timetable = null, changes = null, schoolEvents = SchoolEventsState(ready = true), specials = emptyList(), rules = null,
        times = null, countdowns = emptyList(), classes = listOf("1_1"), changeClasses = emptyList(), international = false,
    )

    private fun build(at: String, from: WidgetSnapshotSources = sources): WidgetSnapshot =
        assertIs<Outcome.Ready>(WidgetSnapshotBuilder.capture(from, Instant.parse(at))).input.build()

    private fun saved(payload: SchoolEventsPayload) = SchoolEventsState(
        ready = true, saved = mapOf(payload.schoolYear to SavedSchoolEvents(Instant.EPOCH, payload, null)),
    )

    private fun timetable() = PDFAnalysis(
        kind = MaterialKind.timetable, sourceDigest = "fictional", sourceName = "fictional.pdf", parsedAt = Instant.EPOCH,
        schoolYear = 2032, term = "前期", events = emptyList(), notices = emptyList(),
        lessons = (1..3).map { PDFLesson("1_1", 1, it, TimetableLessonNames("架空科目", "架空教員", "架空室"), "", 1) },
    )

    private fun change(day: String, index: Int) = ScheduleChange(
        day, "1_1", (index % 8 + 1).toString(), "架空科目", "架空科目$index", "架空教員", "架空室", "", "", "", sourceRow = index,
    )

    private fun changes(rows: List<ScheduleChange>) =
        ChangeAnalysis(sourceDigest = "fictional", sourceName = "fictional.xlsx", parsedAt = Instant.EPOCH, records = rows)

    @Test
    fun artChoiceUpdatesWeekCellsNextLessonsAndTheSeparateChangeList() {
        val shared = PDFLesson("1_1", 1, 1, TimetableLessonNames("芸術", "架空甲・架空乙・架空丙", "a・b・c"), "", 1)
        val music = change("2032-04-05", 1).copy(beforeSubject = "芸術（音楽）", afterSubject = "芸術（音楽）")
        val from = sources.copy(
            timetable = timetable().copy(lessons = listOf(shared)),
            changes = changes(listOf(music, music.copy(className = "1_IT", sourceRow = 2))),
            changeClasses = listOf("1_1", "1_IT"),
        )
        val at = "2032-04-05T00:00:00Z"
        val all = build(at, from)
        val monday = all.days.first { it.day == "2032-04-05" }
        assertEquals(2, monday.lessons.size)
        assertEquals("芸術（音楽•美術•書道）", monday.lessons.first().subject)
        assertEquals("a・b・c", monday.lessons.first().room)
        assertEquals(2, all.changes.size)
        val own = build(at, from.copy(art = ArtElective.art))
        val lesson = own.days.first { it.day == monday.day }.lessons.single()
        assertEquals("芸術（美術）", lesson.subject)
        assertEquals("b", lesson.room)
        val cell = assertNotNull(lesson.cell)
        assertEquals("芸術（美術）", cell.subject)
        assertEquals("架空乙", cell.teacher)
        assertEquals("b", cell.room)
        assertEquals("1-IT", own.changes.single().classes)
    }

    @Test
    fun unavailableSourcesNeverReplaceTheSnapshot() {
        val now = Instant.parse("2026-12-15T00:00:00Z")
        val unready = listOf(
            sources.copy(scheduleReady = false), sources.copy(countdownsLoaded = false), sources.copy(namesSettled = false),
            sources.copy(timesSettled = false), sources.copy(personal = PersonalEventsModel.WidgetEvents.Pending),
            sources.copy(schoolEvents = SchoolEventsState(failed = true)),
            sources.copy(schoolEvents = SchoolEventsState(ready = true, busy = true)),
        )
        for (value in unready) assertEquals(Outcome.NotReady, WidgetSnapshotBuilder.capture(value, now))
        assertEquals(Outcome.NoClass, WidgetSnapshotBuilder.capture(sources.copy(classes = emptyList()), now))
    }

    @Test
    fun failedDownloadsDoNotBlockChangingOrClearingTheClass() {
        val now = Instant.parse("2032-04-05T00:00:00Z")
        val loaded = saved(SchoolEventsPayload("v1", 2032, "0".repeat(64), null, emptyList()))
        val changed = sources.copy(classes = listOf("1_2"), schoolEvents = loaded.copy(failed = true))
        val input = assertIs<Outcome.Ready>(WidgetSnapshotBuilder.capture(changed, now)).input
        assertEquals(changed.classes, input.classes)
        assertEquals(loaded.saved.keys, input.payloads.keys)
        val cleared = changed.copy(classes = emptyList(), scheduleReady = false, personal = PersonalEventsModel.WidgetEvents.Pending)
        assertEquals(Outcome.NoClass, WidgetSnapshotBuilder.capture(cleared, now))
    }

    @Test
    fun missingSourcesAndPendingChangesAreNotEmptyDays() {
        val at = "2032-04-06T00:00:00Z"
        val now = Instant.parse(at)
        val missing = build(at)
        val day = assertNotNull(missing.today(now))
        assertEquals(Today.Unavailable(DayIssue.TimetableMissing.message), missing.upcoming(now))
        assertNotNull(day.changesIssue)
        assertNotNull(day.eventsIssue)
        val loaded = sources.copy(
            timetable = timetable(), changes = changes(emptyList()),
            schoolEvents = saved(SchoolEventsPayload("v1", 2032, "0".repeat(64), null, emptyList())),
        )
        assertEquals(Today.NoLessons(null), build(at, loaded).upcoming(now))
        val otherYear = saved(SchoolEventsPayload("v1", 2031, "0".repeat(64), null, emptyList()))
        assertIs<Today.Unavailable>(build(at, loaded.copy(schoolEvents = otherYear)).upcoming(now))
        assertIs<Today.Unavailable>(build(at, loaded.copy(changes = null)).upcoming(now))
        val pending = ChangeUnresolvedTargets(
            1, "2032-04-06", "1", ChangeUnresolvedTargets.Scope(
                2032, listOf("1"), ChangeUnresolvedTargets.Scope.Reason.undefinedGrade,
            ), emptyList(), original = "", readableOriginal = "",
        )
        val partial = build(at, loaded.copy(changes = changes(emptyList()).copy(unresolvedTargets = listOf(pending))))
        assertIs<Today.Unavailable>(partial.upcoming(now))
        assertNotNull(partial.today(now)?.changesIssue)
        assertNull(partial.today(now.plusSeconds(86400))?.changesIssue)
    }

    @Test
    fun makeUpLessonsWithoutClocksStayInBothTimetables() {
        val day = "2032-04-06"
        val at = Instant.parse("2032-04-06T09:00:00Z")
        val row = change(day, 1).copy(period = "9", changeKind = "補講")
        val from = makeUpDay().copy(changes = changes(listOf(row)))
        val snapshot = assertNotNull(WidgetAppGroup.decode(WidgetAppGroup.encode(build(at.toString(), from))))
        assertEquals(Today.Unavailable(NextLessonWidgetText.unconfirmedTime), snapshot.upcoming(at))
        val today = assertNotNull(snapshot.today(at))
        val lesson = today.lessons.single()
        assertEquals(9, lesson.startPeriod)
        assertNull(lesson.start)
        assertNull(lesson.end)
        assertFalse(WidgetSnapshot.todayRows(today, at).single().ended)
        assertEquals(lesson, WidgetSnapshot.weekCards(assertNotNull(snapshot.week(at))[1]).single().lesson)

        val cancelled = build(at.toString(), from.copy(changes = changes(listOf(row.copy(changeKind = "休講")))))
        assertTrue(assertNotNull(cancelled.today(at)).lessons.isEmpty())
        assertIs<Today.NoLessons>(cancelled.upcoming(at))
    }

    private fun makeUpDay(): WidgetSnapshotSources {
        val event = PDFSchoolEvent("2032-04-06", "全クラス", "架空補講日", page = 0, apiTag = "補講日",
            classification = PDFEventClassification(PDFEventClassification.EventType.supplementary))
        val events = saved(SchoolEventsPayload("v1", 2032, "0".repeat(64), null, emptyList()))
        return sources.copy(timetable = timetable(), schoolEvents = events.copy(
            analysis = timetable().copy(kind = MaterialKind.events, lessons = emptyList(), events = listOf(event)),
        ))
    }

    @Test
    fun makeUpDayTitlesDoNotHideMissingOrPendingChanges() {
        val at = "2032-04-06T00:00:00Z"
        val now = Instant.parse(at)
        val pending = ChangeUnresolvedTargets(
            1, "2032-04-06", "1", ChangeUnresolvedTargets.Scope(
                2032, listOf("1"), ChangeUnresolvedTargets.Scope.Reason.undefinedGrade,
            ), emptyList(), original = "", readableOriginal = "",
        )
        val from = makeUpDay()
        for (workbook in listOf(null, changes(emptyList()).copy(unresolvedTargets = listOf(pending)))) {
            val snapshot = build(at, from.copy(changes = workbook))
            val issue = assertIs<Today.Unavailable>(snapshot.upcoming(now)).message
            for (day in listOf(assertNotNull(snapshot.today(now)), assertNotNull(snapshot.week(now))[1])) {
                assertNull(day.note)
                assertEquals(issue, day.lessonIssue)
            }
        }
        val confirmed = build(at, from.copy(changes = changes(emptyList())))
        assertEquals(Today.NoLessons("架空補講日"), confirmed.upcoming(now))
    }

    @Test
    fun missingExamTimetablePreservesConfirmedHolidaysAndOtherLessons() {
        val at = "2032-04-05T00:00:00Z"
        val now = Instant.parse(at)
        val events = PDFAnalysis(
            kind = MaterialKind.events, sourceDigest = "fictional", sourceName = "fictional", parsedAt = Instant.EPOCH,
            schoolYear = 2032, lessons = emptyList(), notices = emptyList(), events = listOf(
                PDFSchoolEvent("2032-04-06", "全クラス", "架空試験", page = 0, apiTag = "テスト"),
                PDFSchoolEvent("2032-04-07", "全クラス", "架空休日", page = 0, apiTag = "授業なし",
                    classification = PDFEventClassification(PDFEventClassification.EventType.noClass)),
            ),
        )
        val snapshot = build(at, sources.copy(timetable = timetable(), schoolEvents = sources.schoolEvents.copy(analysis = events)))
        assertIs<Today.Lessons>(snapshot.upcoming(now))
        assertEquals(Today.Unavailable(DayIssue.Special(SpecialScheduleKind.exam).message), snapshot.upcoming(now.plusSeconds(86400)))
        assertEquals(Today.NoLessons("架空休日"), snapshot.upcoming(now.plusSeconds(172800)))
    }

    @Test
    fun mergedLessonBreakStopsAndRestartsTheIndicatorAndAlarm() {
        fun at(time: String) = Instant.parse("2032-04-05T${time}:00+09:00")
        val built = build(at("08:00").toString(), sources.copy(timetable = timetable()))
        val snapshot = assertNotNull(WidgetAppGroup.decode(WidgetAppGroup.encode(built)))
        fun lesson(time: String) = assertIs<Today.Lessons>(snapshot.upcoming(at(time)))
        assertEquals(3, lesson("10:25").lessons.single().endPeriod)
        assertTrue(lesson("10:19").inProgress)
        assertFalse(lesson("10:20").inProgress)
        assertFalse(lesson("10:25").inProgress)
        assertTrue(lesson("10:30").inProgress)
        val kinds = setOf(WidgetKind.nextLesson)
        assertEquals(at("10:20"), nextWidgetChange(snapshot, at("09:00"), kinds))
        assertEquals(at("10:30"), nextWidgetChange(snapshot, at("10:25"), kinds))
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
            calendars = setOf("a"),
        )
        val input = sources.copy(timetable = timetable, times = times, personal = PersonalEventsModel.WidgetEvents.Events(personal))
        val snapshot = build(start.toString(), input)
        assertEquals(PersonalEventSettings.widgetSelection(personal.calendars), snapshot.personalSelection)
        val week = snapshot.days.take(5)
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
    fun automaticCountdownAdvancesOnceADayEvenWithTheSameRegistration() {
        fun exam(day: Int): CountdownCard {
            val date = LocalDate.of(2032, 6, day)
            val dates = CountdownDates("架空試験", listOf(CountdownRange(date, date)))
            return CountdownCard(
                CountdownAutomatic.identity, dates.title, dates, CountdownPreferences(lookahead = CountdownLookahead.week),
                CountdownAvailability.available, expiry = Instant.parse("2032-09-30T15:00:00Z"), evidence = "fictional-$day",
            )
        }
        val candidates = listOf(exam(7), exam(8), exam(17))
        val from = sources.copy(countdowns = candidates.take(1), automaticCandidates = candidates)
        val at = "2032-06-07T00:00:00Z"
        val snapshot = build(at, from)
        fun shown(day: String) = assertNotNull(snapshot.countdowns(Instant.parse("${day}T00:00:00Z")))
        assertEquals("2032-06-07", shown("2032-06-07").single().countdown.start)
        assertEquals("2032-06-08", shown("2032-06-08").single().countdown.start)
        assertTrue(shown("2032-06-09").isEmpty())
        assertEquals("2032-06-17", shown("2032-06-10").single().countdown.start)

        val school = candidates.mapIndexed { index, card ->
            card.copy(reference = CountdownEventReference(2032, "fictional-$index"), expiry = null)
        }
        val fixed = school.first().copy(id = UUID(0, 1), title = "架空登録")
        val registered = build(at, sources.copy(countdowns = listOf(fixed), automaticCandidates = school))
        assertEquals(fixed.title, registered.countdowns(Instant.parse(at))?.single()?.countdown?.title)
        assertEquals("2032-06-08", registered.countdowns(Instant.parse("2032-06-08T00:00:00Z"))?.single()?.countdown?.start)
    }

    @Test
    fun laterChangesAndEventsSurviveTheDailyLimitWithTheirTrueCounts() {
        val first = "2032-04-05"
        val next = "2032-04-06"
        val later = "2032-04-12"
        val early = (1..25).map { change(first, it) }
        val shared = change(later, 26).copy(explicitTargets = listOf("1_1", "1_2"))
        val rows = early + shared + shared.copy(className = "1_2")
        val events = listOf(SchoolEventsPayload.Event("2032-04-04", next, "架空期間", "")) +
            List(25) { SchoolEventsPayload.Event(first, first, "架空行事$it", "") } +
            SchoolEventsPayload.Event(later, later, "架空行事B", "")
        val from = sources.copy(
            changeClasses = listOf("1_1", "1_2"), changes = changes(rows),
            schoolEvents = saved(SchoolEventsPayload("v1", 2032, "0".repeat(64), null, events)),
        )
        val now = Instant.parse("${first}T00:00:00Z")
        val snapshot = build(now.toString(), from)
        assertEquals(26, snapshot.today(now)?.changeCount)
        assertEquals(27, snapshot.today(now)?.eventCount)
        assertEquals(21, snapshot.changes.size)
        assertEquals(21, snapshot.events.size)
        val tomorrow = now.plusSeconds(86400)
        assertEquals(later, snapshot.upcomingChanges(tomorrow)?.single()?.day)
        assertEquals(listOf("架空期間", "架空行事B"), snapshot.upcomingEvents(tomorrow)?.map { it.title })
        assertEquals("架空行事B", snapshot.upcomingEvents(now.plusSeconds(172800))?.single()?.title)
    }

    @Test
    fun rollingTheClockBackWithinTheWeekIncludesEarlierRows() {
        val tuesday = "2026-12-15"
        val payload = SchoolEventsPayload(
            "v1", 2026, "0".repeat(64), null, listOf(SchoolEventsPayload.Event(tuesday, tuesday, "架空行事", "")),
        )
        val from = sources.copy(changes = changes(listOf(change(tuesday, 1))), schoolEvents = saved(payload))
        val snapshot = build("2026-12-16T00:00:00Z", from)
        val earlier = Instant.parse("2026-12-15T00:00:00Z")
        assertEquals(tuesday, snapshot.upcomingChanges(earlier)?.single()?.day)
        assertEquals("架空行事", snapshot.upcomingEvents(earlier)?.single()?.title)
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
        val at = "2026-12-15T00:00:00Z"
        val events = assertNotNull(build(at, sources.copy(schoolEvents = saved(payload))).upcomingEvents(Instant.parse(at)))
        assertEquals(listOf("架空行事B", "架空行事C"), events.map { it.title })
    }

    @Test fun automaticExamsAdvanceAroundAFixedCountdownWithoutExtraCards() {
        fun card(day: Int, id: UUID): CountdownCard {
            val date = LocalDate.of(2032, 6, day)
            val dates = CountdownDates("架空試験", listOf(CountdownRange(date, date)))
            return CountdownCard(id, dates.title, dates, CountdownPreferences(), CountdownAvailability.available,
                // The exams of the selected classes always have an expiry; their evidence tells them apart.
                expiry = Instant.parse("2032-09-30T15:00:00Z"), evidence = "fictional-$day")
        }
        val automatic = listOf(7, 8, 10).map { card(it, CountdownAutomatic.identity) }
        val fixed = card(9, UUID(0, 1))
        val input = sources.copy(countdowns = listOf(automatic.first(), fixed), automaticCandidates = automatic)
        val snapshot = build("2032-06-07T00:00:00Z", input)
        for ((day, expected) in mapOf(7 to listOf(7, 9), 8 to listOf(8, 9), 9 to listOf(9, 10), 10 to listOf(10), 11 to emptyList())) {
            val date = LocalDate.of(2032, 6, day)
            val cards = assertNotNull(snapshot.countdowns(Instant.parse("${date}T00:00:00Z")))
            assertEquals(expected.map { LocalDate.of(2032, 6, it).toString() }, cards.map { it.countdown.start })
        }
    }
}
