package jp.n624.takupoke.core.changes

import java.io.File
import java.time.Instant
import jp.n624.takupoke.core.changes.ChangeParseError.Code
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibrary
import jp.n624.takupoke.core.materials.MaterialRecord
import jp.n624.takupoke.core.materials.MaterialSource

fun MaterialRecord.personalChangeIdentity(year: Int?): String? =
    if (year != null && source.personalChanges?.year == year) selectionIdentity else null

fun ChangeAnalysis.matches(record: MaterialRecord, defaultYear: Int?): Boolean =
    defaultYear != null && this.defaultYear == defaultYear && version == ChangeAnalysis.parserVersion &&
        sourceDigest == record.digest && personalSourceIdentity == record.personalChangeIdentity(defaultYear) &&
        weekdayConsent == record.source.weekdayConsent && rowSkipConsent == record.source.rowSkipConsent

fun ChangeEditBaseline(source: MaterialSource): ChangeEditBaseline =
    ChangeEditBaseline(source.personalChanges, source.weekdayConsent, source.rowSkipConsent)

/** Saved by an older parser, whether or not the configured school year allows a new analysis now. */
val MaterialLibrary.hasOldChangeAnalysis: Boolean
    get() {
        val record = state.record(MaterialKind.changes)
        if (record == null || localURL(MaterialKind.changes) == null) return false
        val attempt = state.changeParseAttempt
        val oldAnalysis = state.changeAnalysis?.let { it.version < ChangeAnalysis.parserVersion } == true
        val oldFailure = attempt != null && attempt.sourceDigest == record.digest &&
            (attempt.parserVersion?.let { it < ChangeAnalysis.parserVersion } ?: (attempt.failure?.code == Code.unknownAll))
        return oldAnalysis || oldFailure
    }

/** Whether an app update made the saved result or failure outdated. */
fun MaterialLibrary.needsStoredChangeAnalysis(defaultYear: Int?): Boolean {
    if (!hasOldChangeAnalysis) return false
    val record = state.record(MaterialKind.changes) ?: return false
    val attempt = state.changeParseAttempt
    // Reopening the same workbook cannot supply the missing confirmation.
    if (attempt?.matches(record.digest, defaultYear) == true && attempt.failure?.code == Code.staleConfirmation) return false
    return ChangeParseAttempt.needsAnalysis(
        digest = record.digest, defaultYear = defaultYear, analysis = state.changeAnalysis, attempt = attempt,
        weekdayConsent = record.source.weekdayConsent, rowSkipConsent = record.source.rowSkipConsent,
        personalSourceIdentity = record.personalChangeIdentity(defaultYear),
    )
}

/** Keeps the identity of an old selection before a refresh can replace the local file name. */
fun MaterialLibrary.stabilizeLegacyChangeSelection() {
    val record = state.record(MaterialKind.changes) ?: return
    if (record.source.selectionID != null) return
    persist(state.replacing(record.copy(source = record.source.copy(selectionID = record.storedName))))
}

fun MaterialLibrary.reanalyzeChanges(
    defaultYear: Int?,
    dateDerivedWeekdays: Boolean = false,
    authorizeWeekdayCorrection: Boolean = false,
    check: () -> Unit = {},
) {
    val (record, file) = changeFile() ?: throw ChangeParseError(Code.invalidArchive)
    val skip = record.source.rowSkipConsent?.takeIf { it.identifies(record.selectionIdentity, record.digest, defaultYear) }
    val resolution = XLSXReader.readForPreview(file, defaultYear, check)
        .resolution(defaultYear, dateDerivedWeekdays, skip?.rows.orEmpty().toSet(), check)
    val analysis = ChangeAnalysis(record.digest, record.originalName, defaultYear, Instant.now(), resolution).copy(
        weekdayConsent = if (dateDerivedWeekdays) weekdayConsent(record, defaultYear) else null,
        rowSkipConsent = skip?.copy(parserVersion = ChangeAnalysis.parserVersion),
    )
    check()
    try {
        saveChangeAnalysis(analysis, authorizeWeekdayCorrection = authorizeWeekdayCorrection, check = check)
    } catch (error: ChangeParseError) {
        throw error
    } catch (_: Exception) {
        throw ChangeParseError(Code.storage)
    }
}

