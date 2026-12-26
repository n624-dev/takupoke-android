package jp.n624.takupoke.core.changes

import java.time.Instant
import jp.n624.takupoke.core.changes.ChangeParseError.Code
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibrary
import jp.n624.takupoke.core.materials.MaterialRecord

/** Opens the current file for editing, with the saved edits on the rows that can be found again. */
fun MaterialLibrary.changeEditor(
    year: Int,
    sheet: String? = null,
    headerRow: Int? = null,
    check: () -> Unit = {},
): ChangeWorkbookReview {
    val (record, file) = changeFile() ?: throw ChangeParseError(Code.invalidArchive)
    val personal = record.source.personalChanges?.takeIf { it.year == year }
    val opened = try {
        XLSXReader.editableWorkbook(file, personal?.layout, sheet, headerRow, personal?.reviewedDigest == record.digest, check)
    } catch (failure: ChangeParseError) {
        if (failure.code != Code.missingSheet || personal == null || sheet != null) throw failure
        XLSXReader.editableWorkbook(file, layout = null, check = check).copy(requiresLayoutConfirmation = true)
    }
    val view = opened.copy(baseline = ChangeEditBaseline(record.source))
    if (personal == null) return view.copy(edits = view.table.legacyEdits(record, year, check))

    val restored = view.table.restoreDetailed(personal.rows, record.selectionIdentity, record.digest, year)
    return view.copy(
        edits = restored.edits,
        conflicts = restored.conflicts + unresolvedConflicts(view, personal, record.digest),
        previous = restored.unmatched + personal.history.map { it.withDateContext(personal.layout.headers, personal.year) },
    )
}

private fun ChangeEditTable.legacyEdits(record: MaterialRecord, year: Int, check: () -> Unit): Map<Int, ChangeRowEdit> {
    val weekday = record.source.weekdayConsent
    val skip = record.source.rowSkipConsent?.takeIf { it.identifies(record.selectionIdentity, record.digest, year) }
    return legacyEdits(
        weekday = weekday != null && weekday.digest == record.digest && weekday.defaultYear == year,
        excluded = skip?.rows.orEmpty().toSet(), defaultYear = year, check = check,
    )
}

/** Conflicts that were found earlier stay open until the user decides. */
private fun unresolvedConflicts(view: ChangeWorkbookReview, personal: PersonalChangeSettings, digest: String): Set<Int> {
    val ambiguous = personal.ambiguousRows.orEmpty()
    val scope = personal.ambiguousLayout ?: personal.layout
    val layout = view.layout
    val sameLayout = scope.sheet == layout.sheet && scope.headers == layout.headers && scope.original == layout.original &&
        scope.headerSources == layout.headerSources
    if (ambiguous.isEmpty() || !sameLayout) return emptySet()
    if (personal.reviewedDigest == digest && scope.headerRow == layout.headerRow) return ambiguous.intersect(view.table.rowIDs.toSet())
    val originals = (personal.ambiguousOriginals ?: personal.history.map { it.original }).toSet()
    return view.table.rowIDs.filter { view.table.original(it) in originals }.toSet()
}

/** [manual] is false when saved edits are applied again to a new edition of the file. */
fun MaterialLibrary.saveChangeEditor(
    view: ChangeWorkbookReview,
    year: Int,
    expectedIdentity: String,
    expectedDigest: String,
    edits: Map<Int, ChangeRowEdit>,
    manual: Boolean,
    check: () -> Unit = {},
) {
    val record = state.record(MaterialKind.changes) ?: throw ChangeParseError(Code.staleConfirmation)
    val current = record.digest == expectedDigest && record.selectionIdentity == expectedIdentity &&
        !view.requiresLayoutConfirmation && view.conflicts.isEmpty() &&
        (!manual || view.baseline == ChangeEditBaseline(record.source))
    if (!current) throw ChangeParseError(Code.staleConfirmation)
    val table = view.table
    val resolution = table.resolution(edits, year, check)
    if (resolution.isEmpty && !manual && record.source.personalChanges?.reviewedDigest != expectedDigest) {
        throw ChangeParseError(Code.staleConfirmation)
    }
    val rows = table.savedEdits(expectedIdentity, expectedDigest, year, edits, check)
    val previous = state.changeAnalysis
    val needsEvidence = manual || edits.isNotEmpty() || view.edits.isNotEmpty() || previous?.manualNoticeEvidence != null
    val decisions = TargetDecisions(view, edits, resolution, manual, check)
    val analysis = ChangeAnalysis(record.digest, record.originalName, year, Instant.now(), resolution).copy(
        sourceModifiedAt = record.sourceModifiedAt,
        personalEdit = manual,
        personalSourceIdentity = expectedIdentity,
        sourceSelectionIdentity = expectedIdentity,
        manualNoticeEvidence =
            if (needsEvidence) table.manualNoticeEvidence(edits, view.edits, resolution.records, previous, year, check) else null,
    ).retainLastKnown(
        previous, excludedRows = decisions.excludedRows, check = check, undoneTargetRows = decisions.undoneRows,
        undoneOriginals = decisions.undoneOriginals, excludedOriginals = decisions.excludedOriginals,
    ).copy(excludedSourceRowCount = if (resolution.isEmpty) excludedRowCount(table, rows) else null)
    check()
    val source = record.source.copy(
        personalChanges = PersonalChangeSettings(year, view.layout, rows, view.previous, reviewedDigest = record.digest),
        weekdayConsent = null, rowSkipConsent = null,
    )
    persist(
        state.replacing(record.copy(source = source)).copy(
            changeAnalysis = analysis,
            changeParseAttempt = ChangeParseAttempt(
                analysis.parsedAt, sourceDigest = record.digest, defaultYear = year, parserVersion = ChangeAnalysis.parserVersion,
            ),
        ),
    )
}

