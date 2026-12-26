package jp.n624.takupoke.core.widget

import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.addingDays
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.common.daysUntil
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.common.schoolDate
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.personal.PersonalEvent
import jp.n624.takupoke.core.personal.PersonalEventColor
import jp.n624.takupoke.core.personal.PersonalEventDay
import jp.n624.takupoke.core.personal.PersonalEventExactStyle
import jp.n624.takupoke.core.personal.PersonalEventGrid
import jp.n624.takupoke.core.personal.PersonalEventWidgetPriority
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import jp.n624.takupoke.core.common.displayWeekStart as weekStart

/**
 * What the Home Screen widgets show (#251). The app writes this small JSON; the widgets never open the database.
 * Days are school days in Japan time (yyyy-MM-dd). The app writes the days from Monday of the shown week through
 * 13 days after the day it wrote them, so the widgets keep working for a week without opening the app.
 */
@Serializable
data class WidgetSnapshot(
    @Required val version: Int = currentVersion,
    val days: List<Day>,
    /** The first changes for each covered day, in the order of the changes list. */
    val changes: List<Change> = emptyList(),
    /** The first school events still running or ahead on each covered day, by start date. */
    val events: List<Event> = emptyList(),
    val countdowns: List<Countdown> = emptyList(),
    /**
     * The app's language and region when the snapshot was written. Dates and summaries are formatted with them, so
     * after either changes the widgets ask for the app to be opened instead of mixing languages.
     */
    val language: String? = null,
    /** The user's choices for personal events; null in a snapshot without them (#264). */
    val personalStyle: PersonalEventExactStyle? = null,
    val personalPriority: PersonalEventWidgetPriority? = null,
    val personalSelection: String? = null,
) {
    @Serializable
    data class Lesson(
        /** The class name as the app displays it. */
        val className: String,
        @Serializable(with = EpochSecondSerializer::class) val start: Instant? = null,
        @Serializable(with = EpochSecondSerializer::class) val end: Instant? = null,
        /** The same time text as the Home lesson row, or null when the time is unconfirmed. */
        val time: String? = null,
        val startPeriod: Int,
        val endPeriod: Int,
        val subject: String,
        val room: String,
        val changed: Boolean,
        /** The short names on the timetable's cards, for the week widget. */
        val cell: Cell? = null,
        /** Shorter spellings to try when `subject` or `room` does not fit a list row's line, the longer first. */
        val otherSubjects: List<String>? = null,
        val otherRooms: List<String>? = null,
        /** The confirmed time as on the timetable's card, only in a snapshot with personal events (#264). */
        val minutes: Minutes? = null,
        /** Separate intervals only when the card spans a break. */
        val intervals: List<Minutes> = emptyList(),
    ) {
        val subjects: List<String> get() = listOf(subject) + otherSubjects.orEmpty()
        val rooms: List<String> get() = listOf(room) + otherRooms.orEmpty()

        /** The first spellings that fit one line together: the full subject with each room, then each shorter subject. */
        fun spellings(fits: (subject: String, room: String) -> Boolean): Spelling? {
            for (subject in subjects) for (room in rooms) if (fits(subject, room)) return Spelling(subject, room)
            return null
        }
    }

    data class Spelling(val subject: String, val room: String)

    @Serializable
    data class Cell(
        val subject: String,
        val teacher: String,
        val room: String,
        /** Spellings to try when `subject` or `room` does not fit one line, in the timetable's order. */
        val otherSubjects: List<String>? = null,
        val otherRooms: List<String>? = null,
    ) {
        val subjects: List<String> get() = listOf(subject) + otherSubjects.orEmpty()
        val rooms: List<String> get() = listOf(room) + otherRooms.orEmpty()
    }

    /** Minutes from midnight in Japan; `end` is exclusive. */
    @Serializable
    data class Minutes(val start: Int, val end: Int) {
        constructor(range: IntRange) : this(range.first, range.last + 1)

        val range: IntRange get() = start until maxOf(start, end)
    }

    /** An event of the user's calendars on one day (#264). Its place is never written. */
    @Serializable
    data class Personal(
        val title: String,
        /** 「17:00〜18:00」 or 「終日」, formatted by the app. */
        val timeText: String,
        /** null for an all-day event. */
        val minutes: Minutes? = null,
        /** The calendar's color; null when it has none. */
        val color: PersonalEventColor? = null,
    )

    @Serializable
    data class Day(
        val day: String,
        /** The day's heading, formatted by the app (JapaneseDateDisplay.monthDayWithWeekday). */
        val dateText: String = "",
        /** 「12/22（火）」 for the week widget's narrow columns. */
        val shortDateText: String? = null,
        /** Canceled lessons are left out. */
        val lessons: List<Lesson>,
        /** A full-day event title (for example a day without classes), shown when there are no lessons. */
        val note: String? = null,
        /** Indexes into `countdowns` of the ones Home shows on this day, in Home's order. */
        val countdowns: List<Int> = emptyList(),
        /**
         * A weekday after the last day of the school-data period, kept only so the week widget can show the week that
         * contains that last day; it has no lessons and no other widget uses it.
         */
        val outsidePeriod: Boolean = false,
        /** The user's calendar events, all-day ones first; null unless they are shown in the widgets (#264). */
        val personal: List<Personal>? = null,
        /** The time of each period on this day, by which the week widget places the events. */
        val periods: List<Minutes?>? = null,
        val lessonIssue: String? = null,
        val changesIssue: String? = null,
        val eventsIssue: String? = null,
        /** Totals before trimming the lists to what fits in the widget. */
        val changeCount: Int? = null,
        val eventCount: Int? = null,
    ) {
        val allDayEvents: List<Personal> get() = personal.orEmpty().filter { it.minutes == null }
        val timedEvents: List<Personal> get() = personal.orEmpty().filter { it.minutes != null }
    }

    /** A row of the timetable changes list. */
    @Serializable
    data class Change(val day: String, val dateText: String, val classes: String, val period: String, val summary: String)

    @Serializable
    data class Event(val start: String, val end: String, val dateText: String, val title: String)

    /** A countdown shown on Home, at most three. */
    @Serializable
    data class Countdown(val title: String, val start: String, val end: String, val dateText: String? = null)

    private val readable: Boolean
        get() = version == currentVersion && (language == null || language == displayLanguage)

    private fun entry(day: String): Day? =
        if (readable) days.firstOrNull { it.day == day && !it.outsidePeriod } else null

    internal fun entry(at: Instant): Day? = entry(dayString(at))

    sealed interface Today {
        /** The lessons that have not ended, the current or next one first. */
        data class Lessons(val lessons: List<Lesson>, val inProgress: Boolean, val showsClass: Boolean) : Today

        /** Every lesson of the day has ended. */
        data object Finished : Today

        /** The day has no lessons; `note` is its full-day event title, if any. */
        data class NoLessons(val note: String?) : Today

        data class Unavailable(val message: String) : Today

        /** The snapshot does not cover the day; the app has to be opened to refresh it. */
        data object Stale : Today
    }

    /** The next-lesson widget: the current or next lesson of the day and the ones after it. */
    fun upcoming(at: Instant): Today {
        val today = entry(at) ?: return Today.Stale
        val midnight = date(today.day) ?: return Today.Stale
        fun isActive(lesson: Lesson): Boolean =
            if (lesson.intervals.isEmpty()) checkNotNull(lesson.start) <= at else lesson.intervals.any {
                at >= midnight.addingMinutes(it.start) && at < midnight.addingMinutes(it.end)
            }
        // A lesson in its break gives way to another one that is being held.
        val remaining = today.lessons.filter { it.start != null && it.end != null && it.end > at }
            .sortedWith(compareBy({ !isActive(it) }, { it.start }, { it.end }))
        val next = remaining.firstOrNull() ?: return when {
            today.lessons.any { it.start == null || it.end == null } -> Today.Unavailable(NextLessonWidgetText.unconfirmedTime)
            today.note != null -> Today.NoLessons(today.note)
            today.lessonIssue != null -> Today.Unavailable(today.lessonIssue)
            today.lessons.isEmpty() -> Today.NoLessons(null)
            else -> Today.Finished
        }
        return Today.Lessons(remaining, inProgress = isActive(next), showsClass = showsClass(today))
    }

    /** The today's-timetable widget: every lesson of the day in order, or null when the day is not covered. */
    fun today(at: Instant): Day? = entry(at)?.let { day ->
        day.copy(lessons = day.lessons.sortedWith(compareBy({ it.start ?: Instant.MAX }, { it.end }, { it.startPeriod }, { it.className })))
    }

    /** A row of the today's-timetable widget. */
    data class TodayRow(val content: Content, val ended: Boolean) {
        sealed interface Content {
            data class Lesson(val lesson: WidgetSnapshot.Lesson) : Content
            data class Personal(val event: WidgetSnapshot.Personal) : Content
        }
    }

    fun showsClass(on: Day): Boolean = on.lessons.map { it.className }.distinct().size > 1

    /** The week's-timetable widget: Monday to Friday of the shown week, or null when a day is missing. */
    fun week(at: Instant): List<Day>? {
        if (!covers(at)) return null
        val monday = displayWeekStart(dayString(at)) ?: return null
        val week = (0 until 5).mapNotNull { offset -> day(monday, offset)?.let { text -> days.firstOrNull { it.day == text } } }
        return week.takeIf { it.size == 5 }
    }

    /** A card of the week widget: a lesson over its periods, in one of the lanes its overlapping lessons share. */
    data class WeekCard(
        val lesson: Lesson,
        val lane: Int,
        val laneCount: Int,
        /** Overlapping lessons that found no lane. */
        val hidden: Int = 0,
    )

    /** The rows of the week widget and the boxes of its timed events. */
    data class WeekLayout(
        /** The top of each period's row. */
        val origins: List<Double>,
        val row: Double,
        val height: Double,
        /** The boxes of each day, whose events are named by their index in `timedEvents`. */
        val boxes: List<List<PersonalEventGrid.Box>>,
    ) {
        /** The top and height of a card over some periods, with the time that opened between them. */
        fun card(start: Int, end: Int): CardPlace {
            val first = start.coerceIn(1, origins.size) - 1
            val last = maxOf(start, end).coerceIn(1, origins.size) - 1
            return CardPlace(origins[first], origins[last] + row - origins[first])
        }
    }

    data class CardPlace(val y: Double, val height: Double)

    /** The changes widget: changes on or after the day of `at`. */
    fun upcomingChanges(at: Instant): List<Change>? {
        if (!covers(at)) return null
        val today = dayString(at)
        return changes.filter { it.day >= today }.take(maximumListRows)
    }

    /** The school events widget: events that have not ended by the day of `at`. */
    fun upcomingEvents(at: Instant): List<Event>? {
        if (!covers(at)) return null
        val today = dayString(at)
        return events.filter { it.end >= today }.take(maximumListRows)
    }

    /** The phase of a countdown on a day, as on Home, without the finished one. */
    sealed interface CountdownPhase {
        /** Whole days until the start (1 or more). */
        data class Before(val days: Int) : CountdownPhase

        /** A one-day countdown on its day. */
        data object Today : CountdownPhase
        data object FirstDay : CountdownPhase
        data object InProgress : CountdownPhase
        data object LastDay : CountdownPhase
    }

    data class ShownCountdown(val countdown: Countdown, val phase: CountdownPhase)

    /** The countdown widget: the Home countdowns that have not finished, with their phase on the day of `at`. */
    fun countdowns(at: Instant): List<ShownCountdown>? {
        val today = dayString(at)
        val shown = entry(today)?.countdowns ?: return null
        return shown.mapNotNull { index ->
            val countdown = countdowns.getOrNull(index) ?: return@mapNotNull null
            val phase = when {
                countdown.end < today -> return@mapNotNull null
                countdown.start > today -> {
                    val start = SchoolDate(iso8601 = countdown.start) ?: return@mapNotNull null
                    CountdownPhase.Before(at.schoolDate.daysUntil(start))
                }
                countdown.start == countdown.end -> CountdownPhase.Today
                countdown.start == today -> CountdownPhase.FirstDay
                countdown.end == today -> CountdownPhase.LastDay
                else -> CountdownPhase.InProgress
            }
            ShownCountdown(countdown, phase)
        }
    }

    /** Whether the snapshot was written for a range that includes the day of `at`. */
    fun covers(at: Instant): Boolean = entry(at) != null

    /**
     * The times after `after` at which a widget's content changes, through the end of the next day: each midnight in
     * Japan and, for a widget that shows the current lesson, each lesson's start and end. With `events`, also when a
     * personal event of the day of `after` ends.
     */
    fun timelineDates(after: Instant, lessons: Boolean, events: Boolean = false): List<Instant> {
        if (!covers(after)) return emptyList()
        val midnights = listOf(1, 2).mapNotNull { count -> day(dayString(after), count)?.let(::date) }
        val end = midnights.lastOrNull() ?: return emptyList()
        val boundaries = if (lessons) days.flatMap { day ->
            val midnight = date(day.day) ?: return@flatMap emptyList<Instant>()
            day.lessons.flatMap { lesson ->
                if (lesson.intervals.isEmpty()) listOfNotNull(lesson.start, lesson.end)
                else lesson.intervals.flatMap { listOf(midnight.addingMinutes(it.start), midnight.addingMinutes(it.end)) }
            }
        } else emptyList()
        val ends = if (events) eventEnds(after) else emptyList()
        return (boundaries.filter { after < it && it < end } + ends + midnights).distinct().sorted()
    }

    /** When the rest of the day's events end. Of too many, some are left out; the last one always stays. */
    private fun eventEnds(after: Instant): List<Instant> {
        val day = entry(dayString(after)) ?: return emptyList()
        val midnight = date(day.day) ?: return emptyList()
        val ends = day.timedEvents.mapNotNull { event -> event.minutes?.let { midnight.addingMinutes(it.end) } }
            .distinct().filter { after < it }.sorted()
        if (ends.size <= maximumEventEnds) return ends
        return (1..maximumEventEnds).map { ends[it * ends.size / maximumEventEnds - 1] }
    }

    /** The same snapshot as the app writes while the widgets show no personal events; null when it has none. */
    fun withoutPersonalEvents(): WidgetSnapshot? {
        if (personalStyle == null && personalPriority == null && personalSelection == null && days.none { it.personal != null }) return null
        val days = days.map { day ->
            day.copy(personal = null, periods = null, lessons = day.lessons.map { it.copy(minutes = null) })
        }
        return copy(personalStyle = null, personalPriority = null, personalSelection = null, days = days)
    }

    companion object {
        const val currentVersion = 3
        internal const val maximumListRows = 20

        /** The most entries that personal events may add to a timeline. */
        const val maximumEventEnds = 12
        const val weekLanes = 2

        /** The height of a period in the app's timetable, by which its other heights are made smaller here. */
        private const val appRowHeight = 72.0

        val displayLanguage: String get() = JapaneseDateDisplay.locale.toLanguageTag()

        fun dayString(date: Instant): String = date.schoolDate.iso8601

        /** Midnight in Japan. */
        fun date(day: String): Instant? = SchoolDate(iso8601 = day)?.dateInJapan()

        fun day(day: String, adding: Int): String? = SchoolDate(iso8601 = day)?.addingDays(adding)?.iso8601

        /** Monday of the week the timetable shows on `day`: Saturday and Sunday show the next week. */
        fun displayWeekStart(day: String): String? = SchoolDate(iso8601 = day)?.weekStart?.iso8601

        /** The next midnight in Japan. */
        fun reloadDate(after: Instant): Instant =
            day(dayString(after), 1)?.let(::date) ?: after.plus(1, ChronoUnit.DAYS)

        private fun Instant.addingMinutes(minutes: Int): Instant = plusSeconds(minutes * 60L)

        /**
         * The lessons and timed events of `today(at)` in the order of their times; a lesson comes before an event that
         * starts with it.
         */
        fun todayRows(day: Day, at: Instant): List<TodayRow> {
            val midnight = date(day.day) ?: at
            val lessons = day.lessons.map {
                Triple(it.start ?: Instant.MAX, 0, TodayRow(TodayRow.Content.Lesson(it), it.end != null && it.end <= at))
            }
            val events = day.timedEvents.mapNotNull { event ->
                event.minutes?.let {
                    val ended = midnight.addingMinutes(it.end) <= at
                    Triple(midnight.addingMinutes(it.start), 1, TodayRow(TodayRow.Content.Personal(event), ended))
                }
            }
            // The sort is stable: rows at one time keep the order they have.
            return (lessons + events).sortedWith(compareBy({ it.first }, { it.second })).map { it.third }
        }

        /** The rows to show when only `count` fit, always in the order of time. */
        fun shownRows(rows: List<TodayRow>, count: Int, priority: PersonalEventWidgetPriority): List<Int> {
            if (count >= rows.size) return rows.indices.toList()
            val (ended, upcoming) = rows.indices.partition { rows[it].ended }
            return when (priority) {
                PersonalEventWidgetPriority.earliest -> rows.indices.take(count)
                // What ended last stays longest.
                PersonalEventWidgetPriority.upcoming ->
                    (ended.takeLast(maxOf(0, count - upcoming.size)) + upcoming.take(count)).sorted()
                PersonalEventWidgetPriority.lessons -> {
                    fun isLesson(index: Int) = rows[index].content is TodayRow.Content.Lesson
                    val lessons = rows.indices.filter { isLesson(it) }.take(count)
                    val free = count - lessons.size
                    val events = upcoming.filterNot { isLesson(it) }
                    val past = ended.filterNot { isLesson(it) }
                    (lessons + past.takeLast(maxOf(0, free - events.size)) + events.take(free)).sorted()
                }
            }
        }

        /** The rows of the week widget: at least 8 periods, as in the timetable (#259). */
        fun weekPeriodCount(week: List<Day>): Int = maxOf(8, week.flatMap { it.lessons }.maxOfOrNull { it.endPeriod } ?: 0)

        /**
         * The app's timetable, made smaller as a whole until it fits: the same boxes at their times, and time outside
         * the lessons that opens only for events.
         */
        fun weekLayout(week: List<Day>, height: Double, spacing: Double, style: PersonalEventExactStyle): WeekLayout {
            val periods = weekPeriodCount(week)
            val full = maxOf(1.0, (height + spacing) / periods - spacing)
            if (week.all { it.timedEvents.isEmpty() }) {
                return WeekLayout(
                    origins = List(periods) { it * (full + spacing) }, row = full,
                    height = periods * (full + spacing) - spacing, boxes = week.map { emptyList() },
                )
            }
            val days = week.map { eventDay(it, periods) }
            fun grid(row: Double) = PersonalEventGrid(days, List(periods) { row }, spacing, row / appRowHeight, style)
            val whole = grid(full)
            if (whole.height <= height + 0.01) return WeekLayout(whole.rowOrigins, full, whole.height, whole.days)
            var low = 1.0
            var high = full
            var fitting = grid(low)
            repeat(12) {
                val middle = (low + high) / 2
                val tried = grid(middle)
                if (tried.height <= height) {
                    low = middle
                    fitting = tried
                } else {
                    high = middle
                }
            }
            return WeekLayout(fitting.rowOrigins, low, fitting.height, fitting.days)
        }

        private fun eventDay(day: Day, periods: Int): PersonalEventGrid.Day {
            val noTime = PersonalEvent.Span.Timed(start = Instant.EPOCH, end = Instant.EPOCH)
            val items = day.timedEvents.mapIndexed { index, event ->
                val personal = PersonalEvent(index.toString(), event.title, calendarTitle = "", location = null, noTime, event.color)
                PersonalEventDay.Item(personal, event.minutes?.range)
            }
            // As on the app's card, a lesson of two classes has a time only when both have the same.
            val lessons = mutableListOf<Pair<Lesson, Minutes?>>()
            for (lesson in day.lessons) {
                if (lesson.startPeriod !in 1..periods || lesson.startPeriod > lesson.endPeriod) continue
                val index = lessons.indexOfFirst { sameCard(it.first, lesson) }
                if (index < 0) {
                    lessons += lesson to lesson.minutes
                } else if (lessons[index].second != lesson.minutes) {
                    lessons[index] = lessons[index].first to null
                }
            }
            return PersonalEventGrid.Day(
                items = items,
                periods = List(periods) { day.periods?.getOrNull(it)?.range },
                lessons = lessons.map { (lesson, minutes) ->
                    PersonalEventGrid.Lesson(rows = (lesson.startPeriod - 1)..(lesson.endPeriod - 1), minutes = minutes?.range)
                },
            )
        }

        /** Lessons that two classes share stand on one card. */
        private fun sameCard(first: Lesson, second: Lesson): Boolean =
            first.startPeriod == second.startPeriod && first.endPeriod == second.endPeriod && first.subject == second.subject &&
                first.room == second.room && first.cell == second.cell && first.changed == second.changed

        /**
         * The cards of a day. A lesson shared by two classes is shown once; lessons at the same periods stand side by
         * side, and the ones beyond the lanes are counted on the last lane's card they overlap.
         */
        fun weekCards(day: Day): List<WeekCard> {
            val order = compareBy<Lesson> { it.startPeriod }.thenByDescending { it.endPeriod }.thenBy { it.className }
            val lessons = mutableListOf<Lesson>()
            for (lesson in day.lessons.sortedWith(order)) if (lessons.none { sameCard(it, lesson) }) lessons += lesson
            val cards = mutableListOf<WeekCard>()
            val group = mutableListOf<Pair<Lesson, Int>>()
            var groupEnd = 0
            fun close() {
                val count = minOf(weekLanes, (group.maxOfOrNull { it.second } ?: 0) + 1)
                val shown = group.filter { it.second < weekLanes }.map { WeekCard(it.first, it.second, count) }.toMutableList()
                // A lesson has no lane only because a card in the last lane overlaps it; it is counted there.
                for ((lesson, lane) in group) {
                    if (lane < weekLanes) continue
                    val index = shown.indexOfFirst {
                        it.lane == weekLanes - 1 && it.lesson.startPeriod <= lesson.endPeriod && lesson.startPeriod <= it.lesson.endPeriod
                    }
                    if (index >= 0) shown[index] = shown[index].copy(hidden = shown[index].hidden + 1)
                }
                cards += shown
                group.clear()
            }
            for (lesson in lessons) {
                if (lesson.startPeriod > groupEnd) close()
                val used = group.filter { it.first.endPeriod >= lesson.startPeriod }.map { it.second }.toSet()
                group += lesson to generateSequence(0) { it + 1 }.first { it !in used }
                groupEnd = maxOf(groupEnd, lesson.endPeriod)
            }
            close()
            return cards
        }
    }
}

