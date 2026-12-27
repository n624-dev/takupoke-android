package jp.n624.takupoke.core.changes

import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.common.InstantSerializer
import jp.n624.takupoke.core.common.SchoolDate
import kotlinx.serialization.Serializable

@Serializable
data class ChangeWeekdayConsent(val digest: String, val defaultYear: Int? = null, val parserVersion: Int) {
    fun matches(digest: String, defaultYear: Int?): Boolean =
        this.digest == digest && this.defaultYear == defaultYear && parserVersion == ChangeAnalysis.parserVersion
}

@Serializable
data class ChangeRowSkipConsent(
    val sourceIdentity: String,
    val digest: String,
    val defaultYear: Int? = null,
    val parserVersion: Int,
    val rows: List<Int>,
) {
    /** The decision belongs to the original rows, not to an app version; reuse still needs a fresh read. */
    fun identifies(sourceIdentity: String, digest: String, defaultYear: Int?): Boolean =
        this.sourceIdentity == sourceIdentity && this.digest == digest && this.defaultYear == defaultYear &&
            parserVersion in 1..ChangeAnalysis.parserVersion &&
            rows.isNotEmpty() && rows == rows.distinct().sorted() && rows.all { it in 1..ChangeNormalizer.maximumRows }

    fun matches(sourceIdentity: String, digest: String, defaultYear: Int?): Boolean =
        parserVersion == ChangeAnalysis.parserVersion && identifies(sourceIdentity, digest, defaultYear)
}

@Serializable
data class ChangeEditionProvenance(
    val sourceDigest: String,
    val sourceName: String,
    val parserVersion: Int,
    val defaultYear: Int? = null,
    @Serializable(with = InstantSerializer::class) val parsedAt: Instant,
    @Serializable(with = InstantSerializer::class) val sourceModifiedAt: Instant? = null,
)

@Serializable
data class RetainedChangeEdition(
    val sourceDigest: String,
    val sourceName: String,
    val parserVersion: Int,
    val defaultYear: Int? = null,
    @Serializable(with = InstantSerializer::class) val parsedAt: Instant,
    @Serializable(with = InstantSerializer::class) val sourceModifiedAt: Instant? = null,
    val personalSourceIdentity: String? = null,
    val sourceSelectionIdentity: String? = null,
    val records: List<ScheduleChange>,
) {
    val provenance: ChangeEditionProvenance
        get() = ChangeEditionProvenance(sourceDigest, sourceName, parserVersion, defaultYear, parsedAt, sourceModifiedAt)
}

@Serializable
data class ChangeManualNoticeEvidence(
    val personalResults: List<String>,
    val protectedPreviousResults: List<String>,
    /** Source values verified independently of the corrections and exclusions that were applied. */
    val verifiedOriginals: Map<String, String>,
    val verifiedExclusions: List<String>,
    val verifiedOriginalSubjects: Map<String, Subjects>? = null,
) {
    @Serializable
    data class Subjects(val before: String, val after: String) {
        constructor(record: ScheduleChange) : this(sha256(record.beforeSubject), sha256(record.afterSubject))
    }
}

