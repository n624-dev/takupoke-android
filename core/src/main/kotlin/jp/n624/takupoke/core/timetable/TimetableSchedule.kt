package jp.n624.takupoke.core.timetable

import java.text.Normalizer
import java.time.LocalDate
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeEditionProvenance
import jp.n624.takupoke.core.changes.ChangeUnresolvedTargets
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.changes.SchoolClassCatalog
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.SchoolDateRange
import jp.n624.takupoke.core.common.displayWeekStart
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.common.monday
import jp.n624.takupoke.core.common.schoolWeekday
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFEventClassification.EventType
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.PDFSchoolEvent
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleLesson

/** (subject, class name, school year) -> whether the name data marks the subject as one for international students. */
typealias InternationalStudentRule = (String, String, Int?) -> Boolean

/**
 * A read-only projection of the saved successful analyses. It neither changes the stored results nor
 * infers rules of school events.
 */
object TimetableSchedule {
    fun sameProjection(lhs: PDFAnalysis?, rhs: PDFAnalysis?): Boolean {
        if (lhs == null || rhs == null) return lhs == null && rhs == null
        return lhs.kind == rhs.kind && lhs.version == rhs.version && lhs.sourceDigest == rhs.sourceDigest &&
            lhs.parsedAt == rhs.parsedAt && lhs.schoolYear == rhs.schoolYear && lhs.term == rhs.term &&
            lhs.lessons == rhs.lessons && lhs.legend == rhs.legend && lhs.events == rhs.events && lhs.strictTimetableSlots == rhs.strictTimetableSlots
    }

    fun sameProjection(lhs: ChangeAnalysis?, rhs: ChangeAnalysis?): Boolean {
        if (lhs == null || rhs == null) return lhs == null && rhs == null
        return lhs.version == rhs.version && lhs.sourceDigest == rhs.sourceDigest && lhs.parsedAt == rhs.parsedAt &&
            lhs.defaultYear == rhs.defaultYear && lhs.records == rhs.records &&
            lhs.pendingTargets == rhs.pendingTargets && lhs.retainedRecords == rhs.retainedRecords
    }

