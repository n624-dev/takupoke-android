package jp.n624.takupoke.core.widget

import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.personal.PersonalEventColor
import jp.n624.takupoke.core.personal.PersonalEventExactStyle
import jp.n624.takupoke.core.personal.PersonalEventWidgetPriority
import java.time.Instant
import java.time.LocalDate
import kotlin.math.ceil
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The iOS render check (tests/widget): every widget in every size and for its whole timeline. All names are fictional. */
class WidgetViewsTest {
    /** Latin letters half as wide as the text is high, everything else as wide. */
    private class FixedMeasure(override val fontScale: Double = 1.0) : WidgetTextMeasure {
        private fun units(char: Char) = if (char.code < 0x100 || char.code in 0xFF61..0xFF9F || char == '–') 0.55 else 1.0
        override fun width(text: String, size: Double, weight: WidgetTextWeight) = text.sumOf(::units) * size * fontScale
        override fun lineHeight(text: String, size: Double, weight: WidgetTextWeight) = size * fontScale * 1.4
        override fun lines(text: String, size: Double, weight: WidgetTextWeight, width: Double) =
            if (width <= 0) text.length else ceil(width(text, size, weight) / width).toInt()
    }

    private data class Place(val name: String, val width: Double, val height: Double)

    /** From one cell high to a tablet, with the narrow and low cells of small phones. */
    private val places = listOf(
        Place("strip-narrow", 130.0, 56.0), Place("strip", 160.0, 90.0), Place("strip-wide", 340.0, 80.0),
        Place("small-low", 130.0, 112.0), Place("small", 167.0, 167.0), Place("small-tall", 170.0, 390.0),
        Place("medium-low", 280.0, 112.0), Place("medium", 352.0, 167.0), Place("large", 352.0, 369.0),
        Place("large-tall", 340.0, 560.0), Place("extra-large", 715.0, 342.0))

    @AfterTest
    fun resetLanguage() {
        L10n.language = AppLanguage.JAPANESE
    }

    private fun date(day: Int, hour: Int, minute: Int): Instant =
        LocalDate.of(2026, 12, 1).plusDays(day - 1L).dateInJapan(hour, minute)!!

    private fun content(place: Place): Pair<Double, Double> {
        val padding = WidgetFamily.padding(place.width, place.height) * 2
        return place.width - padding to place.height - padding
    }

    private fun view(kind: WidgetKind, snapshot: WidgetSnapshot?, at: Instant, place: Place, fontScale: Double = 1.0): WidgetNode {
        val (width, height) = content(place)
        return WidgetViews(FixedMeasure(fontScale), WidgetFamily.of(place.width, place.height), width, height).view(kind, snapshot, at)
    }

    private fun texts(node: WidgetNode?): List<String> = when (node) {
        is WidgetText -> listOf(node.text)
        is WidgetRow -> node.children.flatMap(::texts)
        is WidgetColumn -> node.children.flatMap(::texts)
        is WidgetCard -> texts(node.child)
        is WidgetPlace -> texts(node.child)
        is WidgetGrid -> node.boxes.flatMap { texts(it.content) }
        is WidgetChangedSymbol, is WidgetDot, is WidgetSpace, is WidgetLine, null -> emptyList()
    }

    private fun labels(node: WidgetNode?): List<String> = when (node) {
        is WidgetText -> listOfNotNull(node.label)
        is WidgetRow -> listOfNotNull(node.label) + node.children.flatMap(::labels)
        is WidgetColumn -> listOfNotNull(node.label) + node.children.flatMap(::labels)
        is WidgetCard -> labels(node.child)
        is WidgetPlace -> labels(node.child)
        is WidgetGrid -> node.boxes.flatMap { listOfNotNull(it.label) + labels(it.content) }
        is WidgetChangedSymbol, is WidgetDot, is WidgetSpace, is WidgetLine, null -> emptyList()
    }

    private fun grid(node: WidgetNode): WidgetGrid =
        node as? WidgetGrid ?: (node as WidgetColumn).children.filterIsInstance<WidgetGrid>().single()

