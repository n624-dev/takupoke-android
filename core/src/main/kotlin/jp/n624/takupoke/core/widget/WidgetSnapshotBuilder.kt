package jp.n624.takupoke.core.widget

import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.changes.changeDate
import jp.n624.takupoke.core.changes.changePeriod
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.addingDays
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.common.displayWeekStart
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.common.monday
import jp.n624.takupoke.core.countdown.CountdownAutomatic
import jp.n624.takupoke.core.countdown.CountdownCard
import jp.n624.takupoke.core.countdown.CountdownNoticeTarget
import jp.n624.takupoke.core.events.SchoolEventsCoverage
import jp.n624.takupoke.core.events.SchoolEventsPayload
import jp.n624.takupoke.core.events.SchoolEventsState
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.ChangeBaseCandidate
import jp.n624.takupoke.core.mapping.ChangeComparison
import jp.n624.takupoke.core.mapping.ChangeListRow
import jp.n624.takupoke.core.mapping.ChangePresentation
import jp.n624.takupoke.core.mapping.MappingRules
import jp.n624.takupoke.core.mapping.isInternationalStudentChangeField
import jp.n624.takupoke.core.mapping.presenting
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.personal.PersonalEventsModel
import jp.n624.takupoke.core.personal.WidgetPersonalEvents
import jp.n624.takupoke.core.personal.personalEventTime
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.times.TimetableTimes
import jp.n624.takupoke.core.timetable.ChangeRange
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import jp.n624.takupoke.core.timetable.TimetableSchedule
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock
import java.time.Instant
import java.time.LocalDate

/** The values of the app's models that the widgets show, read together on the main thread. */
data class WidgetSnapshotSources(
    /** Materials and special timetables are both read. */
    val scheduleReady: Boolean,
    val countdownsLoaded: Boolean,
    /** Saved names and lesson times are read, or could not be read: the app then shows the source names. */
    val namesSettled: Boolean,
    val timesSettled: Boolean,
    val timetable: PDFAnalysis?,
    val changes: ChangeAnalysis?,
    val schoolEvents: SchoolEventsState,
    val specials: List<SpecialScheduleAnalysis>,
    val rules: MappingRules?,
    val times: TimetableTimes?,
    val countdowns: List<CountdownCard>,
    val classes: List<String>,
    /** The classes of the changes list; empty when they follow [classes]. */
    val changeClasses: List<String>,
    val international: Boolean,
    val personal: PersonalEventsModel.WidgetEvents = PersonalEventsModel.WidgetEvents.Off,
    val automaticCandidates: List<CountdownCard> = emptyList(),
)

/**
 * Builds the widgets' snapshot (#251) from the same sources, names and rules as Home and the timetable tab, for the
 * days from Monday of the shown week through 13 days after today.
 */
class WidgetSnapshotBuilder private constructor(private val input: Input) {
    /** Everything a snapshot depends on; an equal input needs no new build. */
    data class Input(
        val timetable: PDFAnalysis?,
        val changes: ChangeAnalysis?,
        val events: PDFAnalysis?,
        val specials: List<SpecialScheduleAnalysis>,
        val payloads: Map<Int, SchoolEventsPayload>,
        val rules: MappingRules?,
        val times: TimetableTimes?,
        val countdowns: List<CountdownCard>,
        val classes: List<String>,
        val changeClasses: List<String>,
        val international: Boolean,
        val today: LocalDate,
        val period: SchoolDataPeriod,
        val language: String?,
        /** Null while the widgets show no personal events (#264). */
        val personal: WidgetPersonalEvents?,
        val automaticCandidates: List<CountdownCard>,
    ) {
        /** Slow; call it on a worker thread. */
        fun build(): WidgetSnapshot = WidgetSnapshotBuilder(this).build()
    }

    sealed interface Outcome {
        data class Ready(val input: Input) : Outcome

        /** No class is selected; Home asks for one and the widgets show that the app has to be opened. */
        data object NoClass : Outcome
        data object NotReady : Outcome
    }

    private val schedule = TimetableDaySchedule(
        input.timetable, input.changes, input.events, input.specials, includesChanges = true, customTimes = input.times,
    )
    private val rules = input.rules
    private val classes = input.classes
    private val international = input.international
    private val coverage = SchoolEventsCoverage(input.payloads.keys)
    private val lastPending = input.changes?.pendingTargets(input.changeClasses)?.maxOfOrNull { it.date }

