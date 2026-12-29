package jp.n624.takupoke.core.timetable

import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.changes.matches
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.common.japanZone
import jp.n624.takupoke.core.common.schoolDate
import jp.n624.takupoke.core.common.schoolWeekday
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleAvailability
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.times.TimetableTimes
import jp.n624.takupoke.core.timetable.TimetableSchedule.DayChangePlan
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock.Content
import jp.n624.takupoke.core.timetable.TimetableSchedule.Slot
import jp.n624.takupoke.core.timetable.TimetableSchedule.SpecialItem

/** The shared, read-only projection of lessons and times for the home and week views. */
class TimetableDaySchedule(
    val timetable: PDFAnalysis?,
    val changes: ChangeAnalysis?,
    val events: PDFAnalysis?,
    val specials: List<SpecialScheduleAnalysis>,
    val includesChanges: Boolean,
    val customTimes: TimetableTimes? = null,
    sourceIndex: TimetableSchedule.SourceIndex? = null,
    val visibility: LessonVisibility = LessonVisibility(),
) {
    val sourceIndex: TimetableSchedule.SourceIndex =
        sourceIndex ?: TimetableSchedule.SourceIndex(timetable, changes, events, specials)

    fun visibleSlot(day: LocalDate, period: Int, className: String, includesChanges: Boolean): Slot =
        visibility.visibleSlot(sourceIndex.slot(day, period, className, includesChanges), className)

    // region Times

    /** The time of a period when every shown lesson of the days and classes agrees on it. */
    fun commonPeriodTime(
        period: Int,
        days: List<LocalDate>,
        classes: List<String>,
        international: Boolean,
        matchedByRule: InternationalStudentRule? = null,
    ): String? {
        val times = mutableSetOf<String>()
        for (day in days) {
            val dayPlan = sourceIndex.plan(day)
            if (dayPlan.isNoClass && !dayPlan.apiNoClass) continue
            val plan = changePlan(day, classes, international, matchedByRule, period..period)
            for (className in classes) {
                val slot = plan.projectedSlot(className, period) ?: continue
                val visibleSpecials = slot.specialLessons.filter {
                    TimetableSchedule.shouldDisplay(it, international, matchedByRule)
                }
                val showsOther = slot.changes.isNotEmpty() ||
                    slot.baseLessons.any { TimetableSchedule.shouldDisplay(it, international, matchedByRule) }
                if (showsOther) times.add(slotTime(slot, day, className, period, emptyList()) ?: return null)
                if (visibleSpecials.isNotEmpty()) times.add(specialSlotTime(visibleSpecials, period) ?: return null)
                if (times.size > 1) return null
            }
        }
        return times.firstOrNull()
    }

    /** The row clocks for personal events in the timetable and the week widget. */
    fun personalEventPeriods(
        day: LocalDate,
        days: List<LocalDate>,
        count: Int,
        classes: List<String>,
        international: Boolean,
        matchedByRule: InternationalStudentRule? = null,
    ): List<IntRange?> {
        val confirmed = (1..count).map { minuteRange(commonPeriodTime(it, listOf(day), classes, international, matchedByRule)) }
        val applicable = classes.flatMap { sourceIndex.applicableSpecials(day, it) }
        return confirmed.mapIndexed { index, time ->
            if (time != null) return@mapIndexed time
            val period = index + 1
            val clock = agreed(applicable.map { it.periodTime(day.iso8601, period) })
                ?: ordinaryPeriodTime(day, period)
                ?: commonPeriodTime(period, days, classes, international, matchedByRule)
            // An inferred clock must never displace a lesson whose time we know.
            minuteRange(clock)?.takeUnless { inferred ->
                confirmed.indices.any { other ->
                    val lesson = confirmed[other] ?: return@any false
                    if (other < index) lesson.last >= inferred.first else lesson.first <= inferred.last
                }
            }
        }
    }

    fun slotTime(
        slot: Slot,
        day: LocalDate,
        className: String,
        period: Int,
        visibleSpecialLessons: List<SpecialItem>? = null,
    ): String? {
        if (slot.changes.isNotEmpty()) {
            if (!hasRequiredSpecialSources(day, className)) return null
            val applicable = sourceIndex.applicableSpecials(day, className)
            if (applicable.isNotEmpty()) return specialChangeTime(day, className, period..period, applicable)
        }
        val specialItems = visibleSpecialLessons ?: slot.specialLessons
        if (specialItems.isNotEmpty()) return specialSlotTime(specialItems, period)
        val sourceTimes = specials.flatMap { analysis ->
            specialLessonsAt(analysis, day, className, period)
                .mapNotNull { analysis.displayTime(it, period..period) }
        }.toSet()
        if (sourceTimes.isNotEmpty()) return sourceTimes.singleOrNull()
        val applicable = specials.filter { it.applies(day.iso8601, className) }
        if (applicable.isEmpty()) {
            val plan = sourceIndex.plan(day)
            return if (plan.apiTest || plan.apiTestReturn) null else ordinaryPeriodTime(day, period)
        }
        return agreed(applicable.map { it.periodTime(day.iso8601, period) })
    }

    private fun ordinaryPeriodTime(day: LocalDate, period: Int): String? =
        customTimes?.time(day, period) ?: TimetableSchedule.normalPeriodTime(period)

    private fun specialSlotTime(items: List<SpecialItem>, period: Int): String? = agreed(
        items.map { item -> agreed(sources(item).map { it.displayTime(item.lesson, period..period) }) },
    )

    private fun sources(item: SpecialItem): List<SpecialScheduleAnalysis> =
        specials.filter { it.kind == item.kind && item.lesson in it.lessons }

    private fun hasRequiredSpecialSources(day: LocalDate, className: String): Boolean {
        val plan = sourceIndex.plan(day)
        fun has(kind: SpecialScheduleKind) = specials.any { it.kind == kind && it.applies(day.iso8601, className) }
        return (!plan.apiTest || has(SpecialScheduleKind.exam)) && (!plan.apiTestReturn || has(SpecialScheduleKind.examReturn))
    }

    private fun specialLessonsAt(
        source: SpecialScheduleAnalysis, day: LocalDate, className: String, period: Int,
    ): List<SpecialScheduleLesson> = source.lessons.filter {
        it.date == day.iso8601 && it.className == className && it.period == period && visibility.shows(it)
    }

    private fun specialChangeTime(
        day: LocalDate,
        className: String,
        periods: IntRange,
        sources: List<SpecialScheduleAnalysis>,
    ): String? = agreed(
        sources.map { source ->
            joinedTime(periods) { period ->
                val lessons = specialLessonsAt(source, day, className, period)
                if (lessons.isEmpty()) {
                    source.periodTime(day.iso8601, period)
                } else {
                    agreed(lessons.map { source.displayTime(it, periods) })
                }
            }
        },
    )

    fun cardTime(block: GridBlock, day: LocalDate, className: String): String? =
        explicitSpecialClock(block, day, className) ?: ordinaryCardTime(block, day, className)

    private fun ordinaryCardTime(block: GridBlock, day: LocalDate, className: String): String? {
        val periods = block.startPeriod..block.endPeriod
        val content = block.content
        if (content is Content.Special) {
            val item = content.item
            val lesson = item.lesson
            if (block.startPeriod == block.endPeriod && lesson.spanStart == lesson.spanEnd) return item.timeRange
            return agreed(
                sources(item).map { source ->
                    joinedTime(periods) { period ->
                        agreed(sameLessons(source, lesson, day, className, period).map { source.displayTime(it, periods) })
                    }
                },
            )
        }
        if (content is Content.Change) {
            if (!hasRequiredSpecialSources(day, className)) return null
            val applicable = sourceIndex.applicableSpecials(day, className)
            if (applicable.isNotEmpty()) return specialChangeTime(day, className, periods, applicable)
        }
        fun time(period: Int): String? =
            slotTime(visibleSlot(day, period, className, includesChanges), day, className, period)
        val first = time(block.startPeriod) ?: return null
        if (block.startPeriod == block.endPeriod) return first
        return joined(first, time(block.endPeriod) ?: return null)
    }

    private fun sameLessons(
        source: SpecialScheduleAnalysis,
        lesson: SpecialScheduleLesson,
        day: LocalDate,
        className: String,
        period: Int,
    ): List<SpecialScheduleLesson> = source.lessons.filter {
        it.date == day.iso8601 && it.className == className && it.period == period && it.sameNames(lesson)
    }

    /** One time for each run of consecutive periods; null where the time is not certain. */
    fun changeTimeRanges(change: ScheduleChange): List<String?> {
        val day = SchoolDate(iso8601 = change.changeDate) ?: return emptyList()
        val periods = change.detailPeriods ?: return emptyList()
        val ranges = mutableListOf<IntRange>()
        for (period in periods.sorted()) {
            val last = ranges.lastOrNull()
            if (last != null && last.last + 1 == period) {
                ranges[ranges.lastIndex] = last.first..period
            } else {
                ranges.add(period..period)
            }
        }
        return ranges.map { cardTime(GridBlock(it.first, it.last, Content.Change(change)), day, change.displayClassName) }
    }

    /** For the lessons of the timetable PDF, which are always within the 8 standard periods. */
    fun normalTime(start: Int, end: Int, day: LocalDate? = null): String {
        fun time(period: Int) = day?.let { customTimes?.time(it, period) } ?: TimetableSchedule.normalPeriodTimes[period - 1]
        return joined(time(start), time(end))
    }

    // endregion

    // region Cards of a day

    fun blocks(
        day: LocalDate,
        className: String,
        international: Boolean,
        matchedByRule: InternationalStudentRule? = null,
    ): List<GridBlock> = TimetableSchedule.positioned(
        changePlan(day, listOf(className), international, matchedByRule).blocks(className, international, matchedByRule),
    ).map { it.block }

    fun changePlan(
        day: LocalDate,
        classes: List<String>,
        international: Boolean,
        matchedByRule: InternationalStudentRule? = null,
        periods: IntRange = TimetablePeriods.all,
    ): DayChangePlan = TimetableSchedule.dayChangePlan(
        day, classes, timetable, changes, includesChanges, events, specials, international, matchedByRule, sourceIndex, periods, visibility,
    )

    /** The other changes that affect the periods of [change], including kept previous ones of the paired class. */
    fun relatedChanges(change: ScheduleChange, day: LocalDate, classes: List<String>): List<ScheduleChange> {
        val className = change.displayClassName
        val periods = change.detailPeriods.orEmpty()
        val related = TimetableSchedule.changes(day, className, changes)
            .filter { other -> other != change && visibility.shows(other) && other.detailPeriods.orEmpty().any { it in periods } }
            .toMutableList()
        if (change.retainedFrom != null || changes?.isPartial != true) return related
        val counterparts = classes.filter { TimetableSchedule.compatibleAdditionalClass(it, className) }
        for (period in periods) {
            val lessons = visibleSlot(day, period, className, includesChanges = true).applicationLessons
                .filter { it != DayChangePlan.Lesson.Unoccupied }
            for (counterpart in counterparts) {
                val other = visibleSlot(day, period, counterpart, includesChanges = true)
                if (other.applicationLessons.none { it in lessons }) continue
                other.changes.filterTo(related) { it.retainedFrom != null && it !in related }
            }
        }
        return related
    }

    /** The exam subjects of a day, with the same lesson and change decisions as the timetable. */
    fun examSubjects(
        day: LocalDate,
        classes: List<String>,
        international: Boolean,
        matchedByRule: InternationalStudentRule? = null,
    ): List<String> {
        val plan = changePlan(day, classes, international, matchedByRule)
        val subjects = linkedSetOf<String>()
        for (name in classes) {
            for (period in TimetablePeriods.all) {
                for (application in plan.applications(name, period)) {
                    val lesson = application.affectedLesson as? DayChangePlan.Lesson.Special ?: continue
                    val change = application.memberships[name] ?: continue
                    if (lesson.kind != SpecialScheduleKind.exam || change.isCancellation) continue
                    val original = lesson.subject
                    val hidden = !international &&
                        TimetableSchedule.isInternationalStudentSubject(original, name, matchedByRule = matchedByRule)
                    if (!hidden) subjects.add(change.afterSubject.trim().ifEmpty { original })
                }
                plan.projectedSlot(name, period)?.specialLessons.orEmpty()
                    .filter {
                        it.kind == SpecialScheduleKind.exam && TimetableSchedule.shouldDisplay(it, international, matchedByRule)
                    }
                    .mapTo(subjects) { it.lesson.subject }
            }
        }
        return subjects.toList()
    }

    // endregion

    // region In progress

    /** The time printed for the whole card when the document gives one for consecutive periods. */
    private fun explicitSpecialClock(block: GridBlock, day: LocalDate, className: String): String? {
        if (block.startPeriod == block.endPeriod) return null
        val anchor = when (val content = block.content) {
            is Content.Normal -> return null
            is Content.Special -> content.item.lesson
            is Content.Change -> {
                if (content.change.isCancellation || !hasRequiredSpecialSources(day, className)) return null
                null
            }
        }
        val periods = block.startPeriod..block.endPeriod
        return agreed(
            sourceIndex.applicableSpecials(day, className)
                .map { it.independentContinuousClock(day.iso8601, className, periods, anchor) },
        )
    }

    /**
     * A merged card does not prove continuous activity. The merged time of a source is kept only when it
     * represents the whole original span.
     */
    private fun activityTimes(block: GridBlock, day: LocalDate, className: String): Set<String> {
        val periods = block.startPeriod..block.endPeriod
        val item = (block.content as? Content.Special)?.item
        val sources = if (item != null) sources(item) else specials.filter { it.applies(day.iso8601, className) }
        if (item == null && sources.isEmpty()) {
            // A period after the 8th has a time only when the school's data gives one (#259).
            return periods.map { ordinaryPeriodTime(day, it) ?: return emptySet() }.toSet()
        }
        return sources.map { source ->
            periods.flatMap { period ->
                val times = activityTimes(source, item, day, className, period, periods)
                if (times.isEmpty() || null in times) return emptySet()
                times.filterNotNull()
            }.toSet()
        }.distinct().singleOrNull().orEmpty()
    }

    private fun activityTimes(
        source: SpecialScheduleAnalysis,
        item: SpecialItem?,
        day: LocalDate,
        className: String,
        period: Int,
        periods: IntRange,
    ): List<String?> {
        val lessons = if (item != null) {
            sameLessons(source, item.lesson, day, className, period)
        } else {
            specialLessonsAt(source, day, className, period)
        }
        if (lessons.isEmpty() && item == null) return listOf(source.periodTime(day.iso8601, period))
        return lessons.map {
            if (it.timeRange == null) source.periodTime(day.iso8601, period) else source.displayTime(it, periods)
        }
    }

    /** The minutes from midnight during which the card is in progress, as inclusive ranges. */
    fun activityMinuteRanges(block: GridBlock, day: LocalDate, className: String): List<IntRange> {
        val content = block.content
        if (content is Content.Change && content.change.isCancellation) return emptyList()
        val explicit = explicitSpecialClock(block, day, className)
        val clocks: Collection<String?> = when {
            // Cards of ordinary lessons are only drawn together; the breaks inside them remain.
            content is Content.Normal -> (block.startPeriod..block.endPeriod).map { ordinaryPeriodTime(day, it) }
            explicit != null -> listOf(explicit)
            ordinaryCardTime(block, day, className) == null -> return emptyList()
            else -> activityTimes(block, day, className)
        }
        return clocks.mapNotNull { minuteRange(it) }
    }

    fun isInProgress(block: GridBlock, day: LocalDate, className: String, now: Instant): Boolean {
        if (day != now.schoolDate) return false
        val time = now.atZone(japanZone)
        val minute = time.hour * 60 + time.minute
        return activityMinuteRanges(block, day, className).any { minute in it }
    }

    // endregion

    // region Missing documents

    /** Missing input must not be presented as a confirmed day without lessons. */
    fun missingMessages(day: LocalDate, className: String): List<String> {
        val warning = if (sourceIndex.plan(day).weekdayOverrideConflict) listOf(DayIssue.WeekdayOverride.message) else emptyList()
        return warning + missingDocuments(day, className).map { it.message }
    }

    fun missingDocuments(day: LocalDate, className: String): List<MissingDocument> =
        missingIssues(day, className).mapNotNull { issue -> issue.document?.let { MissingDocument(it, issue.message) } }

    /** The issues of a day with the classes they affect; no class for an issue of the whole school. */
    fun dayIssues(day: LocalDate, classes: List<String>): List<AffectedIssue> {
        val issues = LinkedHashMap<DayIssue, MutableList<String>>()
        if (sourceIndex.plan(day).weekdayOverrideConflict) issues[DayIssue.WeekdayOverride] = mutableListOf()
        for (className in classes) {
            for (issue in missingIssues(day, className)) issues.getOrPut(issue) { mutableListOf() }.add(className)
        }
        return issues.map { AffectedIssue(it.key, it.value) }
    }

    /** The periods whose changes wait for a class definition; the 8 standard periods when the period is unreadable. */
    fun pendingChangePeriods(day: LocalDate, classes: List<String>): Set<Int> {
        if (!includesChanges) return emptySet()
        return sourceIndex.pendingChanges(day, classes)
            .flatMap { ScheduleChange.periods(it.period) ?: (1..TimetablePeriods.minimum).toList() }.toSet()
    }

    fun weekIssues(days: List<LocalDate>, classes: List<String>): List<WeekIssue> {
        val result = LinkedHashMap<DayIssue, LinkedHashMap<List<String>, MutableList<LocalDate>>>()
        for (day in days) {
            for ((issue, affected) in dayIssues(day, classes)) {
                result.getOrPut(issue) { LinkedHashMap() }.getOrPut(affected) { mutableListOf() }.add(day)
            }
        }
        return result.map { (issue, scopes) -> WeekIssue(issue, scopes.map { WeekIssue.Scope(it.value, it.key) }) }
    }

    private fun missingIssues(day: LocalDate, className: String): List<DayIssue> {
        val plan = sourceIndex.plan(day)
        val applicable = sourceIndex.applicableSpecials(day, className)
        val missing = mutableListOf<DayIssue>()
        for (kind in SpecialScheduleKind.entries) {
            val expected = if (kind == SpecialScheduleKind.exam) plan.apiTest else plan.apiTestReturn
            if (expected && applicable.none { it.kind == kind }) missing.add(DayIssue.Special(kind))
        }
        val ordinaryDay = (plan.weekdayOverride ?: day.schoolWeekday) <= 5 && !plan.isNoClass &&
            !plan.isSupplementary && !plan.apiTest && !plan.apiTestReturn && applicable.isEmpty()
        if (ordinaryDay) {
            val range = timetable?.let { TimetableSchedule.termRange(it) }
            when {
                timetable == null -> missing.add(DayIssue.TimetableMissing)
                range == null -> missing.add(DayIssue.TermUnknown)
                day !in range -> missing.add(DayIssue.OutsideTerm)
                className !in sourceIndex.normalClassCoverage -> missing.add(DayIssue.ClassMissing)
            }
        }
        return missing
    }

    data class MissingDocument(val document: RequiredDocument, val message: String)

    data class AffectedIssue(val issue: DayIssue, val classes: List<String>)

    sealed interface RequiredDocument {
        data object Timetable : RequiredDocument

        data class Special(val kind: SpecialScheduleKind) : RequiredDocument
    }

    data class DocumentNotice(val cause: Cause, val hasPrevious: Boolean, val previousTargetsUnknown: Boolean = false) {
        @Suppress("EnumEntryName")
        enum class Cause { unselected, pending, acquisitionFailure, analysisFailure, cancelled, previous }

        val showsWarning: Boolean
            get() = cause == Cause.acquisitionFailure || cause == Cause.analysisFailure || cause == Cause.previous

        fun message(title: String): String {
            val message = when (cause) {
                Cause.unselected -> tr("%@の資料は未選択です。", title)
                Cause.pending -> tr("%@の選択した資料はまだ反映されていません。", title)
                Cause.acquisitionFailure -> tr("%@の資料を取得できませんでした。", title)
                Cause.analysisFailure -> tr("%@の資料を解析できませんでした。", title)
                Cause.cancelled -> tr("%@の資料の処理を中止しました。", title)
                Cause.previous -> tr("%@の新しい資料はまだ反映されていません。", title)
            }
            return when {
                hasPrevious -> tr("%@適用できる範囲には保存済みの正常な解析結果を表示しています。", message)
                previousTargetsUnknown -> tr("%@前回の結果にも対象クラスの確認が残っています。利用できる変更を確認できません。", message)
                cause == Cause.unselected -> message
                else -> tr("%@正常な解析結果がありません。", message)
            }
        }

        fun weekSummary(title: String, busy: Boolean, hasUncoveredScope: Boolean = false): String? = when (cause) {
            Cause.cancelled -> null
            Cause.unselected -> tr("%@の資料は未選択", title)
            Cause.pending -> if (busy) null else tr("%@は未反映", title)
            else -> when {
                hasUncoveredScope -> tr("%@の一部は未反映", title)
                hasPrevious -> tr("%@は前回の結果を保持", title)
                previousTargetsUnknown -> tr("%@の対象は確認待ち", title)
                cause == Cause.acquisitionFailure -> tr("%@を取得できません", title)
                cause == Cause.analysisFailure -> tr("%@を解析できません", title)
                else -> tr("%@は未反映", title)
            }
        }

        companion object {
            /** Null when the selected document is in use and nothing failed since. */
            fun material(state: MaterialLibraryState, kind: MaterialKind, changeSchoolYear: Int?): DocumentNotice? {
                val source = state.record(kind)
                val attempt = state.attempts[kind.rawValue]
                val saved: Boolean
                val current: Boolean
                val failed: Boolean
                val cancelled: Boolean
                var previousTargetsUnknown = false
                if (kind == MaterialKind.changes) {
                    val analysis = state.changeAnalysis
                    previousTargetsUnknown = analysis?.hasOnlyUnresolvedTargets == true
                    saved = analysis != null && !previousTargetsUnknown
                    current = source != null && analysis?.matches(source, changeSchoolYear) == true
                    val failure = state.changeParseAttempt
                        ?.takeIf { source != null && it.matches(source.digest, changeSchoolYear) }?.failure
                    cancelled = failure?.code == ChangeParseError.Code.cancelled
                    failed = failure != null && !cancelled
                } else {
                    val analysis = state.pdfAnalyses[kind.rawValue]
                    saved = analysis != null
                    current = source != null && analysis != null && analysis.sourceDigest == source.digest &&
                        analysis.version == PDFAnalysis.currentVersion(kind)
                    val failure = state.pdfParseAttempts[kind.rawValue]
                        ?.takeIf { source != null && it.sourceDigest == source.digest }?.failure
                    cancelled = failure?.code == PDFParseError.Code.cancelled
                    failed = failure != null && !cancelled
                }
                return resolve(
                    selected = source != null,
                    saved = saved,
                    current = current,
                    acquisitionFailed = attempt?.failedToAcquire == true,
                    analysisFailed = failed,
                    cancelled = attempt?.wasCancelled == true || cancelled,
                    previousTargetsUnknown = previousTargetsUnknown,
                )
            }

            fun special(availability: SpecialScheduleAvailability, kind: SpecialScheduleKind): DocumentNotice? {
                if (!availability.ready) return null
                val source = availability.sources[kind]
                val attempt = availability.acquisitionAttempts[kind]
                val cancelled = source?.failure?.code == PDFParseError.Code.cancelled
                return resolve(
                    selected = source != null,
                    saved = availability.records[kind] != null,
                    current = availability.state(kind) == SpecialScheduleAvailability.State.current,
                    acquisitionFailed = attempt?.failedToAcquire == true || source?.acquisitionFailure != null,
                    analysisFailed = source?.failure != null && !cancelled,
                    cancelled = cancelled || attempt?.wasCancelled == true,
                )
            }

            private fun resolve(
                selected: Boolean,
                saved: Boolean,
                current: Boolean,
                acquisitionFailed: Boolean,
                analysisFailed: Boolean,
                cancelled: Boolean,
                previousTargetsUnknown: Boolean = false,
            ): DocumentNotice? {
                val cause = when {
                    acquisitionFailed -> Cause.acquisitionFailure
                    analysisFailed -> Cause.analysisFailure
                    cancelled -> Cause.cancelled
                    current -> return null
                    saved || previousTargetsUnknown -> Cause.previous
                    selected -> Cause.pending
                    else -> Cause.unselected
                }
                return DocumentNotice(cause, hasPrevious = saved, previousTargetsUnknown = previousTargetsUnknown)
            }
        }
    }

    sealed interface DayIssue {
        val document: RequiredDocument? get() = RequiredDocument.Timetable
        val message: String

        data object WeekdayOverride : DayIssue {
            override val document: RequiredDocument? get() = null
            override val message: String get() = tr("曜日振替を確定できません")
        }

        data object TimetableMissing : DayIssue {
            override val message: String get() = tr("通常時間割の解析結果がありません。")
        }

        data object TermUnknown : DayIssue {
            override val message: String get() = tr("通常時間割の学期を確認できません。元PDFを再解析してください。")
        }

        data object OutsideTerm : DayIssue {
            override val message: String get() = tr("この日に適用できる通常時間割がありません。")
        }

        data object ClassMissing : DayIssue {
            override val message: String get() = tr("このクラスの通常時間割がありません。")
        }

        data class Special(val kind: SpecialScheduleKind) : DayIssue {
            override val document: RequiredDocument get() = RequiredDocument.Special(kind)
            override val message: String get() = tr("%@が反映されていません。", kind.title)
        }
    }

    data class WeekIssue(val issue: DayIssue, val scopes: List<Scope>) {
        data class Scope(val dates: List<LocalDate>, val classes: List<String>)

        val id: DayIssue get() = issue

        val scopeLabel: String
            get() = scopes.joinToString(if (JapaneseDateDisplay.isEnglish(JapaneseDateDisplay.locale)) ", " else "、") { scope ->
                val dates = JapaneseDateDisplay.dateList(scope.dates)
                if (scope.classes.isEmpty()) dates else tr("%@（%@）", dates, TimetableDisplayText.classNames(scope.classes))
            }
    }

    // endregion

    companion object {
        fun schoolDay(date: Instant): LocalDate = date.schoolDate

        /** The minutes from midnight of a 「08:50〜09:35」 time; the last minute is the one before the end. */
        fun minuteRange(clock: String?): IntRange? {
            val ends = clock?.split("〜")?.takeIf { it.size == 2 } ?: return null
            val start = minutes(ends[0]) ?: return null
            val end = minutes(ends[1]) ?: return null
            return if (start < end) start until end else null
        }

        private fun minutes(value: String): Int? {
            val parts = value.split(":")
            if (parts.size != 2) return null
            val hour = parts[0].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
            val minute = parts[1].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
            return hour * 60 + minute
        }

        /** The one time every source gives; null when one is missing or they differ. */
        private fun agreed(times: List<String?>): String? = times.distinct().singleOrNull()

        private fun joined(first: String, last: String): String =
            "${first.substringBefore("〜")}〜${last.substringAfterLast("〜")}"

        /** From the start of the first period to the end of the last one; null when any time is unknown. */
        private inline fun joinedTime(periods: IntRange, time: (Int) -> String?): String? {
            val times = periods.map { time(it) ?: return null }
            return joined(times.first(), times.last())
        }
    }
}
