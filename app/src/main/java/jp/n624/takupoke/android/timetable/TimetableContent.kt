package jp.n624.takupoke.android.timetable

import java.time.LocalDate
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.mapping.isInternationalStudentChangeField
import jp.n624.takupoke.core.mapping.presenting
import jp.n624.takupoke.core.mapping.ChangePresentation
import jp.n624.takupoke.core.mapping.MappingRules
import jp.n624.takupoke.core.materials.MaterialRecord
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.personal.PersonalEventDay
import jp.n624.takupoke.core.personal.PersonalEventExactStyle
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.timetable.ChangeSelection
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import jp.n624.takupoke.core.timetable.TimetablePresentation
import jp.n624.takupoke.core.timetable.TimetableSchedule

/** The user's calendar events as the timetable shows them. */
data class TimetablePersonalEvents(
    val enabled: Boolean = false,
    val showsInTimetable: Boolean = false,
    val exactStyle: PersonalEventExactStyle = PersonalEventExactStyle.frame,
    val items: Map<LocalDate, List<PersonalEventDay.Item>> = emptyMap(),
) {
    fun items(day: LocalDate): List<PersonalEventDay.Item> = items[day].orEmpty()
}

/** The saved data and display choices of one timetable, without any screen state. */
class TimetableContent(
    val schedule: TimetableDaySchedule,
    val rules: MappingRules?,
    val classes: List<String>,
    val international: Boolean,
    val today: LocalDate,
    val sourceRecord: MaterialRecord? = null,
) {
    val includesChanges: Boolean get() = schedule.includesChanges
    val presentation = TimetablePresentation(schedule, rules, sourceRecord)

    val matchedByRule: (String, String, Int?) -> Boolean = { subject, className, schoolYear ->
        rules?.isInternationalStudentChangeField(subject, className, schoolYear) == true
    }

    fun shows(change: ScheduleChange): Boolean =
        schedule.visibility.shows(change) && TimetableSchedule.shouldDisplay(change, international, matchedByRule)

    fun shows(lesson: SpecialScheduleLesson): Boolean =
        schedule.visibility.shows(lesson) && TimetableSchedule.shouldDisplay(lesson, international, matchedByRule)

    private val periodTimes = HashMap<Pair<Int, List<LocalDate>>, String?>()

    /** The time of a period when all shown lessons of these days agree on it. */
    fun commonPeriodTime(period: Int, days: List<LocalDate>): String? {
        val key = period to days
        if (key !in periodTimes) {
            periodTimes[key] = schedule.commonPeriodTime(period, days, classes, international, matchedByRule)
        }
        return periodTimes[key]
    }

    fun cardTime(card: TimetableSchedule.DayCard, day: LocalDate): String? =
        card.blocks.zip(card.classNames) { block, className -> schedule.cardTime(block, day, className) }.distinct().singleOrNull()

    fun displayedDays(week: LocalDate): List<LocalDate> = TimetableSchedule.displayedDays(
        weekStart = week,
        classes = classes,
        timetable = schedule.timetable,
        changes = schedule.changes,
        events = schedule.events,
        includesChanges = includesChanges,
        isInternationalStudent = international,
        specials = schedule.specials,
        matchedByRule = matchedByRule,
        sourceIndex = schedule.sourceIndex,
        visibility = schedule.visibility,
    )

    fun dayLayout(day: LocalDate): TimetableSchedule.DayLayout = TimetableSchedule.dayLayout(
        day = day,
        classes = classes,
        timetable = schedule.timetable,
        changes = schedule.changes,
        includesChanges = includesChanges,
        events = schedule.events,
        specials = schedule.specials,
        isInternationalStudent = international,
        matchedByRule = matchedByRule,
        sourceIndex = schedule.sourceIndex,
        visibility = schedule.visibility,
    )

    fun reachableWeeks(anchor: LocalDate): ClosedRange<LocalDate> = TimetableSchedule.reachableWeekBounds(
        reference = anchor,
        classes = classes,
        timetable = schedule.timetable,
        changes = schedule.changes,
        events = schedule.events,
        includesChanges = includesChanges,
        specials = schedule.specials,
        sourceIndex = schedule.sourceIndex,
    )

    fun lessonNames(item: TimetableSchedule.SpecialItem): TimetableLessonNames {
        val lesson = item.lesson
        val printed = TimetableLessonNames(lesson.subject, lesson.teacher, lesson.room)
        return rules?.applying(printed, lesson.className, item.kind) ?: printed
    }

    fun lessonNames(lesson: PDFLesson): TimetableLessonNames = presentation.names(lesson)

    fun changeNames(change: ScheduleChange): ChangePresentation = rules?.presenting(change) ?: ChangePresentation.source(change)

    fun changeSelection(change: ScheduleChange, classes: List<String> = this.classes): ChangeSelection =
        presentation.changeSelection(change, classes)
}

fun decodeClasses(value: String): List<String> = value.split("|").filter { it.isNotEmpty() }.distinct()