@Serializable
data class ChangeAnalysis(
    @Serializable(with = InstantSerializer::class) val sourceModifiedAt: Instant? = null,
    val personalEdit: Boolean? = null,
    val personalSourceIdentity: String? = null,
    val sourceSelectionIdentity: String? = null,
    val version: Int = parserVersion,
    val sourceDigest: String,
    val sourceName: String,
    val defaultYear: Int? = null,
    @Serializable(with = InstantSerializer::class) val parsedAt: Instant,
    val records: List<ScheduleChange>,
    val weekdayConsent: ChangeWeekdayConsent? = null,
    val rowSkipConsent: ChangeRowSkipConsent? = null,
    val unresolvedTargets: List<ChangeUnresolvedTargets>? = null,
    val retainedEditions: List<RetainedChangeEdition>? = null,
    val undonePersonalNoticeFingerprints: List<String>? = null,
    val manualNoticeEvidence: ChangeManualNoticeEvidence? = null,
    /** Only a verified editor save can certify that every source row was excluded on purpose. */
    val excludedSourceRowCount: Int? = null,
) {
    constructor(sourceDigest: String, sourceName: String, defaultYear: Int?, parsedAt: Instant, resolution: ChangeResolution) : this(
        sourceDigest = sourceDigest,
        sourceName = sourceName,
        defaultYear = defaultYear,
        parsedAt = parsedAt,
        records = resolution.records,
        unresolvedTargets = resolution.unresolved.ifEmpty { null },
    )

    val pendingTargets: List<ChangeUnresolvedTargets> get() = unresolvedTargets.orEmpty()
    val pendingSelectableClasses: List<String> get() = ChangeUnresolvedTargets.selectableClasses(pendingTargets)
    val isPartial: Boolean get() = pendingTargets.isNotEmpty()
    val retainedRecords: List<RetainedChangeEdition>
        get() {
            val editions = retainedEditions.orEmpty()
            // Older readers reversed the list on each refresh. Keep ties stable and avoid guessing after a clock rollback.
            if (version < 18 && editions.size > 1 && editions.all { it.parsedAt <= parsedAt }) {
                return editions.sortedByDescending { it.parsedAt }
            }
            return editions
        }
    val hasOnlyUnresolvedTargets: Boolean
        get() = isPartial && records.isEmpty() && retainedRecords.all { it.records.isEmpty() }

    /** Kept earlier results come first, so that current rows override them. */
    val scheduleRecords: List<ScheduleChange>
        get() {
            val editions = retainedRecords
            if (editions.isEmpty()) return records
            val coverage = PendingChangeCoverage(pendingTargets)
            val retained = editions.asReversed().flatMap { edition ->
                edition.records.map { record ->
                    val remaining = coverage.affectedTimetablePeriods(record)
                    val narrowed = remaining != null && remaining != record.detailPeriods
                    record.copy(
                        retainedFrom = edition.provenance,
                        retainedPeriods = if (narrowed) remaining else record.retainedPeriods,
                    )
                }
            }
            return retained + records
        }

    fun pendingTargets(classes: List<String>, dates: ClosedRange<LocalDate>? = null): List<ChangeUnresolvedTargets> =
        pendingTargets.filter { target ->
            (classes.isEmpty() || classes.any(target.scope::includes)) &&
                (dates == null || SchoolDate(iso8601 = target.date)?.let { it in dates } == true)
        }

    val hasValidRecordCount: Boolean
        get() {
            if (records.isNotEmpty() || isPartial) {
                return excludedSourceRowCount == null && records.size <= ChangeNormalizer.maximumRecords &&
                    pendingTargets.size <= ChangeNormalizer.maximumRows &&
                    retainedRecords.sumOf { it.records.size } <= ChangeNormalizer.maximumRecords &&
                    (isPartial || retainedRecords.isEmpty())
            }
            return excludedSourceRowCount != null && excludedSourceRowCount in 1..ChangeNormalizer.maximumRows &&
                defaultYear != null && defaultYear in ChangeNormalizer.schoolYears &&
                !personalSourceIdentity.isNullOrEmpty() && weekdayConsent == null && rowSkipConsent == null
        }

    companion object {
        const val parserVersion = SchoolClassCatalog.xlsxParserVersion
    }
}

@Serializable
data class ChangeParseAttempt(
    @Serializable(with = InstantSerializer::class) val date: Instant,
    val sourceDigest: String? = null,
    val defaultYear: Int? = null,
    val failure: ChangeParseError? = null,
    val parserVersion: Int? = null,
) {
    fun matches(digest: String, defaultYear: Int?): Boolean =
        defaultYear != null && defaultYear in ChangeNormalizer.schoolYears &&
            sourceDigest == digest && this.defaultYear == defaultYear && parserVersion == ChangeAnalysis.parserVersion

    companion object {
        // Reopening the same workbook cannot supply a missing confirmation.
        private val retryable = setOf(
            ChangeParseError.Code.cancelled,
            ChangeParseError.Code.storage,
        )

        fun needsAnalysis(
            digest: String,
            defaultYear: Int?,
            analysis: ChangeAnalysis?,
            attempt: ChangeParseAttempt?,
            weekdayConsent: ChangeWeekdayConsent? = null,
            rowSkipConsent: ChangeRowSkipConsent? = null,
            personalSourceIdentity: String? = null,
        ): Boolean {
            // An invalid configured year must be corrected first.
            if (defaultYear == null || defaultYear !in ChangeNormalizer.schoolYears) return false
            val analyzed = analysis != null && analysis.sourceDigest == digest &&
                analysis.version == ChangeAnalysis.parserVersion && analysis.defaultYear == defaultYear &&
                analysis.personalSourceIdentity == personalSourceIdentity &&
                analysis.weekdayConsent == weekdayConsent && analysis.rowSkipConsent == rowSkipConsent
            val failed = attempt?.matches(digest, defaultYear) == true &&
                attempt.failure != null && attempt.failure.code !in retryable &&
                (attempt.failure.code != ChangeParseError.Code.staleConfirmation || personalSourceIdentity != null)
            return !analyzed && !failed
        }
    }
}
