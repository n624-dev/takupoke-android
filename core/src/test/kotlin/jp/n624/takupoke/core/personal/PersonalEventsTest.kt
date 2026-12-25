package jp.n624.takupoke.core.personal

import java.time.LocalDate
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.personal.PersonalEventGrid.Style.Filled
import jp.n624.takupoke.core.personal.PersonalEventGrid.Style.Frame
import jp.n624.takupoke.core.personal.PersonalEventGrid.Style.Outline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The part of a calendar event on a day, and where it is drawn over the lessons. All data is fictional. */
class PersonalEventsTest {
    private val day = LocalDate.of(2026, 12, 21)

    private fun timed(
        title: String,
        start: Triple<Int, Int, Int>,
        end: Triple<Int, Int, Int>,
        seconds: Long = 0,
    ): PersonalEvent {
        fun date(value: Triple<Int, Int, Int>) = day.withDayOfMonth(value.first).dateInJapan(value.second, value.third)!!
        return PersonalEvent(title, title, "架空カレンダー", null, PersonalEvent.Span.Timed(date(start), date(end).plusSeconds(seconds)))
    }

    private fun allDay(title: String, first: Int, last: Int) = PersonalEvent(
        title, title, "架空カレンダー", null, PersonalEvent.Span.AllDay(day.withDayOfMonth(first), day.withDayOfMonth(last)),
    )

    private fun at(day: Int, hour: Int, minute: Int) = Triple(day, hour, minute)

    @Test fun touchingEndsAndBreaksDoNotOverlapALesson() {
        fun overlapped(event: PersonalEvent): List<Boolean> {
            val item = PersonalEventDay.items(listOf(event), day)[0]
            return listOf(listOf(530 until 620), listOf(630 until 720), listOf(770 until 820, 830 until 860))
                .map { PersonalEventDay.overlaps(item, it) }
        }
        assertEquals(listOf(true, true, false), overlapped(timed("両方", at(21, 10, 0), at(21, 10, 45))))
        assertEquals(listOf(false, false, false), overlapped(timed("休み時間", at(21, 10, 20), at(21, 10, 30))))
        assertEquals(listOf(false, false, false), overlapped(timed("連続授業の休憩", at(21, 13, 40), at(21, 13, 50))))
        assertEquals(listOf(true, false, false), overlapped(timed("時刻だけ", at(21, 9, 0), at(21, 9, 0))))
        assertEquals(listOf(false, false, false), overlapped(timed("終了時刻ちょうど", at(21, 10, 20), at(21, 10, 20))))
        assertEquals(listOf(false, false, false), overlapped(allDay("終日", 21, 21)))
    }

    @Test fun allDayEventsCoverBothEndsAndComeFirst() {
        val events = listOf(
            timed("朝", at(21, 7, 0), at(21, 8, 0)), allDay("期間", 20, 21), allDay("翌日", 22, 22), allDay("前日", 19, 20),
        )
        assertEquals(listOf("期間", "朝"), PersonalEventDay.items(events, day).map { it.event.title })
    }

    @Test fun timedEventsAcrossMidnightAreCutToTheDay() {
        val items = PersonalEventDay.items(
            listOf(
                timed("前夜から", at(20, 23, 0), at(21, 1, 0)), timed("翌朝まで", at(21, 23, 30), at(22, 2, 0)),
                timed("丸一日", at(20, 12, 0), at(22, 12, 0)), timed("零時まで", at(20, 22, 0), at(21, 0, 0)),
            ),
            day,
        )
        assertEquals(listOf("前夜から", "丸一日", "翌朝まで"), items.map { it.event.title })
        assertEquals(listOf(0 until 60, 0 until 1440, 1410 until 1440), items.map { it.minutes })
        assertEquals(listOf("00:00〜01:00", "00:00〜24:00", "23:30〜24:00"), items.map { personalEventTime(it) })
    }

    @Test fun eventsWithoutALengthPartialMinutesAndReversedTimes() {
        fun items(event: PersonalEvent) = PersonalEventDay.items(listOf(event), day)
        assertEquals(630 until 631, items(timed("30秒だけ", at(21, 10, 30), at(21, 10, 30), 30)).single().minutes)
        // All empty ranges are equal in Kotlin, so the ends are compared.
        val midnight = items(timed("零時", at(21, 0, 0), at(21, 0, 0))).single()
        assertEquals(0 to -1, midnight.minutes!!.first to midnight.minutes!!.last)
        assertEquals("00:00", personalEventTime(midnight))
        val noon = items(timed("正午", at(21, 12, 0), at(21, 12, 0))).single()
        assertEquals(720 to 719, noon.minutes!!.first to noon.minutes!!.last)
        assertTrue(items(timed("翌日の零時", at(22, 0, 0), at(22, 0, 0))).isEmpty())
        assertTrue(items(timed("逆順", at(21, 12, 0), at(21, 11, 0))).isEmpty())
    }

