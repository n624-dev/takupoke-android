package jp.n624.takupoke.core.timetable

import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.mapping.ChangeBaseCandidate
import jp.n624.takupoke.core.mapping.ChangeComparison
import jp.n624.takupoke.core.mapping.ChangePresentation
import jp.n624.takupoke.core.mapping.MappingRules
import jp.n624.takupoke.core.mapping.presenting
import jp.n624.takupoke.core.materials.MaterialRecord
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.TimetableLessonNames

/** What the lesson and change details show, with the full names of the name data in use ([rules]). */
class TimetablePresentation(
    val schedule: TimetableDaySchedule,
    val rules: MappingRules?,
    private val sourceRecord: MaterialRecord? = null,
) {
    private class Original(val period: Int, val slot: TimetableSchedule.Slot)

    val displayedSourceDate: Instant?
        get() {
            val analysis = schedule.changes ?: return null
            analysis.sourceModifiedAt?.let { return it }
            return sourceRecord
                ?.takeIf { it.digest == analysis.sourceDigest && it.originalName == analysis.sourceName }
                ?.sourceModifiedAt
        }

    fun normalTime(start: Int, end: Int): String = schedule.normalTime(start, end)

    fun names(lesson: PDFLesson): TimetableLessonNames = rules?.applying(lesson.names, lesson.className) ?: lesson.names

    fun names(change: ScheduleChange): ChangePresentation = rules?.presenting(change) ?: ChangePresentation.source(change)

    /** The comparison alone, without searching every change for related ones. */
    fun comparison(change: ScheduleChange): ChangeComparison = comparison(change, originals(change))

    fun changeSelection(change: ScheduleChange, classes: List<String>): ChangeSelection {
        val originals = originals(change)
        val day = SchoolDate(iso8601 = change.changeDate)
        return ChangeSelection(
            change = change,
            baseLessons = originals.flatMap { it.slot.baseLessons },
            baseSpecialLessons = originals.flatMap { it.slot.specialLessons },
            relatedChanges = if (day == null) emptyList() else schedule.relatedChanges(change, day, classes),
            comparison = comparison(change, originals),
        )
    }

    private fun originals(change: ScheduleChange): List<Original> {
        val day = SchoolDate(iso8601 = change.changeDate) ?: return emptyList()
        return change.detailPeriods.orEmpty().map { period ->
            Original(period, schedule.sourceIndex.slot(day, period, change.displayClassName, includesChanges = false))
        }
    }

    private fun comparison(change: ScheduleChange, originals: List<Original>): ChangeComparison =
        ChangeComparison(change, names(change), originals.associate { it.period to candidates(change, it.slot) })

    private fun candidates(change: ScheduleChange, slot: TimetableSchedule.Slot): List<ChangeBaseCandidate> =
        slot.baseLessons.map { ChangeBaseCandidate(names(it), ChangeBaseCandidate.Source.regular) } +
            slot.specialLessons.map { item ->
                val printed = TimetableLessonNames(item.lesson.subject, item.lesson.teacher, item.lesson.room)
                ChangeBaseCandidate(
                    names = rules?.applying(printed, change.displayClassName, item.kind) ?: printed,
                    source = when (item.kind) {
                        SpecialScheduleKind.exam -> ChangeBaseCandidate.Source.exam
                        SpecialScheduleKind.examReturn -> ChangeBaseCandidate.Source.examReturn
                    },
                )
            }
}

data class LessonSelection(
    val lesson: PDFLesson,
    val date: LocalDate,
    val startPeriod: Int,
    val endPeriod: Int,
    val continuation: List<TimetableSchedule.GridBlock.Content>,
    val classNames: List<String> = emptyList(),
    val id: UUID = UUID.randomUUID(),
) {
    val originalCells = (listOf(lesson) + continuation.filterIsInstance<TimetableSchedule.GridBlock.Content.Normal>().map { it.lesson })
        .groupBy({ it.sourceText }, { it.period })
    val showsOriginalCells: Boolean get() = classNames.size > 1 || originalCells.size > 1
}

fun TimetableSchedule.DayCard.lessonSelection(day: LocalDate): LessonSelection {
    val content = block.content as TimetableSchedule.GridBlock.Content.Normal
    return LessonSelection(content.lesson, day, block.startPeriod, block.endPeriod, block.continuation, classNames)
}

data class ChangeSelection(
    val change: ScheduleChange,
    val baseLessons: List<PDFLesson>,
    val baseSpecialLessons: List<TimetableSchedule.SpecialItem>,
    val relatedChanges: List<ScheduleChange>,
    val comparison: ChangeComparison,
    val additionalAffiliations: List<ChangeSelection> = emptyList(),
    val id: UUID = UUID.randomUUID(),
)

data class SpecialSelection(
    val item: TimetableSchedule.SpecialItem,
    val startPeriod: Int,
    val endPeriod: Int,
    val timeRange: String?,
    val continuation: List<TimetableSchedule.GridBlock.Content>,
    val classNames: List<String> = emptyList(),
    val id: UUID = UUID.randomUUID(),
) {
    val originalCells = (listOf(item) + continuation.filterIsInstance<TimetableSchedule.GridBlock.Content.Special>().map { it.item })
        .groupBy({ it.lesson.lines }, { it.lesson.period })
}