/** Shows the rows of the current file without saving anything, after a failed weekday check or for pending targets. */
fun MaterialLibrary.previewChanges(defaultYear: Int? = null, check: () -> Unit = {}): ChangePreview {
    val year = defaultYear ?: state.changeParseAttempt?.defaultYear
    val (record, file) = changeFile() ?: throw ChangeParseError(Code.unsupported)
    val skip = record.source.rowSkipConsent?.takeIf { it.matches(record.selectionIdentity, record.digest, year) }
    if (!canPreview(record, year, hasSkippedRows = skip != null)) throw ChangeParseError(Code.unsupported)
    val table = XLSXReader.readForPreview(file, year, check)
    val resolution = ChangeNormalizer.resolve(
        table.rowsExcluding(table.placeholderRows), year, check, allowEmptyPreview = true,
        sourceRows = table.workbook?.rows, workbook = table.workbook,
    )
    check()
    return ChangePreview(
        sourceName = record.originalName, defaultYear = year, records = resolution.records, warnings = table.warnings,
        unresolvedTargets = resolution.unresolved, sourceIdentity = record.selectionIdentity, sourceDigest = record.digest,
        reviewRows = table.reviewRows, excludedRows = skip?.rows.orEmpty().toSet(),
        usesDateDerivedWeekdays = record.source.weekdayConsent?.matches(record.digest, year) == true,
    )
}

private val previewableAfter = setOf(Code.cancelled, Code.storage, Code.staleConfirmation)

private fun MaterialLibrary.canPreview(record: MaterialRecord, year: Int?, hasSkippedRows: Boolean): Boolean {
    val attempt = state.changeParseAttempt ?: return false
    if (attempt.sourceDigest != record.digest || attempt.parserVersion != ChangeAnalysis.parserVersion) return false
    val failed = attempt.defaultYear == year && attempt.failure?.let { it.permitsPreview || it.code in previewableAfter } == true
    val pending = state.changeAnalysis?.let { it.isPartial && it.matches(record, year) } == true
    return failed || pending || hasSkippedRows
}

/** Saves the decision of the confirmation screen, but only for the exact rows that it showed. */
fun MaterialLibrary.applyRowSkips(
    preview: ChangePreview,
    rows: Set<Int>,
    defaultYear: Int,
    correctWeekdays: Boolean = false,
    check: () -> Unit = {},
) {
    val (record, file) = changeFile() ?: throw ChangeParseError(Code.staleConfirmation)
    val useDate = correctWeekdays || record.source.weekdayConsent?.matches(record.digest, defaultYear) == true
    val current = preview.canSkipRows && preview.defaultYear == defaultYear && preview.parserVersion == ChangeAnalysis.parserVersion &&
        record.digest == preview.sourceDigest && record.selectionIdentity == preview.sourceIdentity
    if (!current || (rows.isEmpty() && !useDate)) throw ChangeParseError(Code.staleConfirmation)
    val table = XLSXReader.readForPreview(file, defaultYear, check)
    if (table.reviewRows != preview.reviewRows || table.warnings != preview.warnings) throw ChangeParseError(Code.staleConfirmation)

    val resolution = table.resolution(defaultYear, useDate, rows, check)
    val skip = ChangeRowSkipConsent(record.selectionIdentity, record.digest, defaultYear, ChangeAnalysis.parserVersion, rows.sorted())
    val analysis = ChangeAnalysis(record.digest, record.originalName, defaultYear, Instant.now(), resolution).copy(
        weekdayConsent = if (useDate) weekdayConsent(record, defaultYear) else null,
        rowSkipConsent = skip.takeIf { rows.isNotEmpty() },
    )
    check()
    saveChangeAnalysis(analysis, authorizeWeekdayCorrection = correctWeekdays, authorizeRowSkip = true, check = check)
}

internal data class ChangeFile(val record: MaterialRecord, val file: File)

internal fun MaterialLibrary.changeFile(): ChangeFile? {
    val record = state.record(MaterialKind.changes) ?: return null
    return localURL(MaterialKind.changes)?.let { ChangeFile(record, it) }
}

private fun weekdayConsent(record: MaterialRecord, defaultYear: Int?) =
    ChangeWeekdayConsent(record.digest, defaultYear, ChangeAnalysis.parserVersion)

private fun XLSXReader.PreviewTable.resolution(
    defaultYear: Int?, dateDerivedWeekdays: Boolean, skippingRows: Set<Int>, check: () -> Unit,
): ChangeResolution = ChangeNormalizer.resolve(
    acceptedRows(defaultYear, check, dateDerivedWeekdays, skippingRows), defaultYear, check,
    sourceRows = workbook?.rows, workbook = workbook,
)