    /**
     * Accepted inputs with bounded caches of unfiltered queries. The callers apply the display scope and the
     * name rules.
     */
    class SourceIndex(
        private val materials: Materials,
        events: PDFAnalysis?,
        private val specials: List<SpecialScheduleAnalysis>,
    ) {
        private data class DayClass(val day: LocalDate, val name: String)

        internal data class NormalKey(val weekday: Int, val period: Int, val name: String)

        internal data class ChangeKey(val day: LocalDate, val period: Int, val name: String)

        private data class SlotKey(val day: LocalDate, val period: Int, val name: String, val includesChanges: Boolean)

        private class EventInterval(val range: ClosedRange<LocalDate>, val event: PDFSchoolEvent)

        /**
         * The lookup tables of the timetable and changes files, the slow part of an index. It has no caches, so a
         * background thread can build it before the screen needs an index.
         */
        class Materials(timetable: PDFAnalysis?, changes: ChangeAnalysis?) {
            internal val range: SchoolDateRange? = timetable?.let { termRange(it) }
            internal val pendingChangeTargets: Map<String, List<ChangeUnresolvedTargets>> =
                changes?.pendingTargets.orEmpty().groupBy { it.date }
            internal val normalClassCoverage: Set<String> =
                timetable?.lessons.orEmpty().map { it.className }.toSet() +
                    timetable?.strictTimetableSlots.orEmpty().map { it.className }
            internal val normal: Map<NormalKey, List<PDFLesson>> =
                timetable?.lessons.orEmpty().groupBy { NormalKey(it.weekday, it.period, it.className) }
            internal val changes: Map<ChangeKey, List<ScheduleChange>> = changesBySlot(changes)

            private fun changesBySlot(changes: ChangeAnalysis?): Map<ChangeKey, List<ScheduleChange>> {
                val result = HashMap<ChangeKey, MutableList<ScheduleChange>>()
                for ((date, rows) in changes?.scheduleRecords.orEmpty().groupBy { it.changeDate }) {
                    val day = SchoolDate(iso8601 = date) ?: continue
                    for (change in rows) {
                        for (period in change.detailPeriods.orEmpty()) {
                            result.getOrPut(ChangeKey(day, period, change.displayClassName)) { mutableListOf() }.add(change)
                        }
                    }
                }
                return result
            }
        }

        private val specialItems = HashMap<DayClass, MutableList<SpecialItem>>()
        private val eventIntervals: List<EventInterval> = events?.events.orEmpty().mapNotNull { event ->
            eventRange(event)?.let { EventInterval(it, event) }
        }
        private val plans = HashMap<LocalDate, DayPlan>()
        private val applicable = HashMap<DayClass, List<SpecialScheduleAnalysis>>()
        private val slots = HashMap<SlotKey, Slot>()

        val normalClassCoverage: Set<String> get() = materials.normalClassCoverage
        val cachedPlanCount: Int @Synchronized get() = plans.size
        val cachedSlotCount: Int @Synchronized get() = slots.size

        constructor(
            timetable: PDFAnalysis?,
            changes: ChangeAnalysis?,
            events: PDFAnalysis?,
            specials: List<SpecialScheduleAnalysis>,
        ) : this(Materials(timetable, changes), events, specials)

        init {
            for (source in specials) {
                for (lesson in source.lessons) {
                    val day = SchoolDate(iso8601 = lesson.date) ?: continue
                    specialItems.getOrPut(DayClass(day, lesson.className)) { mutableListOf() }
                        .add(SpecialItem(source.kind, lesson, source.timeRange(lesson), source.sourceDigest))
                }
            }
        }

        fun hasPendingChangeTargets(day: LocalDate, classes: List<String>): Boolean = pendingChanges(day, classes).isNotEmpty()

        fun pendingChanges(day: LocalDate, classes: List<String>): List<ChangeUnresolvedTargets> =
            materials.pendingChangeTargets[day.iso8601].orEmpty()
                .filter { pending -> classes.any { pending.scope.includes(it) } }

        @Synchronized
        fun plan(day: LocalDate): DayPlan {
            plans[day]?.let { return it }
            val value = dayPlan(day, eventIntervals.filter { day in it.range }.map { it.event })
            if (plans.size >= 512) plans.clear()
            plans[day] = value
            return value
        }

        @Synchronized
        fun applicableSpecials(day: LocalDate, className: String): List<SpecialScheduleAnalysis> {
            val key = DayClass(day, className)
            applicable[key]?.let { return it }
            val value = specials.filter { it.applies(day.iso8601, className) }
            if (applicable.size >= 1024) applicable.clear()
            applicable[key] = value
            return value
        }

        @Synchronized
        fun slot(day: LocalDate, period: Int, className: String, includesChanges: Boolean): Slot {
            val key = SlotKey(day, period, className, includesChanges)
            slots[key]?.let { return it }
            val plan = plan(day)
            val weekday = plan.weekdayOverride ?: day.schoolWeekday
            val base = if (materials.range?.contains(day) == true) {
                materials.normal[NormalKey(weekday, period, className)].orEmpty()
            } else {
                emptyList()
            }
            val value = resolvedSlot(
                plan = plan,
                specialDayApplies = applicableSpecials(day, className).isNotEmpty(),
                base = base,
                special = specialItems[DayClass(day, className)].orEmpty().filter { it.lesson.period == period },
                changes = if (includesChanges) materials.changes[ChangeKey(day, period, className)].orEmpty() else emptyList(),
            )
            if (slots.size >= 4096) slots.clear()
            slots[key] = value
            return value
        }
    }

    // The timetable settings use a fixed first-year pairing.
    val firstYearHomerooms: Set<String> = SchoolClassCatalog.firstYearHomerooms.toSet()
    val firstYearDepartments: Set<String> = SchoolClassCatalog.departmentClasses[0].toSet()
    val selectableClasses: List<String> = SchoolClassCatalog.selectable.toList()
    val normalPeriodTimes: List<String> = listOf(
        "08:50〜09:35", "09:35〜10:20", "10:30〜11:15", "11:15〜12:00",
        "12:50〜13:35", "13:35〜14:20", "14:30〜15:15", "15:15〜16:00",
    )

    /** The standard time of a period. Later periods than the 8th have only the times the school's data gives (#259). */
    fun normalPeriodTime(period: Int): String? = normalPeriodTimes.getOrNull(period - 1)