    // Boxes over the lessons

    private val ordinary: List<IntRange?> = listOf(530, 575, 630, 675, 770, 815, 870, 915).map { it until it + 45 }
    private val pairs = listOf(0..1, 2..3, 4..5, 6..7)
    private val eightRows = List(8) { 72.0 }
    private val ordinaryOrigins = List(8) { it * 74.0 }
    private val single = Filled(0, 1)

    private fun item(start: Int, end: Int, title: String = "予定") =
        PersonalEventDay.Item(timed(title, at(21, 0, 0), at(21, 0, 0)), start until end)

    /** Lessons that show the time of their rows. */
    private fun lessons(rows: List<IntRange>, periods: List<IntRange?> = ordinary) =
        rows.map { PersonalEventGrid.Lesson(it, periods[it.first]!!.first..periods[it.last]!!.last) }

    private fun grid(vararg days: List<PersonalEventDay.Item>, lessons: List<IntRange> = pairs) =
        PersonalEventGrid(days.map { PersonalEventGrid.Day(it, ordinary, lessons(lessons)) }, eightRows, 2.0, 1.0)

    private fun firstBox(item: PersonalEventDay.Item, lessons: List<IntRange> = pairs) = grid(listOf(item), lessons = lessons).days[0][0]

    private fun styles(vararg items: PersonalEventDay.Item) = grid(items.toList()).days[0].map { it.style }

    private fun assertBox(y: Double, height: Double, box: PersonalEventGrid.Box, style: PersonalEventGrid.Style = single) {
        assertEquals(y, box.y, 0.01)
        assertEquals(height, box.height, 0.01)
        assertEquals(style, box.style)
    }

    @Test fun boxesInLessonTimeKeepTheRowsAndTheirExactTime() {
        val value = grid(listOf(item(645, 690)), listOf(item(580, 670)), emptyList()) // 10:45–11:30 and 9:40–11:10
        assertEquals(ordinaryOrigins, value.rowOrigins)
        assertEquals(590.0, value.height)
        assertBox(148.0 + 24, 74.0, value.days[0][0])
        assertBox(74.0 + 8, 148.0 + 64 - 82, value.days[1][0])
        assertTrue(value.days[2].isEmpty())
        assertEquals(ordinaryOrigins, grid(emptyList(), emptyList()).rowOrigins)
    }

    @Test fun onlyAnEventFromExactlyALessonsStartToALessonsEndIsAFrame() {
        val frame = Frame(0, 1)
        assertBox(148.0, 146.0, firstBox(item(630, 720)), frame)
        // Several lessons from the first start to the last end, also across the lunch break, which stays closed.
        assertBox(0.0, 294.0, firstBox(item(530, 720)), frame)
        val long = grid(listOf(item(630, 860)))
        assertEquals(ordinaryOrigins, long.rowOrigins)
        assertBox(148.0, 294.0, long.days[0][0], frame)
        // Lessons of different lengths, and a free period between two lessons.
        assertBox(296.0, 294.0, firstBox(item(770, 960), listOf(4..5, 6..6, 7..7)), frame)
        assertBox(296.0, 294.0, firstBox(item(770, 960), listOf(4..5, 7..7)), frame)
        // A parallel lesson inside the event, and one that goes on after it.
        assertBox(0.0, 294.0, firstBox(item(530, 720), listOf(0..1, 2..3, 0..3)), frame)
        assertEquals(single, firstBox(item(530, 675), listOf(0..1, 0..3, 2..2)).style)
        // A minute more or less on either side, or only one of the ends at a lesson's.
        val others = listOf(629 to 720, 630 to 721, 529 to 720, 530 to 721, 531 to 720, 530 to 719, 530 to 675, 575 to 720)
        for ((start, end) in others) assertEquals(single, firstBox(item(start, end)).style, "$start–$end")
        // From one lesson's end to another's start: the time between them.
        assertEquals(single, firstBox(item(720, 770)).style)
        // One lesson and two lessons from the same start lie beside each other.
        assertEquals(listOf(Filled(0, 2), Filled(1, 2)), styles(item(530, 620), item(530, 720)))
        assertEquals(listOf(Frame(0, 2), Frame(1, 2)), styles(item(630, 720), item(630, 720)))
        // One minute short of the lesson, a day without that lesson, or another event beside it: an ordinary box.
        assertEquals(single, firstBox(item(631, 720)).style)
        assertEquals(single, firstBox(item(630, 720), emptyList()).style)
        assertEquals(listOf(Filled(0, 2), Filled(1, 2)), styles(item(630, 720), item(645, 660)))
    }