    @Test
    fun everyWidgetStaysInsideEverySizeForItsWholeTimeline() {
        val plain = fixture()
        val snapshots = listOf(plain, withPersonalEvents(plain), withoutRooms(withPersonalEvents(plain)))
        val now = date(21, 9, 0)
        val problems = mutableListOf<String>()
        for (language in AppLanguage.entries) {
            L10n.language = language
            for (kind in WidgetKind.entries) for (snapshot in snapshots) for (place in places) for (fontScale in listOf(1.0, 1.3, 2.0)) {
                val dates = listOf(now) + snapshot.timelineDates(now, lessons = kind.showsCurrentLesson, events = kind.showsPersonalEvents)
                for (date in dates) {
                    val node = view(kind, snapshot, date, place, fontScale)
                    val (width, height) = content(place)
                    val measured = FixedMeasure(fontScale).measure(node, width)
                    val name = "$language $kind ${place.name} $fontScale $date"
                    if (texts(node).none { it.isNotBlank() }) problems += "$name is empty"
                    assertTrue(measured.width.isFinite() && measured.height.isFinite(), "$name: $measured")
                    assertTrue(measured.width <= width + 0.5, "$name: ${measured.width} > $width")
                    if (fontScale < 2 || height > 85) assertTrue(measured.height <= height + 0.5, "$name: ${measured.height} > $height")
                    // One cell at twice the text size cannot hold a line of every list; it is cut at the edge.
                    if ((fontScale < 2 || height > 85) && measured.height > height + 0.5) problems += "$name: ${measured.height} > $height high"
                    if (measured.width > width + 0.5) problems += "$name: ${measured.width} > $width wide"
                }
            }
        }
        assertEquals(emptyList(), problems.distinctBy { it.substringBefore(" 2026") })
    }

    @Test
    fun boxesOfTheWeekStayInsideAndKeepTheirSubjects() {
        val now = date(21, 9, 0)
        for (snapshot in listOf(fixture(), withPersonalEvents(fixture()), withPersonalEvents(fixture()).copy(personalStyle = PersonalEventExactStyle.filled))) {
            for (place in places.filter { it.name.startsWith("large") || it.name.startsWith("extra") }) {
                val grid = grid(view(WidgetKind.weekTimetable, snapshot, now, place))
                assertTrue(grid.boxes.isNotEmpty())
                for (box in grid.boxes) {
                    assertTrue(box.x >= -0.01 && box.y >= -0.01 && box.width > 0 && box.height > 0, "$box")
                    assertTrue(box.x + box.width <= grid.width + 0.5 && box.y + box.height <= grid.height + 0.5, "$box")
                }
                val cards = grid.boxes.filter { it.shape is WidgetShape.Card }
                assertEquals(20, cards.size)
                for (card in cards) assertTrue(texts(card.content).first().isNotEmpty())
            }
        }
    }

    @Test
    fun aLargeListShowsTheWholeDayWithTeachersAndTheMediumOneKeepsOneLinePerLesson() {
        val now = date(21, 9, 0)
        val large = texts(view(WidgetKind.todayTimetable, fixture(), now, places.first { it.name == "large" }))
        for (subject in listOf("架空の科目A", "架空の科目B", "架空の科目C", "架空の長い科目名D")) assertTrue(subject in large, "$large")
        assertTrue(large.any { "架空教員" in it })
        assertFalse(large.any { it.startsWith("ほか") })
        val medium = view(WidgetKind.nextLesson, fixture(), now, places.first { it.name == "medium" })
        assertTrue(NextLessonWidgetText.inProgress in texts(medium))
        assertTrue("架空の科目A" in texts(medium))
        assertFalse(texts(medium).any { "架空教員" in it })
    }

    private fun nodes(node: WidgetNode): List<WidgetNode> = listOf(node) + when (node) {
        is WidgetRow -> node.children.flatMap(::nodes)
        is WidgetColumn -> node.children.flatMap(::nodes)
        is WidgetPlace -> nodes(node.child)
        else -> emptyList()
    }

