package jp.n624.takupoke.core.special

import java.text.Normalizer
import java.time.Instant
import jp.n624.takupoke.core.common.InstantSerializer
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.pdf.PDF239SchoolParser
import jp.n624.takupoke.core.pdf.RoomLegend
import jp.n624.takupoke.core.pdf.PDFClassAssignment
import jp.n624.takupoke.core.recovery.RecoveryAcceptance
import jp.n624.takupoke.core.recovery.RecoveryAdopted
import jp.n624.takupoke.core.recovery.RecoveryDocumentKind
import jp.n624.takupoke.core.recovery.RecoveryManualComparison
import jp.n624.takupoke.core.timetable.TimetableSchedule
import kotlinx.serialization.Serializable

@Serializable
@Suppress("EnumEntryName")
enum class SpecialScheduleKind {
    exam, examReturn;

    val rawValue: String get() = name
    val id: String get() = name
    val title: String get() = if (this == exam) tr("試験時間割") else tr("試験返却時間割")

    /** Number of periods printed in this document. */
    val periodCount: Int get() = if (this == exam) 6 else 8
}

@Serializable
data class SpecialScheduleLesson(
    val date: String,
    val className: String,
    val period: Int,
    val spanStart: Int,
    val spanEnd: Int,
    val timeRange: String?,
    val lines: List<String>,
    val page: Int,
    val sourceClassName: String? = null,
    /** The classroom given only in the remarks below the table; null when the cell has a room of its own. */
    val noteRoom: String? = null,
) {
    val subject: String get() = lines.getOrElse(0) { "" }
    val teacher: String get() = lines.getOrElse(1) { "" }
    /** As printed in the cell of the lesson. */
    val cellRoom: String get() = lines.getOrElse(2) { "" }
    val room: String get() = cellRoom.ifEmpty { noteRoom.orEmpty() }

    internal fun sameNames(other: SpecialScheduleLesson): Boolean =
        sameText(subject, other.subject) && sameText(teacher, other.teacher) && sameText(room, other.room)

    /** Swift compares strings by canonical equivalence. */
    private fun sameText(a: String, b: String): Boolean =
        a == b || Normalizer.normalize(a, Normalizer.Form.NFC) == Normalizer.normalize(b, Normalizer.Form.NFC)
}

/**
 * Scope comes from each parsed table, including its empty slots. Keeping class
 * and date membership together prevents a union from inventing cross-page scope.
 */
@Serializable
data class SpecialScheduleScope(val page: Int, val classes: List<String>, val dates: List<String>)

@Serializable
data class RecoveredExamClockEvidence(val acceptance: RecoveryAcceptance, val times: Map<String, String>) {
    fun matches(adopted: RecoveryAdopted): Boolean =
        acceptance == adopted.acceptance || acceptance == adopted.previousAcceptance
}