internal object EpochSecondSerializer : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("jp.n624.takupoke.EpochSecond", PrimitiveKind.LONG)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeLong(value.epochSecond)
    override fun deserialize(decoder: Decoder): Instant = Instant.ofEpochSecond(decoder.decodeLong())
}

/** The snapshot's file. iOS shares it through an App Group; here it stays in the app's own storage. */
object WidgetAppGroup {
    const val fileName = "widget-snapshot.json"

    fun encode(snapshot: WidgetSnapshot): ByteArray =
        storageJson.encodeToString(WidgetSnapshot.serializer(), snapshot).encodeToByteArray()

    /** A snapshot of another version reads as null, which shows as stale. */
    fun decode(data: ByteArray): WidgetSnapshot? =
        runCatching { storageJson.decodeFromString(WidgetSnapshot.serializer(), data.decodeToString()) }.getOrNull()
            ?.takeIf { it.version == WidgetSnapshot.currentVersion }
}

/** Only workers take [files]. The UI can invalidate and hide content under [lock] even during a stalled file operation. */
class WidgetSnapshotPublication<Revision : Any> {
    data class Removal(val success: Boolean, val changed: Boolean)
    data class Shown(val snapshot: WidgetSnapshot?, val at: Instant)

    private val files = Any()
    private val lock = Any()
    private var generation: UUID = UUID.randomUUID()
    private var published: Pair<File, Revision>? = null
    private var hidePersonal = false
    private var removing = false
    private val mutable = MutableStateFlow(Shown(null, Instant.EPOCH))
    val shown = mutable.asStateFlow()