    @Test
    fun largeListsFillTheHeightWithLinesBetweenTheirRows() {
        val now = date(21, 9, 0)
        for (kind in listOf(WidgetKind.nextLesson, WidgetKind.todayTimetable, WidgetKind.timetableChanges, WidgetKind.schoolEvents)) {
            for (place in places.filter { it.name == "large" || it.name == "extra-large" }) {
                val node = view(kind, fixture(), now, place)
                val (width, height) = content(place)
                val used = FixedMeasure().measure(node, width).height
                assertTrue(used >= height * 0.9, "$kind ${place.name}: $used of $height")
                assertTrue(nodes(node).any { it is WidgetLine }, "$kind ${place.name}")
            }
        }
    }

    @Test
    fun fewRowsStayTogetherAtTheTop() {
        val place = places.first { it.name == "large-tall" }
        val snapshot = fixture()
        val few = snapshot.copy(events = snapshot.events.take(2))
        val rows = nodes(view(WidgetKind.schoolEvents, few, date(21, 9, 0), place)).filterIsInstance<WidgetPlace>()
        assertEquals(2, rows.size)
        assertEquals(rows[0].height, rows[1].height)
        assertTrue(rows.all { it.height <= 84 * 25.0 / 15 + 0.01 }, "$rows")
    }

    @Test
    fun todayHasNoHeadingWhereItsPlaceIsNeededForRows() {
        val now = date(21, 9, 0)
        for (place in places) {
            val shown = texts(view(WidgetKind.todayTimetable, fixture(), now, place))
            if (WidgetFamily.of(place.width, place.height) >= WidgetFamily.medium) {
                assertFalse(NextLessonWidgetText.todayName in shown, place.name)
            }
        }
        val small = view(WidgetKind.todayTimetable, fixture(), now, places.first { it.name == "small-tall" })
        assertTrue(NextLessonWidgetText.todayName in texts(small))
    }

    @Test
    fun theExtraLargeNextLessonStandsBesideTheLaterOnes() {
        val place = places.first { it.name == "extra-large" }
        val node = view(WidgetKind.nextLesson, fixture(), date(21, 9, 0), place)
        fun split(node: WidgetNode) = nodes(node).filterIsInstance<WidgetLine>().any { it.height > 100 }
        assertTrue(split(node))
        for (text in listOf(NextLessonWidgetText.inProgress, NextLessonWidgetText.later, "架空の科目A", "架空の長い科目名D", "架空教員")) {
            assertTrue(text in texts(node), "$text: ${texts(node)}")
        }
        val last = view(WidgetKind.nextLesson, fixture(), date(21, 15, 0), place)
        assertFalse(split(last))
        assertFalse(NextLessonWidgetText.later in texts(last))
        assertTrue("架空の長い科目名D" in texts(last))
    }

    /** Two columns once left out a last row that had a place beside another one. */
    @Test
    fun twoColumnsShowAnOddCountCompletely() {
        val place = places.first { it.name == "extra-large" }
        val snapshot = fixture()
        for (count in listOf(1, 5, 13, 17)) {
            val events = (1..count).map { WidgetSnapshot.Event("2026-12-25", "2026-12-25", "12月25日", "架空行事$it") }
            val node = view(WidgetKind.schoolEvents, snapshot.copy(events = events), date(21, 9, 0), place)
            val names = texts(node).filter { it.startsWith("架空行事") }
            assertEquals(events.take(14).map { it.title }, names)
            assertEquals(if (count > 14) listOf(NextLessonWidgetText.moreLessons(count - 14)) else emptyList(), texts(node).filter { it.startsWith("ほか") })
        }
    }

    @Test
    fun theFirstLessonKeepsItsTimeAndClassBesideManyTeachers() {
        val lesson = withoutRooms(withPersonalEvents(fixture())).days.first().lessons[1]
        for (width in listOf(222.0, 312.0, 324.0, 687.0)) for (fontScale in listOf(1.0, 1.3, 1.667, 2.0)) {
            val measure = FixedMeasure(fontScale)
            for (showsClass in listOf(true, false)) {
                val node = LargeRows(measure, LessonRows(measure, width, small = false)).first(lesson, showsClass)
                val parts = nodes(node).filterIsInstance<WidgetText>()
                val time = parts.single { lesson.time!! in it.text }
                assertFalse(measure.measure(time, width).cut, "$width $fontScale: $time")
                assertEquals(showsClass, parts.any { it.text == lesson.className })
                val teachers = parts.filter { (it.label ?: it.text) == lesson.cell!!.teacher }
                for (teacher in teachers) assertTrue(measure.width(teacher.text, teacher.size, teacher.weight) >= 32, "$teacher")
                val (rows, single) = nodes(node).filter { it is WidgetRow || it is WidgetText }.partition { it is WidgetRow }
                assertTrue(rows.none { measure.measure(it, width).cut }, "$width $fontScale: $rows")
                assertTrue(single.isNotEmpty())
            }
        }
    }