@Serializable
data class SpecialScheduleAnalysis(
    val version: Int = parserVersion,
    val kind: SpecialScheduleKind,
    val sourceDigest: String,
    val sourceName: String,
    @Serializable(with = InstantSerializer::class) val parsedAt: Instant,
    val schoolYear: Int,
    val coveredDates: List<String>,
    val coveredClasses: List<String>,
    val periodTimes: Map<Int, String>,
    val lessons: List<SpecialScheduleLesson>,
    val recovery: RecoveryAdopted? = null,
    val dedicatedTimeDate: String? = null,
    val scopes: List<SpecialScheduleScope>? = null,
    val strictComparisonCoverage: Boolean? = null,
    /**
     * Verified chart entries keyed by the full period range, e.g. "2-3".
     * Null denotes an older stored analysis without independent chart evidence.
     */
    val consecutiveTimes: Map<String, String>? = null,
    val recoveredExamClockEvidence: RecoveredExamClockEvidence? = null,
    val legend: RoomLegend? = null,
) {
    private val chartTimes: Map<String, String>?
        get() = consecutiveTimes ?: recoveredExamClockEvidence?.times

    val hasValidConsecutiveTimes: Boolean
        get() {
            recoveredExamClockEvidence?.let { evidence ->
                val validOwner = kind == SpecialScheduleKind.exam && consecutiveTimes == null &&
                    recovery != null && evidence.matches(recovery)
                if (!validOwner) return false
            }
            return chartTimes.orEmpty().all { (key, clock) -> validChartEntry(key, clock) }
        }

    private fun validChartEntry(key: String, clock: String): Boolean {
        val parts = key.split("-")
        if (parts.size != 2) return false
        val first = parts[0].toIntOrNull() ?: return false
        val last = parts[1].toIntOrNull() ?: return false
        return first >= 1 && first < last && last <= kind.periodCount && key == "$first-$last" &&
            clockRangePattern.matches(clock) && clock.take(5) < clock.takeLast(5)
    }

    fun independentContinuousClock(
        date: String,
        className: String,
        periods: IntRange,
        displayed: SpecialScheduleLesson?,
    ): String? {
        if (periods.first >= periods.last || !applies(date, className)) return null
        if (kind != SpecialScheduleKind.exam && date != dedicatedTimeDate) return null
        val clock = chartTimes?.get("${periods.first}-${periods.last}") ?: return null
        val sameDay = lessons.filter { it.date == date && it.className == className }
        val covered = sameDay.filter { it.period in periods }
        val anchor = displayed ?: covered.firstOrNull() ?: return null
        if (covered.size != periods.count() || covered.map { it.period }.toSet() != periods.toSet()) return null

        fun sameLesson(lesson: SpecialScheduleLesson): Boolean =
            lesson.page == anchor.page &&
                (lesson.sourceClassName ?: lesson.className) == (anchor.sourceClassName ?: anchor.className) &&
                lesson.sameNames(anchor)

        val separateCells = covered.all { it.spanStart == it.period && it.spanEnd == it.period && sameLesson(it) }
        val continuesOutside = sameDay.any {
            (it.period == periods.first - 1 || it.period == periods.last + 1) && sameLesson(it)
        }
        return clock.takeIf { separateCells && !continuesOutside }
    }

    val validStrictComparisonCoverage: Boolean
        get() {
            if (strictComparisonCoverage != true || recovery != null || scopes == null || !validScopes) return false
            return periodTimes.keys == (1..kind.periodCount).toSet() &&
                strictSlotCount(scopes, kind.periodCount) <= PDF239SchoolParser.maximumRecords
        }

    fun strictComparisonSnapshot(check: () -> Unit = {}): RecoveryManualComparison.Snapshot? {
        if (recovery != null || version != parserVersion) return null
        check()
        val entries = linkedMapOf<RecoveryManualComparison.Slot, List<RecoveryManualComparison.Lesson>>()
        if (strictComparisonCoverage != null) {
            if (!validStrictComparisonCoverage) return null
            for (scope in scopes.orEmpty()) for (name in scope.classes) for (date in scope.dates) {
                check()
                for (period in 1..kind.periodCount) {
                    entries[RecoveryManualComparison.Slot(className = name, day = date, period = period)] = emptyList()
                }
            }
        }
        for (lesson in lessons) {
            check()
            val slot = RecoveryManualComparison.sourceSlot(
                className = lesson.className, sourceClassName = lesson.sourceClassName,
                day = lesson.date, period = lesson.period,
            )
            entries[slot] = entries[slot].orEmpty() + RecoveryManualComparison.Lesson(
                subject = lesson.subject, teacher = lesson.teacher, room = lesson.cellRoom,
                spanStart = lesson.spanStart, spanEnd = lesson.spanEnd, time = timeRange(lesson),
            )
        }
        val documentKind =
            if (kind == SpecialScheduleKind.exam) RecoveryDocumentKind.exam else RecoveryDocumentKind.`return`
        return RecoveryManualComparison.Snapshot(
            scope = RecoveryManualComparison.Scope(
                kind = documentKind.name, schoolYear = schoolYear, term = null,
                classes = coveredClasses, days = coveredDates, slots = entries.keys.toList(),
            ),
            entries = entries,
        )
    }

    fun applies(date: String, className: String): Boolean {
        val firstYearDepartment = version >= 31 && className in TimetableSchedule.firstYearDepartments
        fun contains(classes: List<String>): Boolean =
            className in classes || (firstYearDepartment && classes.any { it.startsWith("1_") })
        if (scopes != null) return scopes.any { date in it.dates && contains(it.classes) }
        return date in coveredDates && contains(coveredClasses)
    }

    /** Validates the acquired scope independently of whether a slot contains a lesson. */
    val validScopes: Boolean
        get() {
            if (scopes == null || scopes.isEmpty() || scopes.size > 12) return false
            val pairs = mutableSetOf<Pair<String, String>>()
            for (scope in scopes) {
                if (scope.page !in 1..12 || scope.classes.size !in 1..64 || scope.dates.size !in 1..31) return false
                if (!scope.dates.all { SchoolDate(iso8601 = it)?.schoolYear == schoolYear }) return false
                for (name in scope.classes) {
                    if (!classPattern.matches(name)) return false
                    // Also rejects a class or date repeated inside one table.
                    if (!scope.dates.all { pairs.add(name to it) }) return false
                }
            }
            return scopes.flatMap { it.classes }.toSet() == coveredClasses.toSet() &&
                scopes.flatMap { it.dates }.toSet() == coveredDates.toSet() &&
                lessons.all { lesson ->
                    scopes.any {
                        it.page == lesson.page && lesson.date in it.dates &&
                            (lesson.sourceClassName ?: lesson.className) in it.classes
                    }
                }
        }

    fun periodTime(date: String, period: Int): String? {
        if (date !in coveredDates) return null
        recovery?.document?.times?.get("$date:$period")?.let { return it }
        if (kind == SpecialScheduleKind.examReturn) {
            // Old sorted date lists cannot prove the original first PDF column.
            if (dedicatedTimeDate == null || dedicatedTimeDate !in coveredDates) return null
            if (date != dedicatedTimeDate) return TimetableSchedule.normalPeriodTimes.getOrNull(period - 1)
        }
        return periodTimes[period]
    }

    /**
     * A retained fragment must use individual verified period clocks. The
     * original merged range remains available when the whole source cell is shown.
     */
    fun displayTime(lesson: SpecialScheduleLesson, periods: IntRange): String? {
        if (lesson.period !in periods || !applies(lesson.date, lesson.className)) return null
        if (periods.first <= lesson.spanStart && periods.last >= lesson.spanEnd) return timeRange(lesson)
        return periodTime(lesson.date, lesson.period)
    }

    fun timeRange(lesson: SpecialScheduleLesson): String? {
        if (!applies(lesson.date, lesson.className)) return null
        lesson.timeRange?.let { return it }
        val start = periodTime(lesson.date, lesson.spanStart)?.substringBefore("〜") ?: return null
        val end = periodTime(lesson.date, lesson.spanEnd)?.substringAfterLast("〜") ?: return null
        return "$start〜$end"
    }

    companion object {
        const val parserVersion: Int = 44

        private val clockRangePattern = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]〜(?:[01][0-9]|2[0-3]):[0-5][0-9]")
        private val classPattern = Regex("(?:[1-5]_(?:[1-3]|[A-Z]{2})|AI_[12])")

        fun strictSlotCount(scopes: List<SpecialScheduleScope>, periods: Int): Int =
            scopes.sumOf { it.classes.size * it.dates.size * periods }
    }
}

/** Moves a first-year lesson to the department named in its subject; the PDF class stays in sourceClassName. */
fun PDFClassAssignment.assign(lesson: SpecialScheduleLesson): SpecialScheduleLesson {
    val origin = lesson.sourceClassName ?: lesson.className
    val target = destination(sourceClass = origin, rawSubject = lesson.subject)
    return lesson.copy(className = target, sourceClassName = origin.takeIf { it != target })
}