    fun compatibleAdditionalClass(candidate: String, primary: String): Boolean =
        (primary in firstYearHomerooms && candidate in firstYearDepartments) ||
            (primary in firstYearDepartments && candidate in firstYearHomerooms)

    fun isInternationalStudentSubject(value: String): Boolean =
        Normalizer.normalize(value, Normalizer.Form.NFKC).trim().startsWith("留")

    fun isInternationalStudentSubject(
        value: String,
        className: String,
        schoolYear: Int? = null,
        matchedByRule: InternationalStudentRule?,
    ): Boolean = isInternationalStudentSubject(value) || matchedByRule?.invoke(value, className, schoolYear) == true

    fun shouldDisplay(
        lesson: PDFLesson,
        isInternationalStudent: Boolean,
        matchedByRule: InternationalStudentRule? = null,
    ): Boolean = isInternationalStudent || listOf(lesson.names.subject, lesson.names.subjectFullName.orEmpty())
        .none { isInternationalStudentSubject(it, lesson.className, matchedByRule = matchedByRule) }

    fun shouldDisplay(
        change: ScheduleChange,
        isInternationalStudent: Boolean,
        matchedByRule: InternationalStudentRule? = null,
    ): Boolean {
        if (isInternationalStudent) return true
        val year = SchoolDate(iso8601 = change.changeDate)?.schoolYear
        return listOf(change.beforeSubject, change.afterSubject)
            .none { isInternationalStudentSubject(it, change.displayClassName, year, matchedByRule) }
    }

    fun shouldDisplay(
        item: SpecialItem,
        isInternationalStudent: Boolean,
        matchedByRule: InternationalStudentRule? = null,
    ): Boolean = shouldDisplay(item.lesson, isInternationalStudent, matchedByRule)

    fun shouldDisplay(
        lesson: SpecialScheduleLesson,
        isInternationalStudent: Boolean,
        matchedByRule: InternationalStudentRule? = null,
    ): Boolean = isInternationalStudent ||
        !isInternationalStudentSubject(lesson.subject, lesson.className, matchedByRule = matchedByRule)

    data class SpecialItem(
        val kind: SpecialScheduleKind,
        val lesson: SpecialScheduleLesson,
        val timeRange: String?,
        val sourceDigest: String? = null,
    )

    data class Slot(
        val baseLessons: List<PDFLesson>,
        val specialLessons: List<SpecialItem>,
        val changes: List<ScheduleChange>,
    ) {
        /** A change names its date, class and period. The original lessons stay available for the details. */
        val displayedLessons: List<PDFLesson> get() = if (changes.isEmpty()) baseLessons else emptyList()
        val displayedSpecialLessons: List<SpecialItem> get() = if (changes.isEmpty()) specialLessons else emptyList()

        /** Applies the display scope before deciding whether a change replaces a lesson. */
        fun filteringChanges(
            isInternationalStudent: Boolean, matchedByRule: InternationalStudentRule? = null,
            visibility: LessonVisibility = LessonVisibility(),
        ): Slot = copy(changes = changes.filter { visibility.shows(it) && shouldDisplay(it, isInternationalStudent, matchedByRule) })

        val applicationLessons: List<DayChangePlan.Lesson>
            get() = (baseLessons.map { DayChangePlan.Lesson.of(it) } + specialLessons.map { DayChangePlan.Lesson.of(it) })
                .distinct().ifEmpty { listOf(DayChangePlan.Lesson.Unoccupied) }
    }

    /** The last make-up lesson wins, otherwise the last row. Every row stays in [Slot.changes]. */
    fun effectiveChange(changes: List<ScheduleChange>): ScheduleChange? {
        val confirmed = changes.filter { it.retainedFrom == null }
        val candidates = confirmed.ifEmpty {
            val latest = changes.lastOrNull()?.retainedFrom
            changes.filter { it.retainedFrom == latest }
        }
        return candidates.lastOrNull { it.isMakeup } ?: candidates.lastOrNull()
    }