    fun invalidate(forgetRevision: Boolean = false): UUID = synchronized(lock) {
        if (forgetRevision) published = null
        generation = UUID.randomUUID()
        generation
    }

    fun prepare(revision: Revision, at: File, generation: UUID, build: () -> WidgetSnapshot): ByteArray? {
        val last = synchronized(lock) {
            if (this.generation != generation) return null
            published
        }
        return if (last != at to revision || !at.exists()) WidgetAppGroup.encode(build()) else null
    }

    /** True only when the widgets should be drawn again. */
    fun publish(data: ByteArray, revision: Revision, at: File, generation: UUID): Boolean = synchronized(files) {
        if (synchronized(lock) { generation != this.generation }) return false
        val changed = read(at)?.contentEquals(data) != true
        if (changed && !stage(data, at)) return false
        val current = synchronized(lock) {
            if (generation == this.generation && changed) published = null
            generation == this.generation
        }
        if (!current) {
            temporary(at).delete()
            return false
        }
        if (changed && !replace(at)) return false
        pending(at).delete()
        synchronized(lock) {
            // A later build can have the same bytes, so a completed replacement still needs its redraw.
            if (generation != this.generation) return changed
            val redraw = changed || removing || hidePersonal
            published = at to revision
            hidePersonal = false
            removing = false
            redraw
        }
    }