    /**
     * The day the current school-data period ends; later days are left out, so nothing of this period is shown after
     * the half-year switch (docs/private-data-lifecycle.md).
     */
    private val lastDay = input.period.endsAt?.let { TimetableDaySchedule.schoolDay(it.minusSeconds(1)) }

    private fun build(): WidgetSnapshot {
        val today = input.today
        val first = firstDay(today)
        val last = today.addingDays(LAST_DAY)
        val countdowns = mutableListOf<WidgetSnapshot.Countdown>()
        val countdownIndexes = mutableMapOf<CountdownNoticeTarget, Int>()
        val fixed = input.countdowns.filterNot { it.id == CountdownAutomatic.identity }
        val registered = fixed.mapNotNull { it.reference }.toSet()
        val dates = datesBetween(first, if (lastDay != null) minOf(last, lastDay) else last)
        val changes = Upcoming(changes(first), dates) { it.group.first().changeDate }
        val events = Upcoming(events(first), dates) { it.endDate }
        val days = dates.mapIndexed { index, day ->
            val automatic = input.automaticCandidates.firstOrNull { it.dates != null && it.dates.end >= day }
                ?.takeUnless { it.reference != null && it.reference in registered }
            val shown = CountdownCard.home(fixed + listOfNotNull(automatic), day).mapNotNull { card ->
                countdownIndexes[card.noticeTarget] ?: card.dates?.let { period ->
                    val start = period.start.iso8601
                    val end = period.end.iso8601
                    countdowns += WidgetSnapshot.Countdown(card.title, start, end, JapaneseDateDisplay.nearPeriod(start, end, today))
                    countdowns.lastIndex.also { countdownIndexes[card.noticeTarget] = it }
                }
            }
            day(day).copy(
                countdowns = shown, shortDateText = JapaneseDateDisplay.numericWithWeekday(day),
                changeCount = changes.counts[index], eventCount = events.counts[index],
            )
        }
        // The rest of the week of the period's last day, so the week widget still shows that week.
        val rest = lastDay?.let { datesBetween(maxOf(it.addingDays(1), first), minOf(it.monday.addingDays(4), last)) }.orEmpty()
        val outside = rest.map { day ->
            WidgetSnapshot.Day(
                day.iso8601, JapaneseDateDisplay.monthDayWithWeekday(day), JapaneseDateDisplay.numericWithWeekday(day),
                lessons = emptyList(), outsidePeriod = true,
            )
        }
        val personal = input.personal
        val all = days + outside
        return WidgetSnapshot(
            days = if (personal == null) all else adding(personal, all),
            changes = changes.rows.map(::change),
            events = events.rows.map {
                WidgetSnapshot.Event(it.startDate, it.endDate, JapaneseDateDisplay.nearPeriod(it.startDate, it.endDate, today), it.title)
            },
            countdowns = countdowns, language = input.language,
            personalStyle = personal?.style, personalPriority = personal?.priority,
        )
    }

    /** Keep a row once if it fits on any day. Event end dates can be out of order. */
    private class Upcoming<T>(all: List<T>, dates: List<LocalDate>, end: (T) -> String) {
        val counts = IntArray(dates.size)
        private val days = dates.map { it.iso8601 }
        val rows = all.filter { row ->
            val last = end(row)
            var keep = false
            for (index in days.indices) {
                if (days[index] > last) break
                if (counts[index]++ < WidgetSnapshot.maximumListRows) keep = true
            }
            keep
        }
    }

    private fun events(first: LocalDate) = input.payloads.toSortedMap().values.flatMap { it.events }
        .filter { it.endDate >= first.iso8601 }
        .sortedWith(compareBy({ it.startDate }, { it.endDate }, { it.title }))