    fun classes(state: MaterialLibraryState, specials: List<SpecialScheduleAnalysis> = emptyList()): List<String> {
        val timetable = state.pdfAnalyses[MaterialKind.timetable.rawValue]
        val names = sortedSetOf<String>()
        timetable?.lessons.orEmpty().mapTo(names) { it.className }
        timetable?.strictTimetableSlots.orEmpty().mapTo(names) { it.className }
        state.changeAnalysis?.scheduleRecords.orEmpty().mapTo(names) { it.displayClassName }
        names.addAll(state.changeAnalysis?.pendingSelectableClasses.orEmpty())
        for (source in specials) {
            names.addAll(source.coveredClasses)
            source.lessons.mapTo(names) { it.className }
        }
        return names.toList()
    }

    /** Null when the term of the document is unknown: its lessons are then not shown on any day. */
    fun termRange(analysis: PDFAnalysis): SchoolDateRange? {
        val year = analysis.schoolYear
        val (start, end) = when (analysis.term) {
            "前期" -> SchoolDate(year, 4, 1) to SchoolDate(year, 10, 1)
            "後期" -> SchoolDate(year, 10, 1) to SchoolDate(year + 1, 4, 1)
            else -> return null
        }
        return if (start == null || end == null) null else SchoolDateRange(start, end)
    }

    fun lessons(day: LocalDate, className: String, analysis: PDFAnalysis?, weekday: Int? = null): List<PDFLesson> {
        if (analysis == null || termRange(analysis)?.contains(day) != true) return emptyList()
        return analysis.lessons.filter { it.className == className && it.weekday == (weekday ?: day.schoolWeekday) }
            .sortedBy { it.period }
    }

    fun changes(
        analysis: ChangeAnalysis?,
        className: String,
        range: ChangeRange,
        today: LocalDate,
        weekStart: LocalDate,
    ): List<ScheduleChange> {
        val weekEnd = weekStart.plusDays(7)
        return analysis?.scheduleRecords.orEmpty().filter { change ->
            val day = SchoolDate(iso8601 = change.changeDate)
            day != null && change.displayClassName == className && when (range) {
                ChangeRange.today -> day >= today
                ChangeRange.week -> day >= weekStart && day < weekEnd
                ChangeRange.all -> true
            }
        }.sortedWith(compareBy({ it.changeDate }, { it.period }))
    }

    fun changes(day: LocalDate, className: String, analysis: ChangeAnalysis?): List<ScheduleChange> =
        analysis?.scheduleRecords.orEmpty().filter { it.displayClassName == className && it.changeDate == day.iso8601 }

    fun slot(
        day: LocalDate,
        period: Int,
        className: String,
        timetable: PDFAnalysis?,
        changes: ChangeAnalysis?,
        includesChanges: Boolean,
        events: PDFAnalysis? = null,
        specials: List<SpecialScheduleAnalysis> = emptyList(),
        sourceIndex: SourceIndex? = null,
    ): Slot {
        if (sourceIndex != null) return sourceIndex.slot(day, period, className, includesChanges)
        val plan = dayPlan(day, events)
        val special = specials.flatMap { analysis ->
            analysis.lessons.filter { it.date == day.iso8601 && it.className == className && it.period == period }
                .map { SpecialItem(analysis.kind, it, analysis.timeRange(it), analysis.sourceDigest) }
        }
        return resolvedSlot(
            plan = plan,
            specialDayApplies = specials.any { it.applies(day.iso8601, className) },
            base = lessons(day, className, timetable, plan.weekdayOverride).filter { it.period == period },
            special = special,
            changes = if (includesChanges) {
                changes(day, className, changes).filter { it.detailPeriods?.contains(period) == true }
            } else {
                emptyList()
            },
        )
    }

    private fun resolvedSlot(
        plan: DayPlan,
        specialDayApplies: Boolean,
        base: List<PDFLesson>,
        special: List<SpecialItem>,
        changes: List<ScheduleChange>,
    ): Slot {
        if (plan.isNoClass && !plan.apiNoClass) return Slot(emptyList(), emptyList(), emptyList())
        val suppressed = plan.isNoClass || plan.isSupplementary || plan.apiTest || plan.apiTestReturn || specialDayApplies
        return Slot(if (suppressed) emptyList() else base, special, changes)
    }

    // region Events