    @Test fun aFrameFollowsTheTimeThatTheCardShows() {
        // An exam from 8:50 to 10:10 over two rows that end at 10:20, and a card without a confirmed time.
        val exam = listOf(PersonalEventGrid.Lesson(0..1, 530 until 610), PersonalEventGrid.Lesson(2..3, null))
        fun day(item: PersonalEventDay.Item) = listOf(PersonalEventGrid.Day(listOf(item), ordinary, exam))
        fun shown(item: PersonalEventDay.Item) = PersonalEventGrid(day(item), eightRows, 2.0, 1.0).days[0][0]
        fun outlines(item: PersonalEventDay.Item) = PersonalEventGrid.outlines(day(item), eightRows, 2.0, 1.0)[0]
        assertBox(0.0, 146.0, shown(item(530, 610)), Frame(0, 1))
        assertBox(0.0, 146.0, outlines(item(530, 610))[0], Outline(0))
        // An event over both ends at a time that the second card does not confirm.
        for (other in listOf(item(530, 620), item(630, 720), item(530, 720))) {
            assertEquals(single, shown(other).style)
            assertTrue(outlines(other).isEmpty())
        }
    }

    @Test fun outlinesStayOnTheLessonsWhileTheLayerIsOff() {
        fun outlines(vararg items: PersonalEventDay.Item, lessons: List<IntRange> = pairs): List<PersonalEventGrid.Box> {
            val days = listOf(items.toList(), emptyList()).map { PersonalEventGrid.Day(it, ordinary, lessons(lessons)) }
            return PersonalEventGrid.outlines(days, eightRows, 2.0, 1.0)[0]
        }
        assertBox(148.0, 146.0, outlines(item(630, 720))[0], Outline(0))
        // Several lessons have one outline around them all.
        assertBox(0.0, 294.0, outlines(item(530, 720))[0], Outline(0))
        assertBox(296.0, 294.0, outlines(item(770, 960), lessons = listOf(4..5, 6..6, 7..7))[0], Outline(0))
        // The whole day, a minute more, or two lessons and a minute.
        for (longer in listOf(item(480, 1200), item(630, 721), item(530, 721))) assertTrue(outlines(longer).isEmpty())
        // Every event at one time has its own, in the order of the frames.
        val same = outlines(item(630, 720, "予定A"), item(630, 720, "予定B"), item(630, 720, "予定C"))
        same.forEachIndexed { index, box -> assertBox(148.0, 146.0, box, Outline(index)) }
        assertEquals(listOf("予定A", "予定B", "予定C"), same.map { it.item.event.title })
        assertEquals(listOf(0.0, 148.0), outlines(item(530, 620), item(630, 720)).map { it.y })
        // A part of a lesson, an evening, an event beside another one, and a day without lessons have none.
        assertTrue(outlines(item(631, 720), item(1200, 1260)).isEmpty())
        assertTrue(outlines(item(630, 720), item(645, 660)).isEmpty())
        assertTrue(outlines(item(630, 720), lessons = emptyList()).isEmpty())
        val withoutRows = listOf(PersonalEventGrid.Day(listOf(item(630, 720)), emptyList(), emptyList()))
        assertEquals(listOf(emptyList()), PersonalEventGrid.outlines(withoutRows, emptyList(), 2.0, 1.0))
    }

    @Test fun filledStyleDrawsExactEventsAsBoxesWithoutAnyOutline() {
        val items = listOf(item(630, 720, "予定A"), item(630, 720, "予定B"), item(770, 960))
        val days = listOf(PersonalEventGrid.Day(items, ordinary, lessons(pairs)))
        val filled = PersonalEventGrid(days, eightRows, 2.0, 1.0, PersonalEventExactStyle.filled).days[0]
        assertBox(148.0, 146.0, filled[0], Filled(0, 2))
        assertBox(148.0, 146.0, filled[1], Filled(1, 2))
        // Also over several lessons.
        assertBox(296.0, 294.0, filled[2])
        assertEquals(listOf(emptyList()), PersonalEventGrid.outlines(days, eightRows, 2.0, 1.0, PersonalEventExactStyle.filled))
        assertEquals(3, PersonalEventGrid.outlines(days, eightRows, 2.0, 1.0)[0].size)
    }