    fun hasPendingRemoval(at: File): Boolean = pending(at).exists()

    fun hidePersonalEvents(): Unit = synchronized(lock) {
        invalidate(forgetRevision = true)
        hidePersonal = true
        val clean = mutable.value.snapshot?.withoutPersonalEvents()
        if (clean != null) mutable.value = Shown(clean, Instant.now())
    }

    /** On IO, before decoding. A new publication may already have replaced the withdrawn one. */
    fun markPersonalRemoval(at: File): Unit = synchronized(files) {
        if (synchronized(lock) { hidePersonal } && !at.renameTo(pending(at))) at.delete()
    }

    /** A null calendar decision hides events until settings load, without withdrawing them from the file. */
    fun load(at: File, classSelected: () -> Boolean = { true }, calendarAllowed: (String?) -> Boolean?): Boolean = synchronized(files) {
        if (synchronized(lock) { removing }) return false
        temporary(at).delete()
        val current = read(at)
        val data = current ?: read(pending(at))
        val snapshot = data?.let(WidgetAppGroup::decode)
        val allowed = calendarAllowed(snapshot?.personalSelection)
        val selected = classSelected()
        val clean = synchronized(lock) {
            if (removing) return false
            val strip = allowed != true || hidePersonal || current == null
            val edited = if (strip) snapshot?.withoutPersonalEvents() else null
            if (allowed == false && !hidePersonal && current != null && (edited != null || snapshot == null)) hidePersonalEvents()
            val visible = edited ?: snapshot
            mutable.value = Shown(visible.takeIf { selected }, Instant.now())
            if (data == null) return false
            if (current == null || hidePersonal) visible else null
        }
        if (clean != null) {
            if (current != null) markPersonalRemoval(at)
            val replaced = stage(WidgetAppGroup.encode(clean), at) && replace(at)
            if (replaced || delete(at).success) synchronized(lock) { hidePersonal = false }
        } else if (snapshot == null && synchronized(lock) { hidePersonal }) {
            delete(at)
        }
        pending(at).delete()
        clean != null
    }