    data class DayPlan(
        val events: List<PDFSchoolEvent>,
        val isNoClass: Boolean,
        val isSupplementary: Boolean,
        val weekdayOverride: Int?,
        val apiNoClass: Boolean,
        val apiTest: Boolean,
        val apiTestReturn: Boolean,
        val weekendEventLabels: List<String>,
        val weekdayOverrideConflict: Boolean = false,
    ) {
        val weekdayOverrideWarning: String?
            get() = if (weekdayOverrideConflict) tr("曜日振替を確定できません") else null

        val fullDayLabels: List<String>
            get() = (noClassLabels + events.filter { it.apiTag == "補講日" }.map { it.title.trim() })
                .filter { it.isNotEmpty() }.distinct().sorted()

        val noClassLabels: List<String>
            get() = events.filter { event ->
                val value = event.classification
                value != null && !value.needsReview && value.type in noClassTypes
            }.map { it.title.trim() }.filter { it.isNotEmpty() }.distinct().sorted()

        fun headerEvents(hasFullDayCard: Boolean): List<PDFSchoolEvent> {
            val cardLabels = if (hasFullDayCard) fullDayLabels.toSet() else emptySet()
            return events.filter { it.apiTag != "行事メモ" && it.title.trim() !in cardLabels }
        }
    }

    private val noClassTypes = setOf(EventType.noClass, EventType.schoolEventNoClass)

    fun fullDayEventTitle(plan: DayPlan, layouts: List<List<PositionedBlock>>): String? =
        fullDayEventTitle(plan, hasCards = layouts.any { it.isNotEmpty() })

    fun fullDayEventTitle(plan: DayPlan, hasCards: Boolean): String? {
        val labels = plan.fullDayLabels
        if (hasCards || (!plan.isNoClass && labels.isEmpty())) return null
        return if (labels.isEmpty()) tr("授業なし") else labels.joinToString(tr("・"))
    }

    /** An uncertain or reversed range covers only its known first day. */
    private fun eventRange(event: PDFSchoolEvent): ClosedRange<LocalDate>? {
        val start = SchoolDate(iso8601 = event.date) ?: return null
        val end = if (event.periodNeedsReview) null else event.endDate?.let { SchoolDate(iso8601 = it) }
        return start..(end?.takeIf { it >= start } ?: start)
    }

    fun events(day: LocalDate, analysis: PDFAnalysis?): List<PDFSchoolEvent> =
        analysis?.events.orEmpty().filter { eventRange(it)?.contains(day) == true }

    fun dayPlan(day: LocalDate, events: PDFAnalysis?): DayPlan = dayPlan(day, events(day, events))

    fun dayPlan(day: LocalDate, visible: List<PDFSchoolEvent>): DayPlan {
        val reliable = visible.mapNotNull { it.classification }.filter { !it.needsReview }
        val overrides = reliable.filter { it.type == EventType.weekdayOverride }.mapNotNull { it.scheduleDay }.toSet()
        return DayPlan(
            events = visible,
            isNoClass = reliable.any { it.type in noClassTypes },
            isSupplementary = reliable.any { it.type == EventType.supplementary },
            weekdayOverride = overrides.singleOrNull(),
            apiNoClass = visible.any { it.apiTag == "授業なし" || it.apiTag == "行事（授業なし）" },
            apiTest = visible.any { it.apiTag == "テスト" },
            apiTestReturn = visible.any { it.apiTag == "テスト返却" },
            weekendEventLabels = if (day.schoolWeekday > 5) {
                visible.filter { it.apiTag == "行事（授業なし）" || it.apiTag == "補講日" }.map { it.title }.distinct().sorted()
            } else {
                emptyList()
            },
            weekdayOverrideConflict = overrides.size > 1,
        )
    }

    // endregion

    // region Cards

    data class GridBlock(
        val startPeriod: Int,
        val endPeriod: Int,
        val content: Content,
        /** The lessons of the following periods of a merged card. */
        val continuation: List<Content> = emptyList(),
    ) {
        sealed interface Content {
            data class Normal(val lesson: PDFLesson) : Content

            data class Special(val item: SpecialItem) : Content

            data class Change(val change: ScheduleChange) : Content
        }

        val span: Int get() = endPeriod - startPeriod + 1

        fun overlaps(other: GridBlock): Boolean = startPeriod <= other.endPeriod && other.startPeriod <= endPeriod
    }