    @Test
    fun oneLineLessonsAnnounceTheChangeOnceWithTheFullSubject() {
        val lessons = fixture().days.first().lessons
        val changed = lessons[1]
        val rows = LessonRows(FixedMeasure(), 340.0, small = true)
        for (language in AppLanguage.entries) {
            L10n.language = language
            val row = WidgetSnapshot.TodayRow(WidgetSnapshot.TodayRow.Content.Lesson(changed), ended = false)
            for (node in listOf(rows.compact(changed, false), rows.later(listOf(changed), 1), rows.short(row, 0, true))) {
                val spoken = labels(node).single { NextLessonWidgetText.changed in it }
                assertTrue(changed.subject in spoken)
                assertFalse(texts(node).contains(NextLessonWidgetText.changed))
            }
            assertFalse(labels(rows.compact(lessons.first(), false)).any { NextLessonWidgetText.changed in it })
        }
    }

    @Test
    fun theNextLessonIsNeverReplacedByLaterOnes() {
        val now = date(21, 9, 0)
        for (place in places) for (fontScale in listOf(1.0, 1.3, 2.0)) {
            val node = view(WidgetKind.nextLesson, fixture(), now, place, fontScale)
            val shown = texts(node) + labels(node)
            assertTrue(shown.any { "科目A" in it || "架空科A" in it }, "${place.name} $fontScale: $shown")
        }
    }

    @Test
    fun englishLeavesOutTheWordPeriodsOnlyWhereTheTimeWouldBeCut() {
        L10n.language = AppLanguage.ENGLISH
        val now = date(21, 9, 0)
        val narrow = view(WidgetKind.nextLesson, fixture(), now, Place("narrow", 130.0, 180.0))
        assertTrue(texts(narrow).any { it.startsWith("1–2") }, "${texts(narrow)}")
        assertTrue(labels(narrow).any { it.startsWith("Periods 1–2") })
        val wide = view(WidgetKind.nextLesson, fixture(), now, Place("wide", 240.0, 180.0))
        assertTrue(texts(wide).any { it.startsWith("Periods 1–2") }, "${texts(wide)}")
    }

    @Test
    fun oldDataAndMissingFilesAskToOpenTheApp() {
        val place = places.first { it.name == "medium" }
        for (kind in WidgetKind.entries) {
            assertTrue(NextLessonWidgetText.stale in texts(view(kind, null, date(21, 9, 0), place)), "$kind")
            assertTrue(NextLessonWidgetText.stale in texts(view(kind, fixture(), date(60, 9, 0), place)), "$kind")
        }
    }

    @Test
    fun eachEmptyWidgetNamesItsMissingSource() {
        val snapshot = fixture()
        val missing = snapshot.days.first().copy(
            lessons = emptyList(), lessonIssue = "架空の時間割", changesIssue = "架空の変更", eventsIssue = "架空の行事",
        )
        val empty = snapshot.copy(days = listOf(missing) + snapshot.days.drop(1), changes = emptyList(), events = emptyList())
        val now = date(21, 9, 0)
        val place = places.first { it.name == "large" }
        for (kind in listOf(WidgetKind.nextLesson, WidgetKind.todayTimetable, WidgetKind.weekTimetable)) {
            val shown = texts(view(kind, empty, now, place))
            assertTrue("架空の時間割" in shown)
            assertFalse(NextLessonWidgetText.noLessons in shown)
        }
        assertTrue("架空の変更" in texts(view(WidgetKind.timetableChanges, empty, now, place)))
        assertTrue("架空の行事" in texts(view(WidgetKind.schoolEvents, empty, now, place)))
    }