    /** The events of each day, and the times of the periods in the weeks where a timed event needs its place. */
    private fun adding(personal: WidgetPersonalEvents, days: List<WidgetSnapshot.Day>): List<WidgetSnapshot.Day> {
        val dated = days.map { entry ->
            val date = LocalDate.parse(entry.day)
            val items = personal.days[date].orEmpty().map { item ->
                WidgetSnapshot.Personal(
                    item.event.title, personalEventTime(item), item.minutes?.let(WidgetSnapshot::Minutes), item.event.color,
                )
            }
            date to entry.copy(personal = items.ifEmpty { null })
        }
        // Monday to Friday, which the week widget shows.
        val periods = mutableMapOf<LocalDate, List<WidgetSnapshot.Minutes?>>()
        for (week in dated.filter { it.first < it.first.monday.addingDays(5) }.groupBy { it.first.monday }.values) {
            if (week.none { it.second.timedEvents.isNotEmpty() }) continue
            val numbers = 1..WidgetSnapshot.weekPeriodCount(week.map { it.second })
            val common = numbers.associateWith { commonPeriodTime(it, week.map { day -> day.first }) }
            for ((date, _) in week) {
                // As in the timetable: the day's own clock where it differs from the week's.
                periods[date] = numbers.map { period ->
                    val clock = commonPeriodTime(period, listOf(date)) ?: input.times?.time(date, period)
                        ?: common[period] ?: TimetableSchedule.normalPeriodTime(period)
                    TimetableDaySchedule.minuteRange(clock)?.let(WidgetSnapshot::Minutes)
                }
            }
        }
        return dated.map { (date, entry) -> periods[date]?.let { entry.copy(periods = it) } ?: entry }
    }

    private fun commonPeriodTime(period: Int, days: List<LocalDate>): String? =
        schedule.commonPeriodTime(period, days, classes, international, ::isMappedInternational)

    private fun isMappedInternational(subject: String, className: String, year: Int?): Boolean =
        rules?.isInternationalStudentChangeField(subject, className, year) == true

    /** The lessons of `day` for every selected class, as Home lists them. */
    private fun day(day: LocalDate): WidgetSnapshot.Day {
        val heading = JapaneseDateDisplay.monthDayWithWeekday(day)
        val midnight = day.dateInJapan() ?: return WidgetSnapshot.Day(day.iso8601, heading, lessons = emptyList())
        val plan = schedule.changePlan(day, classes, international, ::isMappedInternational)
        val lessons = mutableListOf<WidgetSnapshot.Lesson>()
        var hasBlocks = false
        // A change shared by several classes is listed once, as on Home.
        val seen = mutableSetOf<TimetableSchedule.ExpandedBlock>()
        for (className in classes) {
            val blocks = TimetableSchedule.positioned(plan.blocks(className, international, ::isMappedInternational)).map { it.block }
            hasBlocks = hasBlocks || blocks.isNotEmpty()
            for (block in blocks) {
                val shared = TimetableSchedule.ExpandedBlock(block)
                if (shared != null && !seen.add(shared)) continue
                val ranges = schedule.activityMinuteRanges(block, day, className)
                if (ranges.isEmpty()) continue
                lesson(block, day, className, midnight, ranges)?.let { lessons += it }
            }
        }
        val note = if (lessons.isEmpty()) {
            TimetableSchedule.fullDayEventTitle(TimetableSchedule.dayPlan(day, schedule.events), hasBlocks)
        } else {
            null
        }
        val missingChanges = if (input.changes == null) tr("時間割変更の解析結果がありません。") else null
        val missingEvents = if (!coverage.contains(day)) tr("学校行事は未取得です。") else null
        val pending = tr("対象クラスの確認が必要な時間割変更があります。")
        val lessonIssue = schedule.dayIssues(day, classes).firstOrNull()?.issue?.message
            ?: if (schedule.sourceIndex.hasPendingChangeTargets(day, classes)) pending else missingChanges ?: missingEvents
        return WidgetSnapshot.Day(
            day.iso8601, heading, lessons = lessons, note = note,
            lessonIssue = lessonIssue, eventsIssue = missingEvents,
            changesIssue = if (lastPending != null && lastPending >= day.iso8601) pending else missingChanges,
        )
    }