    /** Identifies the card of one source row that applies to several classes. */
    data class ExpandedBlock(val sourceRow: Int, val previous: ChangeEditionProvenance?, val start: Int, val end: Int) {
        companion object {
            /** Null for a card that is not a change of several classes. */
            operator fun invoke(block: GridBlock): ExpandedBlock? {
                val change = (block.content as? GridBlock.Content.Change)?.change ?: return null
                val row = change.sourceRow ?: return null
                if (!change.hasMultipleTargets) return null
                return ExpandedBlock(row, change.retainedFrom, block.startPeriod, block.endPeriod)
            }
        }
    }

    data class PositionedBlock(val block: GridBlock, val lane: Int)

    /**
     * A source row is applied once to each logical lesson. The affected classes keep their own records and
     * original lessons.
     */
    class DayChangePlan internal constructor(
        val applications: List<Application>,
        private val visibility: LessonVisibility,
        private val slotsByClass: Map<String, Map<Int, Slot>>,
        private val applicationIndicesByClass: Map<String, Map<Int, List<Int>>>,
        private val confirmedCounterpartLessons: Map<String, Map<Int, Set<Lesson>>>,
    ) {
        /** Names are equal when they are canonically equivalent, as in the iOS app. */
        sealed class Lesson(vararg parts: Any) {
            private val key: List<Any> = parts.map { if (it is String) Normalizer.normalize(it, Normalizer.Form.NFC) else it }

            class Normal(val subject: String, val teacher: String, val room: String) :
                Lesson("normal", subject, teacher, room)

            class Special(val kind: SpecialScheduleKind, val subject: String, val teacher: String, val room: String) :
                Lesson(kind, subject, teacher, room)

            object Unoccupied : Lesson("unoccupied")

            override fun equals(other: Any?): Boolean = other is Lesson && key == other.key

            override fun hashCode(): Int = key.hashCode()

            override fun toString(): String = key.toString()

            companion object {
                fun of(lesson: PDFLesson): Lesson =
                    Normal(lesson.names.subject, lesson.names.teacher, lesson.names.room)

                fun of(item: SpecialItem): Lesson =
                    Special(item.kind, item.lesson.subject, item.lesson.teacher, item.lesson.room)
            }
        }

        data class Application(
            val period: Int,
            val affectedLesson: Lesson,
            val memberships: Map<String, ScheduleChange>,
        )

        fun applications(className: String, period: Int): List<Application> =
            applicationIndicesByClass[className]?.get(period).orEmpty().map { applications[it] }

        fun projectedSlot(className: String, period: Int): Slot? {
            val slot = slotsByClass[className]?.get(period) ?: return null
            val applied = applications(className, period)
            val affected = confirmedCounterpartLessons[className]?.get(period).orEmpty() + applied.map { it.affectedLesson }
            return Slot(
                baseLessons = slot.baseLessons.filter { Lesson.of(it) !in affected && visibility.shows(it) },
                specialLessons = slot.specialLessons.filter { Lesson.of(it) !in affected && visibility.shows(it.lesson) },
                changes = listOfNotNull(applied.firstOrNull()?.memberships?.get(className)),
            )
        }

        fun blocks(
            className: String,
            isInternationalStudent: Boolean,
            matchedByRule: InternationalStudentRule? = null,
        ): List<GridBlock> {
            val slots = TimetablePeriods.all.mapNotNull { period -> projectedSlot(className, period)?.let { period to it } }
            return TimetableCards.blocks(slots, isInternationalStudent, matchedByRule)
        }
    }

    data class DayCard(val blocks: List<GridBlock>, val classNames: List<String>, val isInternational: Boolean) {
        val block: GridBlock get() = blocks[0]
    }

    /** [startLane] and [laneSpan] are in lanes of the day; [lane] is only the left-to-right order. */
    data class DayPlacement(val card: DayCard, val lane: Int, val startLane: Double, val laneSpan: Double = 1.0) {
        val horizontalRange: OpenEndRange<Double> get() = startLane..<(startLane + laneSpan)
    }

    data class DayLayout(val laneCount: Int, val placements: List<DayPlacement>, val emptyPeriods: List<Int>) {
        /** The last period this day needs: the 8th, or a later one its cards reach (#259). */
        val periodCount: Int get() = TimetablePeriods.shown(placements.map { it.card.block.endPeriod }).last

