package jp.n624.takupoke.core.widget

import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.personal.PersonalEventColor
import jp.n624.takupoke.core.personal.PersonalEventExactStyle
import jp.n624.takupoke.core.personal.PersonalEventGrid
import jp.n624.takupoke.core.personal.PersonalEventSettings
import jp.n624.takupoke.core.personal.PersonalEventWidgetPriority
import jp.n624.takupoke.core.personal.PersonalEventsState
import jp.n624.takupoke.core.widget.WidgetSnapshot.CountdownPhase
import jp.n624.takupoke.core.widget.WidgetSnapshot.Today
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** #251: what the widgets show from the snapshot the app writes. */
class WidgetSnapshotTest {
    private fun withDirectory(body: suspend CoroutineScope.(File) -> Unit) = runBlocking {
        val directory = Files.createTempDirectory("widget-test").toFile()
        try {
            body(directory)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun publicationReusesOnlySuccessfulRevisionsWithAnExistingFile() = withDirectory { parent ->
        val directory = File(parent, "later")
        val file = File(directory, "fictional.json")
        val store = WidgetSnapshotPublication<Int>()
        var builds = 0
        fun publish(revision: Int): Boolean {
            val token = store.invalidate()
            val data = store.prepare(revision, file, token) {
                builds += 1
                snapshot()
            } ?: return false
            return store.publish(data, revision, file, token)
        }

        assertFalse(publish(1)) // No parent directory yet.
        directory.mkdirs()
        assertTrue(publish(1))
        assertFalse(publish(1))
        assertEquals(2, builds)
        assertFalse(publish(2)) // Identical bytes still acknowledge the new revision.
        assertFalse(publish(2))
        assertEquals(3, builds)
        file.delete()
        assertTrue(publish(2))
        assertTrue(store.remove { file }.success)
        assertTrue(publish(2))
        assertEquals(5, builds)
    }

    @Test
    fun lateWidgetBuildCannotOverwriteNewerFileOrUndoRemoval() = withDirectory { directory ->
        val file = File(directory, "fictional.json")
        val store = WidgetSnapshotPublication<Int>()
        val older = store.invalidate()
        val stale = assertNotNull(store.prepare(1, file, older) { snapshot() })
        val newer = store.invalidate()
        val current = assertNotNull(store.prepare(2, file, newer) { snapshot(count = 3) })
        assertTrue(store.publish(current, 2, file, newer))
        assertFalse(store.publish(stale, 1, file, older))
        assertContentEquals(current, file.readBytes())

        val interrupted = store.invalidate()
        store.invalidate()
        assertFalse(store.publish(stale, 1, file, interrupted))
        assertContentEquals(current, file.readBytes())
        val removing = store.invalidate()
        assertTrue(store.remove { file }.success)
        assertFalse(store.publish(stale, 1, file, removing))
        assertFalse(file.exists())
        val missing = store.invalidate()
        assertTrue(store.remove { file }.success)
        assertFalse(store.publish(stale, 1, file, missing))
        assertFalse(file.exists())
    }

    private fun time(hour: Int, minute: Int, day: Int = 21): Instant =
        assertNotNull(LocalDate.of(2026, 12, 1).plusDays(day - 1L).dateInJapan(hour, minute))

    private fun lesson(
        subject: String, start: Pair<Int, Int>, end: Pair<Int, Int>, day: Int = 21, period: Int = 1, className: String = "架空1-1",
    ) = WidgetSnapshot.Lesson(
        className = className, start = time(start.first, start.second, day), end = time(end.first, end.second, day),
        startPeriod = period, endPeriod = period + 1, subject = subject, room = "架空教室A", changed = false,
    )

    /** Monday 2026-12-21 through Sunday 2027-01-03 (14 days), with lessons only on the 21st unless given. */
    private fun snapshot(
        lessons: List<WidgetSnapshot.Lesson> = emptyList(), on: String = "2026-12-21", from: String = "2026-12-21", count: Int = 14,
    ) = WidgetSnapshot(days = (0 until count).mapNotNull { offset ->
        WidgetSnapshot.day(from, offset)?.let { WidgetSnapshot.Day(day = it, lessons = if (it == on) lessons else emptyList()) }
    })

    private fun WidgetSnapshot.changingDay(index: Int, change: (WidgetSnapshot.Day) -> WidgetSnapshot.Day) =
        copy(days = days.mapIndexed { place, day -> if (place == index) change(day) else day })

    /** Every day shows all of `countdowns` in order, as Home would with "always" lookahead. */
    private fun WidgetSnapshot.showing(vararg shown: WidgetSnapshot.Countdown) =
        copy(countdowns = shown.toList(), days = days.map { it.copy(countdowns = shown.indices.toList()) })

    private fun WidgetSnapshot.phases(at: Instant) = countdowns(at)?.map { it.phase }

    @Test
    fun showsTheCurrentOrNextLessonFollowedByTheRestAndThenTheEndOfTheDay() {
        val first = lesson("架空科目A", 8 to 50, 10 to 20)
        val second = lesson("架空科目B", 10 to 30, 12 to 0, period = 3)
        // Stored out of order; the widget orders by time.
        val snapshot = snapshot(listOf(second, first))
        assertEquals(Today.Lessons(listOf(first, second), inProgress = false, showsClass = false), snapshot.upcoming(time(7, 0)))
        assertEquals(Today.Lessons(listOf(first, second), inProgress = true, showsClass = false), snapshot.upcoming(time(9, 0)))
        assertEquals(Today.Lessons(listOf(second), inProgress = false, showsClass = false), snapshot.upcoming(time(10, 20)))
        assertEquals(Today.Finished, snapshot.upcoming(time(12, 0)))
        // The next days are covered: a day without lessons is not stale.
        assertEquals(Today.NoLessons(null), snapshot.upcoming(time(9, 0, day = 22)))
        val holiday = snapshot.changingDay(1) { it.copy(note = "架空行事") }
        assertEquals(Today.NoLessons("架空行事"), holiday.upcoming(time(9, 0, day = 22)))
    }

    @Test
    fun daysOutsideTheSnapshotOrAnotherFormatAreStale() {
        val snapshot = snapshot(listOf(lesson("架空科目A", 8 to 50, 10 to 20)))
        assertEquals(Today.Stale, snapshot.upcoming(time(23, 59, day = 20)))
        assertEquals(Today.Stale, snapshot.upcoming(time(0, 0, day = 35)))
        assertNull(snapshot.today(time(0, 0, day = 35)))
        assertNull(snapshot.upcomingChanges(time(0, 0, day = 35)))
        assertEquals(Today.Stale, snapshot.copy(version = WidgetSnapshot.currentVersion + 1).upcoming(time(9, 0)))
        // Midnight in Japan, not in the host's time zone, starts the next day.
        assertEquals("2026-12-22", WidgetSnapshot.dayString(time(0, 0, day = 22)))
        assertEquals("2026-12-21", WidgetSnapshot.dayString(time(23, 59)))
    }

    @Test
    fun classIsShownOnlyForSeveralClasses() {
        val own = lesson("架空科目A", 8 to 50, 10 to 20)
        val other = lesson("架空科目B", 9 to 0, 10 to 0, className = "架空1-2")
        val snapshot = snapshot(listOf(own, other))
        assertEquals(Today.Lessons(listOf(own, other), inProgress = false, showsClass = true), snapshot.upcoming(time(8, 0)))
        val today = assertNotNull(snapshot.today(time(8, 0)))
        assertTrue(snapshot.showsClass(today))
        assertEquals(listOf(own, other), today.lessons)
    }

    @Test
    fun weekShowsMondayToFridayAndTheNextWeekOnWeekends() {
        // Tuesday 2026-12-22 is in the week of Monday the 21st; Saturday the 26th shows the week of the 28th.
        val snapshot = snapshot(listOf(lesson("架空科目A", 8 to 50, 10 to 20, day = 28)), on = "2026-12-28")
        assertEquals(listOf("2026-12-21", "2026-12-22", "2026-12-23", "2026-12-24", "2026-12-25"),
            snapshot.week(time(9, 0, day = 22))?.map { it.day })
        assertEquals("2026-12-28", snapshot.week(time(9, 0, day = 26))?.first()?.day)
        assertEquals(1, snapshot.week(time(9, 0, day = 27))?.first()?.lessons?.size)
        assertEquals("2026-12-21", WidgetSnapshot.displayWeekStart("2026-12-25"))
        assertEquals("2026-12-28", WidgetSnapshot.displayWeekStart("2026-12-27"))
        // A week the snapshot does not fully cover is not shown.
        assertNull(snapshot(count = 3).week(time(9, 0)))
    }

    @Test
    fun weekOfThePeriodsLastDayKeepsItsLaterWeekdaysOnlyForTheWeekWidget() {
        // The period ends on Wednesday the 23rd; Thursday and Friday are kept only for the week widget.
        val snapshot = snapshot(count = 5).changingDay(3) { it.copy(outsidePeriod = true) }.changingDay(4) { it.copy(outsidePeriod = true) }
        assertEquals(5, snapshot.week(time(9, 0, day = 22))?.size)
        assertEquals(Today.NoLessons(null), snapshot.upcoming(time(9, 0, day = 23)))
        assertEquals(Today.Stale, snapshot.upcoming(time(9, 0, day = 24)))
        assertNull(snapshot.week(time(9, 0, day = 24)))
        assertNull(snapshot.week(time(9, 0, day = 25)))
        assertNull(snapshot.today(time(9, 0, day = 24)))
        assertNull(snapshot.upcomingEvents(time(9, 0, day = 24)))
    }

    @Test
    fun changesEventsAndCountdownsFromTheDayOfTheEntry() {
        val exam = WidgetSnapshot.Countdown(title = "架空試験", start = "2026-12-24", end = "2026-12-25")
        val snapshot = snapshot().copy(
            changes = listOf(
                WidgetSnapshot.Change("2026-12-21", "12/21", "架空1-1", "1限", "架空科目A"),
                WidgetSnapshot.Change("2026-12-23", "12/23", "架空1-1", "2限", "架空科目B")),
            events = listOf(
                WidgetSnapshot.Event("2026-12-20", "2026-12-22", "12/20〜12/22", "架空行事A"),
                WidgetSnapshot.Event("2026-12-24", "2026-12-24", "12/24", "架空行事B")),
        ).showing(exam)
        assertEquals(listOf("架空科目B"), snapshot.upcomingChanges(time(9, 0, day = 22))?.map { it.summary })
        assertEquals(listOf("架空行事A", "架空行事B"), snapshot.upcomingEvents(time(9, 0, day = 22))?.map { it.title })
        assertEquals(listOf("架空行事B"), snapshot.upcomingEvents(time(9, 0, day = 23))?.map { it.title })
        assertEquals(listOf<CountdownPhase>(CountdownPhase.Before(3)), snapshot.phases(time(23, 0)))
        assertEquals(listOf<CountdownPhase>(CountdownPhase.FirstDay), snapshot.phases(time(0, 0, day = 24)))
        assertEquals(listOf<CountdownPhase>(CountdownPhase.LastDay), snapshot.phases(time(0, 0, day = 25)))
        val others = snapshot.showing(
            WidgetSnapshot.Countdown(title = "架空行事", start = "2026-12-23", end = "2026-12-23"),
            WidgetSnapshot.Countdown(title = "架空期間", start = "2026-12-22", end = "2026-12-24"))
        assertEquals(listOf(CountdownPhase.Today, CountdownPhase.InProgress), others.phases(time(9, 0, day = 23)))
        assertEquals(0, snapshot.countdowns(time(0, 0, day = 26))?.size)
        // Each day shows the countdowns Home picked for it, in Home's order.
        val chosen = snapshot.copy(countdowns = listOf(exam, WidgetSnapshot.Countdown("架空行事", "2026-12-28", "2026-12-28")))
            .changingDay(1) { it.copy(countdowns = listOf(1, 0)) }.changingDay(2) { it.copy(countdowns = emptyList()) }
        assertEquals(listOf("架空行事", "架空試験"), chosen.countdowns(time(9, 0, day = 22))?.map { it.countdown.title })
        assertEquals(0, chosen.countdowns(time(9, 0, day = 23))?.size)
    }

    @Test
    fun timelineEndsWithTheNextDay() {
        val snapshot = snapshot(listOf(lesson("架空科目A", 8 to 50, 10 to 20), lesson("架空科目B", 10 to 20, 12 to 0)))
        assertEquals(listOf(time(10, 20), time(12, 0), time(0, 0, day = 22), time(0, 0, day = 23)),
            snapshot.timelineDates(time(9, 0), lessons = true))
        assertEquals(listOf(time(0, 0, day = 22), time(0, 0, day = 23)), snapshot.timelineDates(time(9, 0), lessons = false))
        assertEquals(listOf(time(0, 0, day = 23), time(0, 0, day = 24)), snapshot.timelineDates(time(0, 0, day = 22), lessons = true))
        assertEquals(time(0, 0, day = 22), WidgetSnapshot.reloadDate(time(9, 0)))
        assertEquals(time(0, 0, day = 23), WidgetSnapshot.reloadDate(time(0, 0, day = 22)))
        // Two full weeks of four lessons: at most two days of them are listed.
        val full = snapshot.copy(days = (21..31).map { day ->
            WidgetSnapshot.Day(day = "2026-12-$day", lessons = listOf(8 to 10, 11 to 12, 13 to 14, 15 to 16).map { (start, end) ->
                lesson("架空科目A", start to 0, end to 0, day = day)
            })
        })
        assertEquals(18, full.timelineDates(time(0, 0), lessons = true).size)
        // After the last day the snapshot has nothing to show; the app has to be opened.
        assertEquals(emptyList(), full.timelineDates(time(0, 0, day = 32), lessons = true))
    }

    @Test
    fun aRowTriesTheShortSubjectBeforeItCutsAnything() {
        val value = lesson("架空の長い名前の科目", 8 to 50, 10 to 20)
            .copy(room = "架空セミナー室", otherSubjects = listOf("架空テスト", "架空ﾃｽﾄ"), otherRooms = listOf("架空ｾﾐﾅｰ室"))
        // Half-width katakana count half.
        fun length(text: String) = text.fold(0) { sum, char -> sum + if (char.code in 0xFF61..0xFF9F) 1 else 2 }
        fun row(width: Int) = value.spellings { subject, room -> length(subject) + length(room) <= width }?.let { "${it.subject}/${it.room}" }
        assertEquals(
            listOf("架空の長い名前の科目/架空セミナー室", "架空の長い名前の科目/架空ｾﾐﾅｰ室", "架空テスト/架空セミナー室",
                "架空テスト/架空ｾﾐﾅｰ室", "架空ﾃｽﾄ/架空ｾﾐﾅｰ室", null),
            listOf(34, 33, 29, 23, 18, 1).map { row(it) })
    }

    @Test
    fun snapshotInAnotherLanguageIsStale() {
        val snapshot = snapshot(listOf(lesson("架空科目A", 8 to 50, 10 to 20)))
        assertNotEquals(Today.Stale, snapshot.copy(language = WidgetSnapshot.displayLanguage).upcoming(time(8, 0)))
        val other = snapshot.copy(language = "xx")
        assertEquals(Today.Stale, other.upcoming(time(8, 0)))
        assertNull(other.week(time(8, 0)))
        assertNull(other.upcomingEvents(time(8, 0)))
    }

    @Test
    fun roundTrip() {
        val snapshot = snapshot(listOf(lesson("架空科目A", 8 to 50, 10 to 20)))
            .showing(WidgetSnapshot.Countdown(title = "架空試験", start = "2026-12-24", end = "2026-12-25"))
        assertEquals(snapshot, WidgetAppGroup.decode(WidgetAppGroup.encode(snapshot)))
        assertNull(WidgetAppGroup.decode("{}".encodeToByteArray()))
        assertNull(WidgetAppGroup.decode("""{"days":[]}""".encodeToByteArray()), "A file without its version")
        assertNull(WidgetAppGroup.decode("""{"version":1,"day":"2026-12-21","lessons":[]}""".encodeToByteArray()))
        assertNull(WidgetAppGroup.decode(WidgetAppGroup.encode(snapshot.copy(version = 2))))
    }

    @Test
    fun weekCardsCoverTheirPeriodsAndShareLanesOnlyWhileTheyOverlap() {
        fun at(subject: String, periods: IntRange, className: String = "架空1-1") =
            lesson(subject, 8 to 50, 10 to 20, period = periods.first, className = className).copy(endPeriod = periods.last)
        fun cards(vararg lessons: WidgetSnapshot.Lesson) =
            WidgetSnapshot.weekCards(WidgetSnapshot.Day(day = "2026-12-21", lessons = lessons.toList())).map {
                "${it.lesson.subject}:${it.lesson.startPeriod}-${it.lesson.endPeriod} ${it.lane}/${it.laneCount} +${it.hidden}"
            }
        assertEquals(listOf("A:1-2 0/1 +0", "B:3-4 0/1 +0", "C:7-7 0/1 +0", "D:8-8 0/1 +0"),
            cards(at("B", 3..4), at("A", 1..2), at("C", 7..7), at("D", 8..8)))
        // The same lesson of two classes is one card; different ones stand side by side.
        assertEquals(listOf("A:1-2 0/1 +0"), cards(at("A", 1..2), at("A", 1..2, className = "架空1-2")))
        assertEquals(listOf("A:1-4 0/2 +0", "B:1-2 1/2 +0", "C:3-4 1/2 +0", "D:5-6 0/1 +0"),
            cards(at("A", 1..4), at("B", 1..2), at("C", 3..4), at("D", 5..6)))
        assertEquals(listOf("A:1-2 0/2 +0", "B:1-2 1/2 +1"), cards(at("A", 1..2), at("B", 1..2), at("C", 1..2)))
        assertEquals(listOf("A:1-4 0/2 +0", "B:1-2 1/2 +1", "D:3-4 1/2 +0"),
            cards(at("A", 1..4), at("B", 1..2), at("C", 1..2), at("D", 3..4)), "C is hidden beside B, not beside D")
        assertEquals(emptyList(), cards())
        val late = WidgetSnapshot.Day(day = "2026-12-21", lessons = listOf(at("E", 9..10)))
        assertEquals(10, WidgetSnapshot.weekPeriodCount(listOf(late)))
        assertEquals(8, WidgetSnapshot.weekPeriodCount(listOf(late.copy(lessons = emptyList()))))
    }

    @Test
    fun anOlderAppsSnapshotWithoutShortNamesStillReads() {
        val cell = WidgetSnapshot.Cell(subject = "架空A", teacher = "架空教員", room = "架空室")
        val value = snapshot(listOf(lesson("架空科目A", 8 to 50, 10 to 20).copy(cell = cell)))
            .changingDay(0) { it.copy(shortDateText = "12/21（月）") }
        val data = WidgetAppGroup.encode(value)
        assertEquals(value, WidgetAppGroup.decode(data))
        val json = Json.parseToJsonElement(data.decodeToString()).jsonObject
        val days = json.getValue("days").jsonArray
        val first = days[0].jsonObject
        val lesson = JsonObject(first.getValue("lessons").jsonArray[0].jsonObject - "cell")
        val changed = JsonObject(first - "shortDateText" + ("lessons" to JsonArray(listOf(lesson))))
        val older = JsonObject(json + ("days" to JsonArray(listOf(changed) + days.drop(1))))
        val old = assertNotNull(WidgetAppGroup.decode(older.toString().encodeToByteArray()))
        assertNull(old.days[0].shortDateText)
        assertNull(old.days[0].lessons[0].cell)
        assertEquals("架空科目A", old.days[0].lessons[0].subject)
    }

    @Test
    fun shortNamesKeepTheirOtherSpellings() {
        val cell = WidgetSnapshot.Cell(subject = "架空テスト科A", teacher = "架空教員", room = "架空セミナー室",
            otherSubjects = listOf("架空ﾃｽﾄ科A"), otherRooms = listOf("架空ｾﾐﾅｰ室"))
        val value = snapshot(listOf(lesson("架空科目A", 8 to 50, 10 to 20).copy(cell = cell)))
        val read = assertNotNull(WidgetAppGroup.decode(WidgetAppGroup.encode(value))?.days?.get(0)?.lessons?.get(0)?.cell)
        assertEquals(listOf("架空テスト科A", "架空ﾃｽﾄ科A"), read.subjects)
        assertEquals(listOf("架空セミナー室", "架空ｾﾐﾅｰ室"), read.rooms)
        assertEquals(listOf("架空A"), WidgetSnapshot.Cell(subject = "架空A", teacher = "", room = "").subjects)
    }

    // Personal events (#264)

    private fun event(title: String, start: Int? = null, end: Int? = null) = WidgetSnapshot.Personal(
        title = title, timeText = "架空の時刻", minutes = start?.let { WidgetSnapshot.Minutes(it, end ?: it) },
        color = PersonalEventColor(red = 0.5, green = 0.25, blue = 0.75))

    private val periods = listOf(530, 575, 630, 675, 770, 815, 870, 915).map { WidgetSnapshot.Minutes(it, it + 45) }

    /** A day with lessons in periods 1–2 and 3–4, whose cards show the time of their rows. */
    private fun eventDay(vararg events: WidgetSnapshot.Personal, day: String = "2026-12-21") = WidgetSnapshot.Day(
        day = day,
        lessons = listOf(
            lesson("架空科目A", 8 to 50, 10 to 20).copy(minutes = WidgetSnapshot.Minutes(530, 620)),
            lesson("架空科目B", 10 to 30, 12 to 0, period = 3).copy(minutes = WidgetSnapshot.Minutes(630, 720))),
        personal = events.toList(), periods = periods)

    private fun titles(rows: List<WidgetSnapshot.TodayRow>) = rows.map { row ->
        when (val content = row.content) {
            is WidgetSnapshot.TodayRow.Content.Lesson -> content.lesson.subject
            is WidgetSnapshot.TodayRow.Content.Personal -> content.event.title
        }
    }

    @Test
    fun todayRowsMixLessonsAndTimedEventsInTheOrderOfTheirTimes() {
        val day = eventDay(event("終日の予定"), event("早朝", 420, 480), event("授業と同時", 530, 620), event("夕方", 1020, 1080))
        val rows = WidgetSnapshot.todayRows(day, time(10, 20))
        assertEquals(listOf("早朝", "架空科目A", "授業と同時", "架空科目B", "夕方"), titles(rows))
        assertEquals(listOf(true, true, true, false, false), rows.map { it.ended })
        assertEquals(listOf("終日の予定"), day.allDayEvents.map { it.title })
        // A day without lessons, such as a Saturday, still has its events.
        val weekend = WidgetSnapshot.Day(day = "2026-12-26", lessons = emptyList(), personal = listOf(event("外出", 600, 660)))
        assertEquals(listOf("外出"), titles(WidgetSnapshot.todayRows(weekend, time(9, 0, day = 26))))
        assertTrue(WidgetSnapshot.todayRows(weekend.copy(personal = null), time(9, 0, day = 26)).isEmpty())
    }

    @Test
    fun rowsThatDoNotFitFollowTheChosenPriority() {
        val day = eventDay(event("早朝", 420, 480), event("昼", 725, 760), event("夕方", 1020, 1080), event("夜", 1140, 1200))
        fun shown(count: Int, priority: PersonalEventWidgetPriority, hour: Int, minute: Int = 0): List<String> {
            val rows = WidgetSnapshot.todayRows(day, time(hour, minute))
            return titles(WidgetSnapshot.shownRows(rows, count, priority).map { rows[it] })
        }
        val upcoming = PersonalEventWidgetPriority.upcoming
        val lessons = PersonalEventWidgetPriority.lessons
        // 早朝, 架空科目A, 架空科目B, 昼, 夕方, 夜.
        assertEquals(listOf("早朝", "架空科目A", "架空科目B", "昼"), shown(4, PersonalEventWidgetPriority.earliest, 12, 30))
        assertEquals(listOf("架空科目B", "昼", "夕方", "夜"), shown(4, upcoming, 12, 30), "What ended last fills the free row")
        assertEquals(listOf("早朝", "架空科目A", "架空科目B"), shown(3, upcoming, 6))
        assertEquals(listOf("夕方", "夜"), shown(2, upcoming, 22))
        assertEquals(listOf("架空科目A", "架空科目B", "昼", "夕方"), shown(4, lessons, 12, 30))
        assertEquals(listOf("架空科目A", "架空科目B", "夕方", "夜"), shown(4, lessons, 18, 30))
        assertEquals(listOf("架空科目A"), shown(1, lessons, 18, 30))
        for (priority in PersonalEventWidgetPriority.entries) {
            assertEquals(6, shown(6, priority, 12).size)
            for (count in 1..5) assertEquals(count, shown(count, priority, 12, 30).size)
        }
    }

    @Test
    fun timelineAlsoChangesWhenTodaysEventsEndButNotTooOften() {
        val value = snapshot(listOf(lesson("架空科目A", 8 to 50, 10 to 20)))
            .changingDay(0) {
                it.copy(personal = listOf(event("終日"), event("過ぎた", 420, 480), event("授業と同じ終わり", 540, 620), event("夕方", 1020, 1080)))
            }
            .changingDay(1) { it.copy(personal = listOf(event("翌日", 1020, 1080))) }
        assertEquals(listOf(time(10, 20), time(18, 0), time(0, 0, day = 22), time(0, 0, day = 23)),
            value.timelineDates(time(9, 0), lessons = true, events = true))
        assertEquals(listOf(time(10, 20), time(0, 0, day = 22), time(0, 0, day = 23)), value.timelineDates(time(9, 0), lessons = true))
        val busy = value.changingDay(0) { day -> day.copy(personal = List(40) { event("予定$it", 600 + it, 601 + it) }) }
        val dates = busy.timelineDates(time(9, 0), lessons = false, events = true)
        assertEquals(WidgetSnapshot.maximumEventEnds + 2, dates.size)
        assertTrue(time(10, 40) in dates, "The last end stays")
    }

    @Test
    fun weekLayoutIsTheAppsGridMadeSmallerToFit() {
        val height = 238.0
        fun layout(vararg events: WidgetSnapshot.Personal, style: PersonalEventExactStyle = PersonalEventExactStyle.frame) =
            WidgetSnapshot.weekLayout(listOf(eventDay(*events), eventDay(day = "2026-12-22")), height, 2.0, style)
        // Without timed events the eight rows fill the height as before.
        val plain = layout(event("終日"))
        assertEquals(28.0, plain.row, 0.01)
        assertEquals(List(8) { it * 30.0 }, plain.origins)
        assertEquals(height, plain.height, 0.01)
        assertTrue(plain.boxes.size == 2 && plain.boxes.all { it.isEmpty() })
        // An event inside a lesson needs no more room.
        val inside = layout(event("面談", 640, 660))
        assertEquals(28.0, inside.row, 0.01)
        assertTrue(inside.boxes[0][0].y > inside.origins[2])
        assertTrue(inside.boxes[0][0].bottom < inside.origins[2] + inside.row)
        // Early and evening events open time at their places, and everything still fits.
        val long = layout(event("早朝", 420, 480), event("昼", 725, 765), event("夕方", 1020, 1080), event("夜", 1200, 1290))
        assertTrue(long.row > 15 && long.row < 28)
        assertTrue(long.height <= height)
        assertTrue(long.height > height - 1, "The whole height is used")
        val boxes = long.boxes[0]
        assertTrue(boxes[0].bottom <= long.origins[0])
        assertTrue(boxes[1].y >= long.origins[3] + long.row)
        assertTrue(boxes[1].bottom <= long.origins[4])
        assertTrue(boxes[2].y >= long.origins[7] + long.row)
        assertTrue(boxes[3].y >= boxes[2].bottom)
        // Exactly a lesson: a frame as high as its card, or a box in the other style.
        val exact = layout(event("ぴったり", 630, 720))
        val card = exact.card(3, 4)
        assertEquals<PersonalEventGrid.Style>(PersonalEventGrid.Style.Frame(index = 0, count = 1), exact.boxes[0][0].style)
        assertTrue(abs(exact.boxes[0][0].y - card.y) < 0.01)
        assertTrue(abs(exact.boxes[0][0].height - card.height) < 0.01)
        assertEquals<PersonalEventGrid.Style>(PersonalEventGrid.Style.Filled(lane = 0, lanes = 1),
            layout(event("ぴったり", 630, 720), style = PersonalEventExactStyle.filled).boxes[0][0].style)
    }

    @Test
    fun aLessonOfTwoClassesIsFramedOnlyWhenBothHaveItsTime() {
        fun styles(otherEnd: Int): List<PersonalEventGrid.Style> {
            val day = eventDay(event("ぴったり", 630, 720))
            val other = day.lessons[1].copy(className = "架空1-2", minutes = WidgetSnapshot.Minutes(630, otherEnd))
            val both = day.copy(lessons = day.lessons + other)
            return WidgetSnapshot.weekLayout(listOf(both), 238.0, 2.0, PersonalEventExactStyle.frame).boxes[0].map { it.style }
        }
        assertEquals(listOf<PersonalEventGrid.Style>(PersonalEventGrid.Style.Frame(index = 0, count = 1)), styles(720))
        assertEquals(listOf<PersonalEventGrid.Style>(PersonalEventGrid.Style.Filled(lane = 0, lanes = 1)), styles(700))
    }

    @Test
    fun aWeekWithoutLessonsAndManyEventsStillFits() {
        val holiday = WidgetSnapshot.Day(day = "2026-12-21", lessons = emptyList(), note = "架空の休み",
            personal = List(12) { event("予定$it", it * 120, it * 120 + 90) }, periods = periods)
        val layout = WidgetSnapshot.weekLayout(listOf(holiday), 238.0, 2.0, PersonalEventExactStyle.frame)
        assertEquals(12, layout.boxes[0].size)
        assertTrue(layout.height <= 238)
        assertTrue(layout.row > 1)
    }

    @Test
    fun fullRemovalSuspendsBehindAReadAndHidesItsResultAtOnce() = withDirectory { directory ->
        val file = File(directory, "fictional.json")
        val store = WidgetSnapshotPublication<Int>()
        file.writeBytes(WidgetAppGroup.encode(snapshot()))
        store.load(file) { true }
        val reading = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val reader = async(Dispatchers.IO) {
            store.load(file) {
                reading.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                true
            }
        }
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            val caller = Thread.currentThread()
            val removal = async(start = CoroutineStart.UNDISPATCHED) {
                store.remove {
                    assertNotEquals(caller, Thread.currentThread())
                    file
                }
            }
            assertNull(store.shown.value.snapshot)
            assertFalse(removal.isCompleted)
            assertTrue(file.exists())
            resume.countDown()
            reader.await()
            assertTrue(removal.await().success)
            assertNull(store.shown.value.snapshot)
            assertFalse(file.exists())
        } finally {
            resume.countDown()
        }
    }

    @Test
    fun delayedRemovalCannotEraseANewerClass() = withDirectory { directory ->
        val file = File(directory, "fictional.json")
        val store = WidgetSnapshotPublication<Int>()
        val resume = CountDownLatch(1)
        val removal = async(start = CoroutineStart.UNDISPATCHED) {
            store.remove {
                check(resume.await(5, TimeUnit.SECONDS))
                file
            }
        }
        val fresh = snapshot(count = 3)
        try {
            assertTrue(store.publish(WidgetAppGroup.encode(fresh), 2, file, store.invalidate()))
        } finally {
            resume.countDown()
        }
        removal.await()
        store.load(file) { true }
        assertEquals(fresh, store.shown.value.snapshot)
    }

    @Test
    fun unconfirmedCalendarSettingsHideEventsWithoutWithdrawingThem() = withDirectory { directory ->
        val file = File(directory, "fictional.json")
        val value = snapshot().changingDay(0) { eventDay(event("架空の面談")) }
        val bytes = WidgetAppGroup.encode(value)
        file.writeBytes(bytes)
        val store = WidgetSnapshotPublication<Int>()
        store.load(file) { null }
        assertEquals(value.withoutPersonalEvents(), store.shown.value.snapshot)
        assertContentEquals(bytes, file.readBytes())
        store.load(file) { true }
        assertEquals(value, store.shown.value.snapshot)

        store.hidePersonalEvents()
        store.load(file) { null }
        assertEquals(value.withoutPersonalEvents(), WidgetAppGroup.decode(file.readBytes()))
    }

    @Test
    fun deniedCalendarAccessStripsOnlyEventsOnAnIndependentRead() = withDirectory { directory ->
        val file = File(directory, "fictional.json")
        val value = snapshot().changingDay(0) { eventDay(event("架空の面談", 600, 660)) }
        val clean = assertNotNull(value.withoutPersonalEvents())
        file.writeBytes(WidgetAppGroup.encode(value))
        val store = WidgetSnapshotPublication<Int>()
        store.load(file) { false }
        assertEquals(clean, store.shown.value.snapshot)
        assertEquals(clean, WidgetAppGroup.decode(file.readBytes()))
        store.load(file) { false }
        assertEquals(clean, store.shown.value.snapshot)
        assertEquals(clean, WidgetAppGroup.decode(file.readBytes()))
    }

    @Test
    fun removalDuringAReadCannotRestoreTheDecodedCalendar() = withDirectory { directory ->
        val file = File(directory, "fictional.json")
        val value = snapshot().changingDay(0) { eventDay(event("架空の面談")) }
        file.writeBytes(WidgetAppGroup.encode(value))
        val store = WidgetSnapshotPublication<Int>()
        store.load(file) { true }
        assertEquals(value, store.shown.value.snapshot)
        store.load(file) {
            // The reader has the old bytes when the user turns the setting off.
            store.hidePersonalEvents()
            assertEquals(value.withoutPersonalEvents(), store.shown.value.snapshot)
            true
        }
        assertEquals(value.withoutPersonalEvents(), store.shown.value.snapshot)
        assertEquals(value.withoutPersonalEvents(), WidgetAppGroup.decode(file.readBytes()))
    }

    @Test
    fun restartedReaderRejectsWithdrawnCalendarsEvenBeforeTheRename() = withDirectory { directory ->
        val file = File(directory, "fictional.json")
        val settings = PersonalEventsState(enabled = true, showsInWidgets = true, chosen = setOf("a", "b"))
        val value = snapshot().changingDay(0) { eventDay(event("架空の面談")) }
            .copy(personalSelection = PersonalEventSettings.widgetSelection(settings.chosen))
        file.writeBytes(WidgetAppGroup.encode(value))
        val original = WidgetSnapshotPublication<Int>()
        original.load(file, calendarAllowed = settings::allowsWidgetSelection)
        assertEquals(value, original.shown.value.snapshot)
        original.hidePersonalEvents()
        assertEquals(value, WidgetAppGroup.decode(file.readBytes()))
        for (changed in listOf(settings.copy(showsInWidgets = false), settings.copy(chosen = setOf("b")), settings.copy(enabled = false))) {
            file.writeBytes(WidgetAppGroup.encode(value))
            val restarted = WidgetSnapshotPublication<Int>()
            assertTrue(restarted.load(file, calendarAllowed = changed::allowsWidgetSelection))
            assertEquals(value.withoutPersonalEvents(), restarted.shown.value.snapshot)
            assertEquals(value.withoutPersonalEvents(), WidgetAppGroup.decode(file.readBytes()))
        }
    }

    @Test
    fun personalEventsStayHiddenAcrossRestartBeforeCleanupAndLateBuilds() = withDirectory { directory ->
        val file = File(directory, "fictional.json")
        val value = snapshot().changingDay(0) { eventDay(event("架空の面談", 600, 660), event("架空の旅行")) }
            .copy(personalStyle = PersonalEventExactStyle.filled, personalPriority = PersonalEventWidgetPriority.lessons)
        assertEquals(value, WidgetAppGroup.decode(WidgetAppGroup.encode(value)))
        val store = WidgetSnapshotPublication<Int>()
        val token = store.invalidate()
        val data = assertNotNull(store.prepare(1, file, token) { value })
        assertTrue(store.publish(data, 1, file, token))
        store.load(file) { true }
        val late = store.invalidate()
        store.hidePersonalEvents()
        assertEquals(value.withoutPersonalEvents(), store.shown.value.snapshot)
        store.markPersonalRemoval(file)
        assertFalse(file.exists())
        assertFalse(store.publish(data, 1, file, late))
        val restarted = WidgetSnapshotPublication<Int>()
        assertTrue(restarted.hasPendingRemoval(file))
        restarted.load(file) { true }
        assertFalse(restarted.hasPendingRemoval(file))
        assertEquals(value.withoutPersonalEvents(), restarted.shown.value.snapshot)
        assertEquals(listOf(file), directory.listFiles()!!.toList())
        val text = file.readText()
        for (word in listOf("架空の面談", "架空の旅行", "personal", "minutes", "periods")) assertFalse(word in text, word)
        assertEquals(listOf("架空科目A", "架空科目B"),
            WidgetAppGroup.decode(text.encodeToByteArray())?.days?.get(0)?.lessons?.map { it.subject })
        // The same revision is written again after they are shown again.
        val again = store.invalidate()
        assertNotNull(store.prepare(1, file, again) { value })
        assertNull(snapshot().withoutPersonalEvents())
    }

    @Test
    fun pendingCleanupCannotEraseNewlyEnabledEventsOrSurviveFullRemoval() = withDirectory { directory ->
        val file = File(directory, "fictional.json")
        val store = WidgetSnapshotPublication<Int>()
        val value = snapshot().changingDay(0) { eventDay(event("架空の面談")) }
        file.writeBytes(WidgetAppGroup.encode(value))
        store.hidePersonalEvents()
        val fresh = value.changingDay(0) { eventDay(event("架空の旅行")) }
        assertTrue(store.publish(WidgetAppGroup.encode(fresh), 2, file, store.invalidate()))
        store.markPersonalRemoval(file)
        store.load(file) { true }
        assertEquals(fresh, store.shown.value.snapshot)
        assertEquals(listOf(file), directory.listFiles()!!.toList())
        store.hidePersonalEvents()
        store.markPersonalRemoval(file)
        assertTrue(store.remove { file }.success)
        assertTrue(directory.listFiles()!!.isEmpty())
        store.load(file) { true }
        assertNull(store.shown.value.snapshot)
    }

    @Test
    fun failedCleanupDoesNotRestoreTheOriginal() = withDirectory { directory ->
        val file = File(directory, "fictional.json")
        val store = WidgetSnapshotPublication<Int>()
        val value = snapshot().changingDay(0) { eventDay(event("架空の面談")) }
        file.writeBytes(WidgetAppGroup.encode(value))
        store.hidePersonalEvents()
        store.markPersonalRemoval(file)
        val blocked = File(file.path + ".tmp")
        blocked.mkdir()
        File(blocked, "occupied").createNewFile()
        store.load(file) { true }
        assertEquals(value.withoutPersonalEvents(), store.shown.value.snapshot)
        val restarted = WidgetSnapshotPublication<Int>()
        restarted.load(file) { true }
        assertNull(restarted.shown.value.snapshot?.days?.first()?.personal)
    }

    @Test fun aLessonDuringAnotherLessonsBreakComesFirst() {
        val long = lesson("架空科目A", 10 to 30, 14 to 30, period = 3).copy(
            intervals = listOf(WidgetSnapshot.Minutes(630, 720), WidgetSnapshot.Minutes(780, 870)),
        )
        val other = lesson("架空科目B", 12 to 10, 12 to 50, className = "架空2-1")
        val alone = snapshot(listOf(long))
        assertEquals(Today.Lessons(listOf(long), true, false), alone.upcoming(time(11, 0)))
        assertEquals(Today.Lessons(listOf(long), false, false), alone.upcoming(time(12, 0)))
        assertEquals(Today.Lessons(listOf(long), true, false), alone.upcoming(time(13, 0)))
        assertEquals(Today.Finished, alone.upcoming(time(14, 30)))
        assertEquals(listOf(time(10, 30), time(12, 0), time(13, 0), time(14, 30)),
            alone.timelineDates(time(9, 0), lessons = true).take(4))
        val both = snapshot(listOf(long, other))
        assertEquals(Today.Lessons(listOf(other, long), true, true), both.upcoming(time(12, 20)))
    }

    @Test fun theLastWeekExpiresAtMidnightAfterItsFinalDay() {
        val value = snapshot(listOf(lesson("架空科目A", 8 to 50, 10 to 20)), count = 5)
            .changingDay(3) { it.copy(outsidePeriod = true) }
            .changingDay(4) { it.copy(outsidePeriod = true) }
        assertEquals(value.days, value.week(time(9, 0, day = 23)))
        assertNull(value.week(time(0, 0, day = 24)))
        assertNull(value.week(time(9, 0, day = 26)))
    }
}