    @Test fun widgetsNeedTheLinkTheirSwitchAndACalendar() {
        val defaults = MemoryPreferences()
        val enabled = defaults.boolean(PersonalEventSettings.enabledKey)
        val calendars = defaults.string(PersonalEventSettings.calendarsKey)
        assertFalse(PersonalEventSettings.usesWidgets(defaults))
        enabled.value = true
        calendars.value = PersonalEventSettings.encode(setOf("架空カレンダー"))
        assertFalse(PersonalEventSettings.usesWidgets(defaults), "The switch starts off")
        defaults.boolean(PersonalEventSettings.showsInWidgetsKey).value = true
        assertTrue(PersonalEventSettings.usesWidgets(defaults))
        calendars.value = PersonalEventSettings.encode(emptySet())
        assertFalse(PersonalEventSettings.usesWidgets(defaults))
        calendars.value = PersonalEventSettings.encode(setOf("架空カレンダー"))
        enabled.value = false
        assertFalse(PersonalEventSettings.usesWidgets(defaults))
    }

    @Test fun overlappingEventsShareTheWidthOnlyWhileTheyTouch() {
        assertEquals(
            listOf(Filled(0, 2), Filled(1, 2), single, single),
            styles(item(645, 690), item(660, 720), item(780, 820), item(820, 860)),
        )
        assertEquals(List(3) { Filled(it, 3) }, styles(item(540, 600), item(540, 620), item(550, 620)))
    }

    @Test fun timeOutsideTheLessonsOpensOnlyForItsEventsAndFoldsTheRest() {
        val morning = grid(listOf(item(450, 500)), emptyList()) // 7:30–8:20
        assertBox(0.0, 50.0 / 60 * 28, morning.days[0][0])
        assertEquals(50.0 / 60 * 28 + 4 + 2, morning.rowOrigins[0], 0.01)
        morning.rowOrigins.forEachIndexed { row, y -> assertEquals(ordinaryOrigins[row], y - morning.rowOrigins[0], 0.01) }

        val lunch = grid(emptyList(), listOf(item(725, 765))) // 12:05–12:45
        assertEquals(ordinaryOrigins.take(4), lunch.rowOrigins.take(4))
        val start = 296 + 5 * 28 / 60.0
        assertBox(start, 40.0 / 60 * 28, lunch.days[1][0])
        assertEquals(start + 40.0 / 60 * 28 + 5 * 28 / 60.0 + 2, lunch.rowOrigins[4], 0.01)

        val evening = grid(listOf(item(990, 1080)), listOf(item(1170, 1260))) // 16:30–18:00 and 19:30–21:00
        assertBox(592.0 + 4, 42.0, evening.days[0][0])
        assertBox(592.0 + 4 + 42 + 6, 42.0, evening.days[1][0])
        assertEquals(ordinaryOrigins, evening.rowOrigins)
        assertEquals(evening.days[1][0].bottom, evening.height, 0.01)
    }

    @Test fun anEventThatTakesTheWholeLunchBreakStaysOutOfTheLessons() {
        val value = grid(listOf(item(720, 770)))
        val box = value.days[0][0]
        assertTrue(box.y >= value.rowOrigins[3] + 72)
        assertTrue(box.height >= 23)
        assertTrue(box.bottom <= value.rowOrigins[4])
        assertEquals(single, box.style)
    }

    @Test fun shortEventsKeepTheirTimeDownToASmallMinimum() {
        // 17:00–17:10 on one day; an hour from 17:00 on another keeps its own height.
        val value = grid(listOf(item(1020, 1030)), listOf(item(1020, 1080)))
        assertBox(596.0, 6.0, value.days[0][0])
        assertBox(596.0, 28.0, value.days[1][0])
        assertEquals(15.0 / 45 * 72, firstBox(item(660, 675)).height, 0.01)
        assertEquals(5.0 / 45 * 72, firstBox(item(660, 665)).height, 0.01)
        assertEquals(6.0, firstBox(item(660, 660)).height, 0.01)
        // The height added to a short event ends where the next one starts.
        val close = grid(listOf(item(1020, 1030), item(1031, 1100))).days[0]
        assertEquals(listOf(single, single), close.map { it.style })
        assertTrue(close[0].bottom <= close[1].y + 0.01)
        assertEquals(6.0, close[0].height, 0.01)
        // A ten-minute break is drawn 2 points high; its event stays above the one that starts with the lesson.
        val breakTime = grid(listOf(item(620, 630), item(630, 645))).days[0]
        assertBox(142.0, 6.0, breakTime[0])
        assertBox(148.0, 24.0, breakTime[1])
    }