        /** Empty periods when the week shows [count] periods; the rows after this day's own end are empty too. */
        fun emptyPeriods(count: Int): List<Int> = emptyPeriods + (periodCount + 1..count)
    }

    fun dayChangePlan(
        day: LocalDate,
        classes: List<String>,
        timetable: PDFAnalysis?,
        changes: ChangeAnalysis?,
        includesChanges: Boolean,
        events: PDFAnalysis?,
        specials: List<SpecialScheduleAnalysis>,
        isInternationalStudent: Boolean,
        matchedByRule: InternationalStudentRule? = null,
        sourceIndex: SourceIndex? = null,
        periods: IntRange = TimetablePeriods.all,
        visibility: LessonVisibility = LessonVisibility(),
    ): DayChangePlan {
        val slots = classes.distinct().associateWith { className ->
            periods.associateWith { period ->
                slot(day, period, className, timetable, changes, includesChanges, events, specials, sourceIndex)
                    .filteringChanges(isInternationalStudent, matchedByRule, visibility)
            }
        }
        return TimetableCards.changePlan(slots, visibility)
    }

    fun blocks(
        day: LocalDate,
        className: String,
        timetable: PDFAnalysis?,
        changes: ChangeAnalysis?,
        includesChanges: Boolean,
        events: PDFAnalysis? = null,
        specials: List<SpecialScheduleAnalysis> = emptyList(),
        isInternationalStudent: Boolean = false,
        matchedByRule: InternationalStudentRule? = null,
        sourceIndex: SourceIndex? = null,
        visibility: LessonVisibility = LessonVisibility(),
    ): List<GridBlock> = dayChangePlan(
        day, listOf(className), timetable, changes, includesChanges, events, specials,
        isInternationalStudent, matchedByRule, sourceIndex, visibility = visibility,
    ).blocks(className, isInternationalStudent, matchedByRule)

    fun dayLayout(
        day: LocalDate,
        classes: List<String>,
        timetable: PDFAnalysis?,
        changes: ChangeAnalysis?,
        includesChanges: Boolean,
        events: PDFAnalysis?,
        specials: List<SpecialScheduleAnalysis>,
        isInternationalStudent: Boolean,
        matchedByRule: InternationalStudentRule? = null,
        sourceIndex: SourceIndex? = null,
        visibility: LessonVisibility = LessonVisibility(),
    ): DayLayout {
        val plan = dayChangePlan(
            day, classes, timetable, changes, includesChanges, events, specials,
            isInternationalStudent, matchedByRule, sourceIndex, visibility = visibility,
        )
        val candidates = classes.flatMap { className ->
            plan.blocks(className, isInternationalStudent, matchedByRule).map { block ->
                val general = when (val content = block.content) {
                    is GridBlock.Content.Normal -> shouldDisplay(content.lesson, false, matchedByRule)
                    is GridBlock.Content.Special -> shouldDisplay(content.item, false, matchedByRule)
                    is GridBlock.Content.Change -> shouldDisplay(content.change, false, matchedByRule)
                }
                DayCard(listOf(block), listOf(className), isInternational = !general)
            }
        }
        return TimetableDayPlacement.place(TimetableCards.shared(candidates))
    }

    /** Places overlapping cards of one class in separate lanes. */
    fun positioned(blocks: List<GridBlock>): List<PositionedBlock> {
        val laneEnds = mutableListOf<Int>()
        return blocks.sortedBy { it.startPeriod }.map { block ->
            val free = laneEnds.indexOfFirst { it < block.startPeriod }
            val lane = if (free >= 0) free else laneEnds.size
            if (free >= 0) laneEnds[free] = block.endPeriod else laneEnds.add(block.endPeriod)
            PositionedBlock(block, lane)
        }
    }

    // endregion

    // region Weeks