    /** A lesson with the same names as the Home row; canceled lessons are left out. */
    private fun lesson(
        block: GridBlock, day: LocalDate, className: String, midnight: Instant, ranges: List<IntRange>,
    ): WidgetSnapshot.Lesson? {
        val content = block.content
        if (content is GridBlock.Content.Change && content.change.isCancellation) return null
        val raw = content is GridBlock.Content.Special
        val names = names(content)
        val source = names.detailSubject.ifEmpty { tr("変更を確認") }
        val subject = TimetableDisplayText.cellSubject(
            if (raw) TimetableDisplayText.cardLine(TimetableDisplayText.kana(source)) else TimetableDisplayText.continuous(source),
        )
        val room = TimetableDisplayText.continuous(if (raw) names.room else names.cellRoom)
        val cell = cell(content)
        val clock = schedule.cardTime(block, day, className)
        val intervals = mutableListOf<WidgetSnapshot.Minutes>()
        for (range in ranges.sortedBy { it.first }) {
            val previous = intervals.lastOrNull()
            if (previous == null || previous.end < range.first) intervals += WidgetSnapshot.Minutes(range)
            else intervals[intervals.lastIndex] = previous.copy(end = maxOf(previous.end, range.last + 1))
        }
        return WidgetSnapshot.Lesson(
            className = TimetableDisplayText.className(className),
            start = midnight.plusSeconds(intervals.first().start * 60L), end = midnight.plusSeconds(intervals.last().end * 60L),
            intervals = if (intervals.size > 1) intervals else emptyList(),
            time = clock?.let(TimetableDisplayText::clockRange),
            startPeriod = block.startPeriod, endPeriod = block.endPeriod,
            subject = subject, room = room,
            changed = content is GridBlock.Content.Change,
            cell = cell,
            otherSubjects = TimetableDisplayText.shorterSpellings(subject, cell.subjects),
            otherRooms = TimetableDisplayText.shorterSpellings(room, cell.rooms),
            minutes = if (input.personal == null) null else TimetableDaySchedule.minuteRange(clock)?.let(WidgetSnapshot::Minutes),
        )
    }

    /** The names on the timetable's card and their other spellings. */
    private fun cell(content: GridBlock.Content): WidgetSnapshot.Cell {
        val subjects: List<String>
        val teacher: String
        val room: String
        when (content) {
            is GridBlock.Content.Normal -> {
                val names = content.lesson.names
                subjects = listOf(TimetableDisplayText.cellSubject(TimetableDisplayText.continuous(names.cellSubject)))
                teacher = TimetableDisplayText.continuous(names.cellTeacher)
                room = names.cellRoom
            }
            is GridBlock.Content.Special -> {
                val lesson = content.item.lesson
                subjects = listOf(TimetableDisplayText.cellSubject(TimetableDisplayText.kana(lesson.subject)))
                teacher = TimetableDisplayText.kana(lesson.teacher)
                room = lesson.room
            }
            is GridBlock.Content.Change -> {
                val names = names(content.change).after
                val source = TimetableDisplayText.cellSubject(names.cellSubject)
                val short = rules?.shortSubject(content.change, input.timetable?.lessons.orEmpty())
                    ?.let(TimetableDisplayText::cellSubject)
                subjects = if (source.isEmpty()) listOf(tr("変更を確認")) else TimetableDisplayText.changeCardSpellings(source, short)
                teacher = TimetableDisplayText.kana(names.cellTeacher)
                room = names.cellRoom
            }
        }
        val rooms = TimetableDisplayText.roomSpellings(room)
        return WidgetSnapshot.Cell(
            TimetableDisplayText.cardLine(subjects.first()), TimetableDisplayText.cardLine(teacher), rooms.first(),
            subjects.drop(1).ifEmpty { null }, rooms.drop(1).ifEmpty { null },
        )
    }

    private fun names(content: GridBlock.Content): TimetableLessonNames = when (content) {
        is GridBlock.Content.Normal -> names(content.lesson)
        is GridBlock.Content.Special -> names(content.item, content.item.lesson.className)
        is GridBlock.Content.Change -> names(content.change).after
    }

    private fun names(lesson: PDFLesson): TimetableLessonNames = rules?.applying(lesson.names, lesson.className) ?: lesson.names

    private fun names(item: TimetableSchedule.SpecialItem, className: String): TimetableLessonNames {
        val source = TimetableLessonNames(item.lesson.subject, item.lesson.teacher, item.lesson.room)
        return rules?.applying(source, className) ?: source
    }

    private fun names(change: ScheduleChange): ChangePresentation = rules?.presenting(change) ?: ChangePresentation.source(change)

