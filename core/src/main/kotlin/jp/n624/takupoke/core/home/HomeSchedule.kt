package jp.n624.takupoke.core.home

import java.time.LocalDate
import jp.n624.takupoke.core.changes.ChangeUnresolvedTargets
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.common.japanZone
import jp.n624.takupoke.core.mapping.isInternationalStudentChangeField
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.special.SpecialScheduleAvailability
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.timetable.ChangeSelection
import jp.n624.takupoke.core.timetable.InternationalStudentRule
import jp.n624.takupoke.core.timetable.LessonSelection
import jp.n624.takupoke.core.timetable.SpecialSelection
import jp.n624.takupoke.core.timetable.TimetableBoundaryClock
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import jp.n624.takupoke.core.timetable.TimetablePresentation
import jp.n624.takupoke.core.timetable.TimetableSchedule
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock

/** The lessons of one day as Home lists them, class by class, with the same decisions as the timetable. */
class HomeSchedule(
    val presentation: TimetablePresentation,
    val day: LocalDate,
    val classes: List<String>,
    private val international: Boolean,
) {
    data class ClassGroup(
        val name: String,
        /** Without the cards already listed for an earlier class. */
        val blocks: List<GridBlock>,
        /** The changes of those cards, one for each source row. */
        val sharedChanges: List<ScheduleChange>,
        val missing: List<String>,
        val pending: List<ChangeUnresolvedTargets>,
    ) {
        /** Nothing is listed and nothing explains why. */
        val isEmpty: Boolean get() = blocks.isEmpty() && sharedChanges.isEmpty() && missing.isEmpty() && pending.isEmpty()
    }

    sealed interface Selection {
        data class Lesson(val selection: LessonSelection) : Selection
        data class Special(val selection: SpecialSelection) : Selection
        data class Change(val selection: ChangeSelection) : Selection
    }

    val schedule: TimetableDaySchedule get() = presentation.schedule

    private val matchedByRule: InternationalStudentRule = { subject, className, year ->
        presentation.rules?.isInternationalStudentChangeField(subject, className, year) == true
    }

    private val blocksByClass: List<Pair<String, List<GridBlock>>> = run {
        val plan = schedule.changePlan(day, classes, international, matchedByRule)
        classes.map { name ->
            name to TimetableSchedule.positioned(plan.blocks(name, international, matchedByRule)).map { it.block }
        }
    }

    val eventTitles: List<String> get() = TimetableSchedule.events(day, schedule.events).map { it.title }

    val groups: List<ClassGroup> = run {
        val seen = mutableSetOf<TimetableSchedule.ExpandedBlock>()
        blocksByClass.map { (name, blocks) ->
            val (visible, repeated) = blocks.partition { block ->
                TimetableSchedule.ExpandedBlock(block)?.let(seen::add) ?: true
            }
            ClassGroup(
                name = name,
                blocks = visible,
                sharedChanges = ScheduleChange.distinctSourceRows(
                    repeated.mapNotNull { (it.content as? GridBlock.Content.Change)?.change },
                ),
                missing = schedule.missingMessages(day, name),
                pending = schedule.changes?.pendingTargets(listOf(name), day..day).orEmpty(),
            )
        }
    }

    /** When each card is in progress, for [HomeScheduleClock]. */
    val activityIntervals: List<TimetableBoundaryClock.Interval>
        get() {
            val midnight = day.atStartOfDay(japanZone).toInstant()
            return blocksByClass.flatMap { (name, blocks) ->
                blocks.flatMapIndexed { index, block ->
                    schedule.activityMinuteRanges(block, day, name).map { minutes ->
                        // The ranges are inclusive; a lesson ends with the start of the next minute.
                        TimetableBoundaryClock.Interval(
                            id = "$name:$index",
                            start = midnight.plusSeconds(minutes.first * 60L),
                            end = midnight.plusSeconds((minutes.last + 1) * 60L),
                        )
                    }
                }
            }
        }

    fun names(block: GridBlock): TimetableLessonNames = when (val content = block.content) {
        is GridBlock.Content.Normal -> presentation.names(content.lesson)
        is GridBlock.Content.Special -> {
            val lesson = content.item.lesson
            val printed = TimetableLessonNames(lesson.subject, lesson.teacher, lesson.room)
            presentation.rules?.applying(printed, lesson.className, content.item.kind) ?: printed
        }
        is GridBlock.Content.Change -> presentation.names(content.change).after
    }

    fun selection(block: GridBlock, className: String): Selection = when (val content = block.content) {
        is GridBlock.Content.Normal ->
            Selection.Lesson(LessonSelection(content.lesson, day, block.startPeriod, block.endPeriod, block.continuation))
        is GridBlock.Content.Special -> Selection.Special(
            SpecialSelection(content.item, block.startPeriod, block.endPeriod, schedule.cardTime(block, day, className), block.continuation),
        )
        is GridBlock.Content.Change -> selection(content.change)
    }

    fun selection(change: ScheduleChange): Selection.Change = Selection.Change(presentation.changeSelection(change, classes))
}

/**
 * Open details hold copies of lessons, so they close when this value changes: the accepted data or what Home
 * shows, but not the progress of loading.
 */
fun homeDetailRevision(
    home: HomeSchedule,
    international: Boolean,
    materials: MaterialLibraryState,
    specials: SpecialScheduleAvailability,
    timesRevision: String?,
    namesRevision: String?,
): List<Any?> = buildList {
    add(home.day)
    add(home.classes)
    add(international)
    add(home.schedule.visibility.artRevision)
    add(timesRevision)
    add(namesRevision)
    for (kind in listOf(MaterialKind.timetable, MaterialKind.changes)) {
        val source = materials.record(kind)
        add(source?.digest)
        add(source?.storedName)
    }
    for (analysis in listOf(home.schedule.timetable, home.schedule.events)) {
        add(analysis?.sourceDigest)
        add(analysis?.version)
        add(analysis?.parsedAt)
    }
    val changes = home.schedule.changes
    add(changes?.sourceDigest)
    add(changes?.version)
    add(changes?.parsedAt)
    for (kind in SpecialScheduleKind.entries) {
        val source = specials.sources[kind]
        val analysis = specials.records[kind]?.analysis
        add(source?.digest)
        add(source?.storedName)
        add(analysis?.sourceDigest)
        add(analysis?.version)
        add(analysis?.parsedAt)
    }
}