    /** Monday to Friday, and a weekend day that has something to show. */
    fun displayedDays(
        weekStart: LocalDate,
        classes: List<String>,
        timetable: PDFAnalysis?,
        changes: ChangeAnalysis?,
        events: PDFAnalysis?,
        includesChanges: Boolean,
        isInternationalStudent: Boolean,
        specials: List<SpecialScheduleAnalysis> = emptyList(),
        matchedByRule: InternationalStudentRule? = null,
        sourceIndex: SourceIndex? = null,
        visibility: LessonVisibility = LessonVisibility(),
    ): List<LocalDate> {
        fun showsLesson(day: LocalDate): Boolean = classes.any { className ->
            TimetablePeriods.all.any { period ->
                val item = slot(day, period, className, timetable, changes, includesChanges, events, specials, sourceIndex)
                    .filteringChanges(isInternationalStudent, matchedByRule, visibility)
                item.changes.isNotEmpty() ||
                    item.displayedLessons.any { visibility.shows(it) && shouldDisplay(it, isInternationalStudent, matchedByRule) } ||
                    item.displayedSpecialLessons.any { visibility.shows(it.lesson) && shouldDisplay(it, isInternationalStudent, matchedByRule) }
            }
        }
        return week(weekStart).filter { day ->
            if (day.schoolWeekday <= 5) return@filter true
            if (includesChanges && hasPendingChanges(day, classes, changes, sourceIndex)) return@filter true
            val plan = sourceIndex?.plan(day) ?: dayPlan(day, events)
            when {
                plan.weekendEventLabels.isNotEmpty() -> true
                plan.isNoClass && !plan.apiNoClass -> false
                else -> showsLesson(day)
            }
        }
    }

    fun isSameAcademicHalf(lhs: LocalDate, rhs: LocalDate): Boolean = academicHalfStart(lhs) == academicHalfStart(rhs)

    fun weekOverlapsAcademicHalf(start: LocalDate, reference: LocalDate): Boolean =
        week(start).any { isSameAcademicHalf(it, reference) }

    /**
     * The week buttons and the calendar use the same contiguous range. A week overlapping the opening academic
     * half is always reachable; later weeks only as long as each following week contains saved data.
     */
    fun reachableWeekBounds(
        reference: LocalDate,
        classes: List<String>,
        timetable: PDFAnalysis?,
        changes: ChangeAnalysis?,
        events: PDFAnalysis?,
        includesChanges: Boolean,
        specials: List<SpecialScheduleAnalysis> = emptyList(),
        sourceIndex: SourceIndex? = null,
    ): ClosedRange<LocalDate> {
        val halfStart = academicHalfStart(reference)
        var upper = maxOf(halfStart.plusMonths(6).minusDays(1).monday, reference.displayWeekStart)
        while (true) {
            val next = upper.plusDays(7)
            if (next.plusDays(6).year > 9999) break
            if (!hasWeekData(next, classes, timetable, changes, events, includesChanges, specials, sourceIndex)) break
            upper = next
        }
        return halfStart.monday..upper
    }

    fun hasWeekData(
        start: LocalDate,
        classes: List<String>,
        timetable: PDFAnalysis?,
        changes: ChangeAnalysis?,
        events: PDFAnalysis?,
        includesChanges: Boolean,
        specials: List<SpecialScheduleAnalysis> = emptyList(),
        sourceIndex: SourceIndex? = null,
    ): Boolean {
        if (classes.isEmpty()) return false
        return week(start).any { day ->
            events(day, events).isNotEmpty() ||
                (includesChanges && hasPendingChanges(day, classes, changes, sourceIndex)) ||
                classes.any { className ->
                    TimetablePeriods.all.any { period ->
                        val slot = slot(day, period, className, timetable, changes, includesChanges, events, specials, sourceIndex)
                        slot.displayedLessons.isNotEmpty() || slot.specialLessons.isNotEmpty() || slot.changes.isNotEmpty()
                    }
                }
        }
    }

    private fun week(start: LocalDate): List<LocalDate> = (0L..6L).map { start.plusDays(it) }

    private fun academicHalfStart(day: LocalDate): LocalDate = when (day.monthValue) {
        in 4..9 -> LocalDate.of(day.year, 4, 1)
        in 10..12 -> LocalDate.of(day.year, 10, 1)
        else -> LocalDate.of(day.year - 1, 10, 1)
    }

    private fun hasPendingChanges(
        day: LocalDate,
        classes: List<String>,
        changes: ChangeAnalysis?,
        sourceIndex: SourceIndex?,
    ): Boolean {
        if (classes.isEmpty()) return false
        if (sourceIndex != null) return sourceIndex.hasPendingChangeTargets(day, classes)
        return changes?.pendingTargets(classes, day..day).orEmpty().isNotEmpty()
    }

    // endregion
}