    suspend fun remove(file: () -> File): Removal {
        val visible = synchronized(lock) {
            invalidate(forgetRevision = true)
            removing = true
            val visible = mutable.value.snapshot != null
            mutable.value = Shown(null, Instant.now())
            visible
        }
        return withContext(Dispatchers.IO) {
            val at = file()
            synchronized(files) {
                // A later class selection can publish before this worker gets the file lock.
                if (synchronized(lock) { !removing }) return@synchronized Removal(success = true, changed = false)
                val results = listOf(at, pending(at), temporary(at)).map(::delete)
                Removal(results.all { it.success }, visible || results.any { it.changed })
            }
        }
    }

    private fun delete(at: File): Removal =
        try {
            Files.delete(at.toPath())
            Removal(success = true, changed = true)
        } catch (_: NoSuchFileException) {
            Removal(success = true, changed = false)
        } catch (_: IOException) {
            Removal(success = !at.exists(), changed = false)
        }

    private fun read(file: File): ByteArray? = try {
        file.readBytes()
    } catch (_: IOException) {
        null
    }

    private fun temporary(file: File) = File(file.path + ".tmp")
    private fun pending(file: File) = File(file.path + ".pending")

    private fun stage(data: ByteArray, file: File): Boolean {
        val temporary = temporary(file)
        return try {
            temporary.writeBytes(data)
            true
        } catch (_: IOException) {
            temporary.delete()
            false
        }
    }

    private fun replace(file: File): Boolean {
        val temporary = temporary(file)
        return try {
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (_: IOException) {
            temporary.delete()
            false
        }
    }
}