    @Test
    fun remainingCountsIncludeRowsOutsideTheStoredWindow() {
        val snapshot = fixture()
        val counted = snapshot.copy(
            days = snapshot.days.map { it.copy(changeCount = 27, eventCount = 32) },
            events = snapshot.events.take(1), changes = snapshot.changes.take(1),
        )
        val now = date(21, 9, 0)
        val place = places.first { it.name == "large" }
        assertTrue(NextLessonWidgetText.moreLessons(26) in texts(view(WidgetKind.timetableChanges, counted, now, place)))
        assertTrue(NextLessonWidgetText.moreLessons(31) in texts(view(WidgetKind.schoolEvents, counted, now, place)))
    }

    @Test
    fun theNextDrawingFollowsThePlacedWidgets() {
        val snapshot = withPersonalEvents(fixture())
        val now = date(21, 9, 0)
        assertNull(nextWidgetChange(snapshot, now, emptySet()))
        assertEquals(date(22, 0, 0), nextWidgetChange(snapshot, now, setOf(WidgetKind.weekTimetable, WidgetKind.countdown)))
        assertEquals(date(21, 10, 20), nextWidgetChange(snapshot, now, setOf(WidgetKind.nextLesson, WidgetKind.countdown)))
        assertEquals(date(21, 17, 30), nextWidgetChange(snapshot, date(21, 16, 0), setOf(WidgetKind.todayTimetable)))
        assertEquals(date(22, 0, 0), nextWidgetChange(null, now, setOf(WidgetKind.nextLesson)))
    }

    // Fictional data

    private fun clock(minute: Int) = "%02d:%02d".format(minute / 60, minute % 60)

    /** The same weeks with events before, between, exactly on, across and after the lessons, and all-day ones. */
    private fun withPersonalEvents(plain: WidgetSnapshot): WidgetSnapshot {
        val purple = PersonalEventColor(red = 0.6, green = 0.3, blue = 0.8)
        val green = PersonalEventColor(red = 0.2, green = 0.65, blue = 0.3)
        val red = PersonalEventColor(red = 0.85, green = 0.2, blue = 0.2)
        fun timed(title: String, start: Int, end: Int, color: PersonalEventColor?) =
            WidgetSnapshot.Personal(title, "${clock(start)}〜${clock(end)}", WidgetSnapshot.Minutes(start, end), color)
        fun allDay(title: String, color: PersonalEventColor?) = WidgetSnapshot.Personal(title, "終日", null, color)
        val events = listOf(
            listOf(allDay("架空の準備期間", purple), allDay("架空旅行", green), timed("架空の朝練習", 450, 510, green),
                timed("架空面談", 630, 720, purple), timed("架空通院", 990, 1050, red), timed("架空の長い名前の夜の予定", 1200, 1290, green)),
            listOf(timed("架空講習", 530, 620, purple), timed("架空説明会", 530, 620, red), timed("架空見学", 530, 620, green),
                timed("架空の昼休み", 725, 765, null)),
            listOf(allDay("架空の準備期間", purple), allDay("架空旅行", green), allDay("架空の当番", red), timed("架空の実習", 530, 720, red)),
            listOf(timed("架空の会議", 640, 700, purple), timed("架空の相談", 670, 760, green), timed("架空連絡", 1080, 1085, red)),
            listOf(timed("架空の外出", 600, 860, green), timed("架空の夕食", 1110, 1200, null)),
            listOf(allDay("架空旅行", green), timed("架空の部活動", 540, 720, purple), timed("架空の買い物", 840, 900, red)),
            emptyList())
        val periods = listOf(530, 575, 630, 675, 770, 815, 870, 915).map { WidgetSnapshot.Minutes(it, it + 45) }
        val days = plain.days.mapIndexed { index, day ->
            day.copy(personal = events[index % 7], periods = periods, lessons = day.lessons.map { lesson ->
                lesson.copy(minutes = WidgetSnapshot.Minutes(periods[lesson.startPeriod - 1].start, periods[lesson.startPeriod].end))
            })
        }
        // One lesson of a single period with an event at exactly its time: the lowest framed card.
        val last = days[3].lessons.last().copy(endPeriod = 7, minutes = WidgetSnapshot.Minutes(870, 915))
        val thursday = days[3].copy(lessons = days[3].lessons.dropLast(1) + last,
            personal = days[3].personal.orEmpty() + timed("架空の発表", 870, 915, green))
        return plain.copy(days = days.mapIndexed { index, day -> if (index == 3) thursday else day },
            personalStyle = PersonalEventExactStyle.frame, personalPriority = PersonalEventWidgetPriority.upcoming)
    }

