package jp.n624.takupoke.core.changes

import jp.n624.takupoke.core.changes.ChangeManualNoticeEvidence.Subjects
import jp.n624.takupoke.core.changes.ChangeNormalizer.ClassScope
import jp.n624.takupoke.core.changes.ChangeNormalizer.OptionalColumn
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.Change

/**
 * Separates changes by the school from corrections by the user, so that a notification never reports
 * the user's own edit. What cannot be verified against the source is protected instead of reported.
 */
internal fun ChangeEditTable.manualNoticeEvidence(
    edits: Map<Int, ChangeRowEdit>,
    previousEdits: Map<Int, ChangeRowEdit>,
    accepted: List<ScheduleChange>,
    previous: ChangeAnalysis?,
    year: Int,
    check: () -> Unit,
): ChangeManualNoticeEvidence {
    val previousRecords = previous?.scheduleRecords.orEmpty()
    val originals = schoolNoticeRecords(year, check) ?: return ChangeManualNoticeEvidence(
        personalResults = accepted.map { Change.from(it).fingerprint }.sorted(),
        protectedPreviousResults = previousRecords.map { Change.from(it).fingerprint }.sorted(),
        verifiedOriginals = emptyMap(), verifiedExclusions = emptyList(),
    )
    val schoolByRow = originals.map { SchoolResult(it, Change.from(it)) }.groupBy { it.record.sourceRow }
    val prior = PriorResults(previousRecords, previous?.manualNoticeEvidence, check)

    val personal = mutableSetOf<String>()
    val verified = mutableMapOf<String, String>()
    val verifiedSubjects = mutableMapOf<String, Subjects>()
    val applied = mutableSetOf<Change>()
    for (record in accepted) {
        check()
        val actual = Change.from(record)
        applied += actual
        val source = schoolByRow[record.sourceRow].orEmpty().firstOrNull { (_, identity) ->
            identity.date == actual.date && identity.className == actual.className && identity.period == actual.period
        }
        if (source == null) {
            personal += actual.fingerprint
            continue
        }
        val local = source.identity.fingerprint in prior.school && actual !in prior.applied
        if (source.identity != actual || record.personallyEdited == true || local) {
            verified[actual.fingerprint] = source.identity.fingerprint
            verifiedSubjects[actual.fingerprint] = Subjects(source.record)
        }
        if (local) personal += actual.fingerprint
    }

    val affected = (edits.filterValues { !it.isEmpty }.keys + previousEdits.filterValues { !it.isEmpty }.keys)
        .filter { it !in schoolByRow }.map { row ->
            check()
            UnverifiedNoticeRow(this, row, year)
        }.groupBy { it.date }
    val currentSchool = schoolByRow.values.flatten().map { it.identity.fingerprint }.toSet()
    val protected = prior.results.filter { result ->
        if (result.applied in applied) return@filter false
        check()
        if (result.original == null || result.original in currentSchool) return@filter true
        val subjects = prior.subjects(result)
        (affected[result.record.changeDate].orEmpty() + affected[null].orEmpty()).any { it.mayDescribe(result.record, subjects) }
    }
    return ChangeManualNoticeEvidence(
        personalResults = personal.sorted(),
        protectedPreviousResults = protected.map { it.applied.fingerprint }.distinct().sorted(),
        verifiedOriginals = verified,
        verifiedExclusions = originals.filter { edits[it.sourceRow]?.excluded == true }.map { Change.from(it).fingerprint }.sorted(),
        verifiedOriginalSubjects = verifiedSubjects.ifEmpty { null },
    )
}

private data class SchoolResult(val record: ScheduleChange, val identity: Change)

/** [original] is the school's result behind an applied one; null when it was never verified. */
private class PriorResult(val record: ScheduleChange, val applied: Change, val original: String?)

private class PriorResults(records: List<ScheduleChange>, private val evidence: ChangeManualNoticeEvidence?, check: () -> Unit) {
    val results: List<PriorResult> = records.map { record ->
        check()
        val applied = Change.from(record)
        val changed = record.personallyEdited == true || evidence?.personalResults?.contains(applied.fingerprint) == true
        PriorResult(record, applied, evidence?.verifiedOriginals?.get(applied.fingerprint) ?: applied.fingerprint.takeUnless { changed })
    }
    val applied: Set<Change> = results.map { it.applied }.toSet()
    val school: Set<String> = evidence?.verifiedExclusions.orEmpty().toSet() + results.mapNotNull { it.original }

    /** The printed values of the earlier source, even when the earlier display was corrected. */
    fun subjects(result: PriorResult): Subjects? =
        evidence?.verifiedOriginalSubjects?.get(result.applied.fingerprint)
            ?: if (result.original == result.applied.fingerprint) Subjects(result.record) else null
}

/** The readable parts of an edited row whose original is not valid. A null part could be anything. */
private class UnverifiedNoticeRow(private val table: ChangeEditTable, private val row: Int, year: Int) {
    private val values = table.values(at = row, defaultYear = year)
    private val names = table.headers.map(ChangeNormalizer::text)
    private val aliases = OptionalColumn.columns(names)

    val date: String? = table.normalizedDate(values, row, ChangeRowEdit(), year)
    private val grades = readable(ChangeNormalizer.gradeHeader) { ChangeNormalizer.years(it).toSet() }
    private val classes = readable(ChangeNormalizer.classHeader, ChangeNormalizer::classScope)
    private val periods = optional(OptionalColumn.period)?.let { ScheduleChange.periods(it) }?.toSet()
    private val before = optional(OptionalColumn.before)?.let(::sha256)
    private val after = optional(OptionalColumn.after)?.let(::sha256)
    private val subject = optional(OptionalColumn.subject)?.let(::sha256)

    private fun value(column: Int): String? =
        if (table.cellIssues[row]?.get(column) != null) null else ChangeNormalizer.number(values[column]).ifEmpty { null }

    private fun optional(field: OptionalColumn): String? = aliases[field].orEmpty().mapNotNull(::value).distinct().singleOrNull()

    private fun <T> readable(header: String, parse: (String) -> T): T? {
        val text = names.indexOf(header).takeIf { it >= 0 }?.let(::value) ?: return null
        return try {
            parse(text)
        } catch (_: ChangeParseError) {
            null
        }
    }

    fun mayDescribe(record: ScheduleChange, subjects: Subjects?): Boolean {
        val recordPeriods = record.detailPeriods
        if (periods != null && recordPeriods != null && recordPeriods.none { it in periods }) return false
        return mayHaveSubjects(subjects) && mayConcern(record.displayClassName)
    }

    private fun mayHaveSubjects(subjects: Subjects?): Boolean {
        if (subjects == null) return true
        if (before != null && before != subjects.before || after != null && after != subjects.after) return false
        return before != null || after != null || subject == null || subject == subjects.after || subject == subjects.before
    }

    private fun mayConcern(className: String): Boolean {
        val parts = className.split("_").filter { it.isNotEmpty() }
        if (parts.size != 2) return true
        val (grade, classroom) = parts
        val targets = (classes as? ClassScope.Explicit)?.classes
        if (targets != null && grades != null) {
            return grades.any { year -> targets.any { ChangeNormalizer.canonicalClassName(year + "_" + it) == className } }
        }
        if (grades != null && grade !in grades) return false
        return targets == null || classroom in targets || (grade == "AI" && "AI" in targets)
    }
}