    /** The same original slots and candidate order as the timetable's selection of a change. */
    private fun comparison(change: ScheduleChange): ChangeComparison {
        val day = SchoolDate(iso8601 = change.changeDate)
        val candidates = if (day == null) emptyMap() else change.detailPeriods.orEmpty().associateWith { period ->
            val slot = schedule.sourceIndex.slot(day, period, change.displayClassName, includesChanges = false)
            slot.baseLessons.map { ChangeBaseCandidate(names(it), ChangeBaseCandidate.Source.regular) } + slot.specialLessons.map {
                val source = if (it.kind == SpecialScheduleKind.exam) {
                    ChangeBaseCandidate.Source.exam
                } else {
                    ChangeBaseCandidate.Source.examReturn
                }
                ChangeBaseCandidate(names(it, change.displayClassName), source)
            }
        }
        return ChangeComparison(change, names(change), candidates)
    }

    /** The rows of the timetable changes list from the first covered day on. */
    private fun changes(first: LocalDate): List<ChangeListRow> {
        val filtered = input.changeClasses
            .flatMap { TimetableSchedule.changes(schedule.changes, it, ChangeRange.today, first, first) }
            .filter { TimetableSchedule.shouldDisplay(it, international, ::isMappedInternational) }
            .sortedWith(compareBy({ it.changeDate }, { it.firstPeriodNumber }, { it.period }, { it.displayClassName }))
        return ChangeListRow.rows(filtered, ::comparison)
    }

    private fun change(row: ChangeListRow): WidgetSnapshot.Change {
        val change = row.group.first()
        val parts = row.combinedParts ?: comparison(change).summaryParts
        return WidgetSnapshot.Change(
            day = change.changeDate,
            dateText = TimetableDisplayText.changeDate(change),
            classes = TimetableDisplayText.classNames(row.group.map { it.displayClassName }),
            period = if (change.period.isEmpty()) tr("時限未記載") else TimetableDisplayText.changePeriod(change),
            summary = ChangeComparison.text(parts.map { it.copy(text = TimetableDisplayText.kana(it.text)) }),
        )
    }

    companion object {
        /** The last day of a snapshot, counted from today. */
        private const val LAST_DAY = 13

        /**
         * Applies the same readiness gates as Home. Loading and unavailable sources must never replace the last
         * complete snapshot.
         */
        fun capture(from: WidgetSnapshotSources, at: Instant): Outcome {
            if (from.classes.isEmpty()) return Outcome.NoClass
            if (!from.scheduleReady || !from.countdownsLoaded || !from.namesSettled || !from.timesSettled) return Outcome.NotReady
            // A failed download leaves the loaded years usable.
            val events = from.schoolEvents
            if (!events.ready || events.busy) return Outcome.NotReady
            val personal = when (val calendars = from.personal) {
                PersonalEventsModel.WidgetEvents.Off -> null
                PersonalEventsModel.WidgetEvents.Pending -> return Outcome.NotReady
                is PersonalEventsModel.WidgetEvents.Events -> calendars.value
            }
            return Outcome.Ready(
                Input(
                    timetable = from.timetable, changes = from.changes, events = events.analysis, specials = from.specials,
                    payloads = events.saved.mapValues { it.value.payload }, rules = from.rules, times = from.times, countdowns = from.countdowns,
                    automaticCandidates = from.automaticCandidates,
                    classes = from.classes,
                    changeClasses = from.changeClasses.ifEmpty { from.classes }.filter { it in TimetableSchedule.selectableClasses },
                    international = from.international,
                    today = TimetableDaySchedule.schoolDay(at), period = SchoolDataPeriod.current(at),
                    language = WidgetSnapshot.displayLanguage, personal = personal,
                ),
            )
        }

        /** The Mondays of the weeks that a snapshot covers, for the personal events. */
        fun weeks(at: Instant): Set<LocalDate> {
            val today = TimetableDaySchedule.schoolDay(at)
            return listOf(0, 7, 14, 21).map { firstDay(today).addingDays(it) }.filter { it <= today.addingDays(LAST_DAY) }.toSet()
        }

        private fun firstDay(today: LocalDate): LocalDate = minOf(today.monday, today.displayWeekStart)

        private fun datesBetween(first: LocalDate, last: LocalDate): List<LocalDate> =
            generateSequence(first) { it.addingDays(1) }.takeWhile { it <= last }.toList()
    }
}