/** An empty result is only valid when every source row was excluded on purpose. */
private fun excludedRowCount(table: ChangeEditTable, rows: ChangeEdits?): Int {
    val count = table.rowIDs.size
    if (rows == null || rows.entries.size != count || !rows.entries.all { it.edit.excluded }) throw ChangeParseError(Code.storage)
    return count
}

/** The rows whose earlier results must not be kept for a pending 「全」. */
private class TargetDecisions(
    view: ChangeWorkbookReview,
    edits: Map<Int, ChangeRowEdit>,
    resolution: ChangeResolution,
    manual: Boolean,
    check: () -> Unit,
) {
    val excludedRows: Set<Int> = edits.filterValues { it.excluded }.keys
    val undoneRows: Set<Int>
    val undoneOriginals: Set<String>
    val excludedOriginals: Set<String>

    init {
        val table = view.table
        val targets = table.headers.indices.filter {
            val name = ChangeNormalizer.text(table.headers[it])
            name in ChangeNormalizer.requiredHeaders || ChangeNormalizer.token(name) in ChangeNormalizer.OptionalColumn.period.aliases
        }
        undoneRows = if (!manual) emptySet() else view.edits.filter { (row, prior) ->
            targets.any { it in prior.values && prior.values[it] != edits[row]?.values?.get(it) }
        }.keys
        val needed = resolution.unresolved.isNotEmpty() && (undoneRows.isNotEmpty() || excludedRows.isNotEmpty())
        val headers = table.originalHeaders ?: table.headers
        fun original(row: Int) = ChangeNormalizer.originalText(table.rows[row - 1], headers)
        val counts = if (!needed) emptyMap() else table.rowIDs.groupingBy {
            check()
            original(it)
        }.eachCount()
        // Only a text that occurs once can be followed into another edition.
        fun uniqueOriginals(rows: Set<Int>) = if (!needed) emptySet() else rows.mapNotNull {
            check()
            original(it).takeIf { text -> counts[text] == 1 }
        }.toSet()
        undoneOriginals = uniqueOriginals(undoneRows)
        excludedOriginals = uniqueOriginals(excludedRows)
    }
}

/**
 * Anchors active edits to the new file even when another row of it is invalid. An edit that the
 * school's correction replaced must not come back when the old text returns.
 */
fun MaterialLibrary.reconcileChangeEdits(view: ChangeWorkbookReview, year: Int) {
    val record = state.record(MaterialKind.changes) ?: return
    val previous = record.source.personalChanges ?: return
    if (previous.year != year || previous.reviewedDigest == record.digest) return
    val conflicts = view.conflicts.sorted()
    val updated = previous.copy(
        rows = view.table.savedEdits(record.selectionIdentity, record.digest, year, view.edits),
        history = view.previous,
        reviewedDigest = record.digest.takeUnless { view.requiresLayoutConfirmation },
        ambiguousRows = conflicts,
        ambiguousOriginals = conflicts.map { view.table.original(it) },
        ambiguousLayout = view.layout.takeIf { conflicts.isNotEmpty() },
    )
    persist(state.replacing(record.copy(source = record.source.copy(personalChanges = updated))))
}

/** Turns the older consents into edits while the original file still exists. */
fun MaterialLibrary.legacyChangeSettings(check: () -> Unit = {}): PersonalChangeSettings? {
    val record = state.record(MaterialKind.changes) ?: return null
    if (record.source.personalChanges != null) return null
    val year = record.source.rowSkipConsent?.defaultYear ?: record.source.weekdayConsent?.defaultYear ?: return null
    val view = changeEditor(year, check = check)
    val rows = view.table.savedEdits(record.selectionIdentity, record.digest, year, view.edits, check) ?: return null
    return PersonalChangeSettings(year, view.layout, rows, history = emptyList())
}

fun MaterialLibrary.captureLegacyChangeEdits(check: () -> Unit = {}) {
    val settings = legacyChangeSettings(check) ?: return
    val record = state.record(MaterialKind.changes) ?: return
    check()
    persist(state.replacing(record.copy(source = record.source.copy(personalChanges = settings))))
}