    @Test fun eventsAfterTheLessonsShareTheWidthOnlyWhenTheirTimesOverlap() {
        // 16:00–16:30 and 19:00–21:30: the folded time between them keeps them apart.
        val apart = grid(listOf(item(960, 990), item(1140, 1290))).days[0]
        assertBox(592.0, 14.0, apart[0])
        assertBox(592.0 + 14 + 6, 70.0, apart[1])
        assertEquals(listOf(Filled(0, 2), Filled(1, 2)), styles(item(960, 990), item(985, 1050)))
    }

    @Test fun eventsAcrossTheEdgeOfTheLessonsAndMidnight() {
        val value = grid(listOf(item(500, 570)), listOf(item(930, 1050)), listOf(item(1380, 1440)), listOf(item(0, 60)))
        // 8:20–9:30 ends inside the first period.
        assertEquals(value.rowOrigins[0] + 64, value.days[0][0].bottom, 0.01)
        // 15:30–17:30 starts in the eighth period and goes on below it.
        assertEquals(value.rowOrigins[7] + 24, value.days[1][0].y, 0.01)
        assertEquals(value.rowOrigins[7] + 72 + 2 + 42, value.days[1][0].bottom, 0.01)
        assertEquals(value.height, value.days[2][0].bottom, 0.01)
        assertBox(0.0, 28.0, value.days[3][0])
        assertTrue(value.days[3][0].bottom < value.days[0][0].y)
    }

    @Test fun aWeekWithoutLessonsKeepsTheOrderOfTimeWithoutRows() {
        val days = listOf(
            listOf(item(600, 720), item(1170, 1260)), listOf(item(840, 855)), listOf(item(780, 1020), item(900, 1080)),
        ).map { PersonalEventGrid.Day(it, emptyList(), emptyList()) }
        val value = PersonalEventGrid(days, emptyList(), 2.0, 1.0)
        assertTrue(value.rowOrigins.isEmpty())
        assertBox(0.0, 56.0, value.days[0][0])
        assertBox(62.0, 112.0, value.days[2][0], Filled(0, 2))
        assertBox(62.0 + 56, 84.0, value.days[2][1], Filled(1, 2))
        assertBox(62.0 + 28, 7.0, value.days[1][0])
        assertBox(62.0 + 140 + 6, 42.0, value.days[0][1])
        assertEquals(250.0, value.height, 0.01)
        assertEquals(0.0, PersonalEventGrid(emptyList(), emptyList(), 2.0, 1.0).height)
    }

    @Test fun aDayWithItsOwnClockAndRowsWithoutATimeStayInOrder() {
        // Shortened lessons on the second day; its afternoon starts earlier, and a ninth row has no time.
        val short: List<IntRange?> = listOf(530, 565, 610, 645, 730, 765, 810, 845).map { it until it + 35 }
        val nothing = listOf<IntRange?>(null)
        val value = PersonalEventGrid(
            listOf(
                PersonalEventGrid.Day(listOf(item(630, 675), item(725, 760)), ordinary + nothing, lessons(listOf(2..2))),
                PersonalEventGrid.Day(
                    listOf(item(610, 645), item(685, 725), item(900, 960)), short + nothing, lessons(listOf(2..2), short),
                ),
            ),
            List(9) { 72.0 }, 2.0, 1.0,
        )
        for (day in value.days) {
            assertBox(value.rowOrigins[2], 72.0, day[0], Frame(0, 1))
            assertTrue(day[1].y >= value.rowOrigins[3] + 72)
            assertTrue(day[1].bottom <= value.rowOrigins[4])
        }
        assertTrue(value.days[1][2].y >= value.rowOrigins[8] + 72)
    }

    @Test fun largerTextScalesEveryPartOfAnOpening() {
        val days = listOf(PersonalEventGrid.Day(listOf(item(450, 500)), ordinary, emptyList()))
        val large = PersonalEventGrid(days, List(8) { 144.0 }, 2.0, 2.0)
        assertBox(0.0, 50.0 / 60 * 56, large.days[0][0])
        assertEquals(50.0 / 60 * 56 + 8 + 2, large.rowOrigins[0], 0.01)
    }

    @Test fun calendarChoicesRoundTripAndStartEmpty() {
        assertEquals(emptySet(), PersonalEventSettings.calendars(""))
        assertEquals(emptySet(), PersonalEventSettings.calendars("broken"))
        val chosen = setOf("calendar,1", "カレンダー\"2")
        assertEquals(chosen, PersonalEventSettings.calendars(PersonalEventSettings.encode(chosen)))
    }
}