    private fun withoutRooms(plain: WidgetSnapshot) = plain.copy(days = plain.days.map { day ->
        day.copy(lessons = day.lessons.map { lesson ->
            val teacher = if (lesson.startPeriod == 3) "架空教員A,架空教員B,架空教員C,架空教員D,架空教員E" else lesson.cell!!.teacher
            lesson.copy(room = "", otherRooms = null, cell = lesson.cell!!.copy(teacher = teacher, room = "", otherRooms = null))
        })
    })

    /** Two weeks from Monday 2026-12-21 with four lessons on every weekday. */
    private fun fixture(): WidgetSnapshot {
        val starts = listOf(530, 630, 770, 870)
        val names = listOf(Triple("架空の科目A", "架空科A", "架空科A"), Triple("架空の科目B", "架空科B", "架空科B"),
            Triple("架空の科目C", "架空科C", "架空科C"), Triple("架空の長い科目名D", "テストD", "ﾃｽﾄD"))
        val rooms = listOf("架空室" to "架空室", "" to "", "テスト室" to "ﾃｽﾄ室", "サンプルテストルーム" to "ｻﾝﾌﾟﾙﾃｽﾄﾙｰﾑ")
        fun lesson(day: Int, index: Int): WidgetSnapshot.Lesson {
            val start = starts[index]
            val end = start + 90
            val (full, short, half) = names[index]
            val (room, halfRoom) = rooms[index]
            val otherRooms = if (room.isEmpty()) null else listOf(halfRoom)
            return WidgetSnapshot.Lesson(
                className = "架空3-1", start = date(day, start / 60, start % 60), end = date(day, end / 60, end % 60),
                time = "${clock(start)}〜${clock(end)}", startPeriod = index * 2 + 1, endPeriod = index * 2 + 2, subject = full, room = room,
                changed = index == 1, otherSubjects = listOf(short, half).distinct(), otherRooms = otherRooms,
                cell = WidgetSnapshot.Cell(short, "架空教員", room, if (short == half) null else listOf(half), otherRooms))
        }
        val days = (21..34).map { day ->
            val date = LocalDate.of(2026, 12, 1).plusDays(day - 1L)
            val label = "${date.monthValue}/${date.dayOfMonth}"
            val lessons = if ((day - 21) % 7 < 5) List(4) { lesson(day, it) } else emptyList()
            WidgetSnapshot.Day(day = date.toString(), dateText = label, shortDateText = label, lessons = lessons, countdowns = listOf(0, 1))
        }
        fun event(title: String, start: Int, end: Int = start) = WidgetSnapshot.Event("2026-12-$start", "2026-12-$end",
            if (start == end) "12月${start}日" else "12月${start}日〜12月${end}日", title)
        return WidgetSnapshot(
            days = days,
            changes = (22..29).map { WidgetSnapshot.Change("2026-12-$it", "12月${it}日", "架空3-1", "3〜4限", "架空の科目B → 架空の長い科目名D") },
            events = listOf(event("架空行事A", 25), event("架空行事B", 26), event("架空の長い行事C", 26, 30), event("架空行事D", 28),
                event("架空行事E", 29), event("架空行事F", 30)),
            countdowns = listOf(
                WidgetSnapshot.Countdown("架空の期間A", "2026-12-26", "2026-12-30", "12月26日〜12月30日"),
                WidgetSnapshot.Countdown("架空の行事日B", "2026-12-31", "2026-12-31", "12月31日")))
    }
}
