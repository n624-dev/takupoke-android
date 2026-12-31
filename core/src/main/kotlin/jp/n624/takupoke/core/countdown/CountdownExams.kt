package jp.n624.takupoke.core.countdown

import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.changes.matches
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.mapping.MappingRules
import jp.n624.takupoke.core.mapping.isInternationalStudentChangeField
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.materials.SpecialScheduleStore
import jp.n624.takupoke.core.materials.SpecialSchedulesModelState
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleAvailability
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.times.TimetableTimes
import jp.n624.takupoke.core.timetable.ArtElective
import jp.n624.takupoke.core.timetable.LessonVisibility
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import jp.n624.takupoke.core.timetable.TimetableSchedule

/** The classes chosen for the timetable. */
data class CountdownClassSelection(val classes: List<String>, val international: Boolean, val art: ArtElective? = null) {
    internal val revision = listOfNotNull(international.toString(), LessonVisibility(art, classes).artRevision).joinToString("|")

    /** Identifies the selection without naming it. Null when no class is chosen. */
    val scope: String?
        get() = if (classes.isEmpty()) null else hash(listOf(revision) + classes.sorted())
}

/** The accepted documents from which the exam days of the selected classes are read. */
data class CountdownExamSources(
    val materials: MaterialLibraryState,
    val materialsReady: Boolean,
    val materialsFailed: Boolean,
    val changeSchoolYear: Int?,
    val specials: SpecialScheduleAvailability,
    val specialAnalyses: List<SpecialScheduleAnalysis>,
    val rejectedExamRecovery: Boolean = false,
    val events: PDFAnalysis? = null,
    val times: TimetableTimes? = null,
    val mapping: MappingRules? = null,
    val mappingRevision: String? = null,
    val sourceIndex: TimetableSchedule.SourceIndex? = null,
)

val SpecialSchedulesModelState.countdownAvailability: SpecialScheduleAvailability
    get() = availability.copy(ready = operation.countdownReady, failed = operation.documentFailed)

fun CountdownAvailability.Companion.classExamInputIssue(
    state: MaterialLibraryState,
    ready: Boolean,
    failed: Boolean,
    schoolYear: Int?,
    rejectedExamRecovery: Boolean = false,
): CountdownAvailability? {
    if (rejectedExamRecovery) return CountdownAvailability.analysisFailed
    if (!ready) return if (failed) CountdownAvailability.changesUnavailable else CountdownAvailability.loading
    val source = state.record(MaterialKind.changes)
        ?: return CountdownAvailability.changesUnavailable
            .takeIf { state.attempts[MaterialKind.changes.rawValue]?.failedToAcquire == true }
    return if (state.changeAnalysis?.matches(source, schoolYear) == true) null else CountdownAvailability.changesUnconfirmed
}

/** One card for each coming exam day of the selected classes, or one card that says why there is none. */
internal fun selectedClassCards(
    automatic: CountdownAutomatic,
    selection: CountdownClassSelection,
    sources: CountdownExamSources?,
    period: SchoolDataPeriod?,
    today: LocalDate,
    now: Instant,
    includesDay: (LocalDate) -> Boolean = { it >= today },
): List<CountdownCard> {
    fun placeholder(availability: CountdownAvailability) = listOf(placeholder(automatic, availability))
    val scope = selection.scope ?: return placeholder(CountdownAvailability.noClass)
    // The saved files are not open: that says nothing about the exams, and no reservation is later than its period.
    if (period == null) return placeholder(CountdownAvailability.loading)
    val expiry = period.takeIf { it == SchoolDataPeriod(today) }?.endsAt
    if (expiry == null || now >= expiry) return placeholder(CountdownAvailability.expired)
    if (sources == null) return placeholder(CountdownAvailability.loading)

    val materials = sources.materials
    val inputIssue = CountdownAvailability.classExamInputIssue(
        materials, sources.materialsReady, sources.materialsFailed, sources.changeSchoolYear, sources.rejectedExamRecovery,
    )
    // Waiting for changes must not hide a failed or removed exam.
    if (inputIssue != null && inputIssue != CountdownAvailability.loading && !inputIssue.usesSavedDates) return placeholder(inputIssue)
    val specials = sources.specials
    if (!specials.ready) {
        return placeholder(if (specials.failed) CountdownAvailability.analysisFailed else CountdownAvailability.loading)
    }
    val source = specials.sources[SpecialScheduleKind.exam]
    val record = specials.records[SpecialScheduleKind.exam] ?: return placeholder(
        when {
            source == null -> CountdownAvailability.noDocument
            source.failure != null -> CountdownAvailability.analysisFailed
            else -> CountdownAvailability.notAnalysed
        },
    )
    if (SchoolDataPeriod.current(record.acquiredAt) != period) return placeholder(CountdownAvailability.expired)
    // Older readable editions are previous results until a successful local upgrade replaces them.
    if (record.digest != record.analysis.sourceDigest || record.analysis.version !in SpecialScheduleStore.readableVersions) {
        return placeholder(CountdownAvailability.analysisFailed)
    }
    if (inputIssue == CountdownAvailability.loading) return placeholder(inputIssue)
    val current = specials.state(SpecialScheduleKind.exam) == SpecialScheduleAvailability.State.current
    val availability = inputIssue
        ?: if (current) CountdownAvailability.available else CountdownAvailability.previousResult

    val schedule = TimetableDaySchedule(
        materials.pdfAnalyses[MaterialKind.timetable.rawValue], materials.changeAnalysis, sources.events,
        sources.specialAnalyses, includesChanges = true, customTimes = sources.times, sourceIndex = sources.sourceIndex,
        visibility = LessonVisibility(selection.art, selection.classes, sources.mapping),
    )
    val days = record.analysis.coveredDates.mapNotNull { SchoolDate(iso8601 = it) }.distinct().sorted()
    val cards = days.filter { day -> includesDay(day) && day.dateInJapan()?.let { it < expiry } == true }.mapNotNull { day ->
        val subjects = schedule.examSubjects(day, selection.classes, selection.international) { subject, name, year ->
            sources.mapping?.isInternationalStudentChangeField(subject, name, year) == true
        }
        if (subjects.isEmpty()) return@mapNotNull null
        val evidence = listOf(
            day.iso8601, record.digest, materials.changeAnalysis?.sourceDigest.orEmpty(), sources.mappingRevision.orEmpty(),
            selection.revision,
        ) + selection.classes + subjects
        CountdownCard(
            automatic.id, automatic.mode.label, CountdownDates(automatic.mode.label, listOf(CountdownRange(day, day))),
            automatic.preferences, availability, expiry = expiry, classSubjects = subjects,
            evidence = hash(evidence), classScope = scope,
            sourceReplaced = source != null && source.digest != record.digest,
        )
    }
    return cards.ifEmpty { placeholder(inputIssue ?: CountdownAvailability.noExam) }
}

internal fun placeholder(automatic: CountdownAutomatic, availability: CountdownAvailability) =
    CountdownCard(automatic.id, automatic.mode.label, null, automatic.preferences, availability)

private fun hash(parts: List<String>): String = MessageDigest.getInstance("SHA-256")
    .digest(parts.joinToString("\u0000").encodeToByteArray()).joinToString("") { "%02x".format(it) }
