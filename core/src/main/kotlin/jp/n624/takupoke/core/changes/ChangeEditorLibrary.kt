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
    // Older readers also saved the digest when reconciliation picked an unconfirmed header.
    val stale = state.changeParseAttempt?.let {
        it.sourceDigest == record.digest && it.defaultYear == year && it.failure?.code == Code.staleConfirmation
    } == true
    val anchor = personal?.rows?.reviewedHeaderRow
    val confirmed = personal != null && personal.reviewedDigest == record.digest && !stale &&
        // Without edits below the header, only a recorded confirmation proves that the user chose it.
        if (anchor != null) anchor == personal.layout.headerRow
        else personal.confirmation == ChangeLayoutConfirmation(record.digest, personal.layout.sheet, personal.layout.headerRow)
    val opened = try {
        XLSXReader.editableWorkbook(file, personal?.layout, sheet, headerRow, confirmed, check)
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
    val decisions = TargetDecisions(view, edits, resolution, previous, manual, check)
    val analysis = ChangeAnalysis(record.digest, record.originalName, year, Instant.now(), resolution).copy(
        sourceModifiedAt = record.sourceModifiedAt,
        personalEdit = manual,
        personalSourceIdentity = expectedIdentity,
        sourceSelectionIdentity = expectedIdentity,
        manualNoticeEvidence =
            if (needsEvidence) table.manualNoticeEvidence(edits, view.edits, resolution.records, previous, year, check) else null,
    ).retainLastKnown(
        previous, excludedRows = decisions.excludedRows, check = check, undoneTargetRows = decisions.undoneRows,
        uniqueOriginalRows = decisions.uniqueOriginalRows,
    ).copy(excludedSourceRowCount = if (resolution.isEmpty) excludedRowCount(table, rows) else null)
    check()
    val confirmation = ChangeLayoutConfirmation(record.digest, view.layout.sheet, view.layout.headerRow)
    val source = record.source.copy(
        personalChanges = PersonalChangeSettings(
            year, view.layout, rows, view.previous, reviewedDigest = record.digest,
            confirmation = confirmation.takeIf { manual || it == record.source.personalChanges?.confirmation },
        ),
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
    previous: ChangeAnalysis?,
    manual: Boolean,
    check: () -> Unit,
) {
    val excludedRows: Set<Int> = edits.filterValues { it.excluded }.keys
    val undoneRows: Set<Int>
    val uniqueOriginalRows: Map<String, Int>

    init {
        val table = view.table
        val before = targetColumns(view.baseline?.personal?.layout?.headers ?: table.headers)
        val after = targetColumns(table.headers)
        undoneRows = if (!manual) emptySet() else view.edits.filter { (row, prior) ->
            prior.values.any { (column, value) ->
                val target = before.getOrNull(column)
                target != null && (target != after.getOrNull(column) || value != edits[row]?.values?.get(column))
            }
        }.keys
        val legacy = previous != null && (previous.version < 18 || previous.retainedRecords.any { it.parserVersion < 18 })
        val needed = resolution.unresolved.isNotEmpty() && (legacy || undoneRows.isNotEmpty() || excludedRows.isNotEmpty())
        uniqueOriginalRows = if (!needed || previous == null) emptyMap() else table.uniqueRows(previous, check)
    }

    private fun ChangeEditTable.uniqueRows(previous: ChangeAnalysis, check: () -> Unit): Map<String, Int> {
        // Count all physical rows, including excluded and unresolved copies.
        val originals = rowIDs.groupBy {
            check()
            originalRowFingerprint(it)
        }.filterValues { it.size == 1 }.mapValues { it.value.single() }
        val legacy = previous.records.any { it.originalRowFingerprint == null } ||
            previous.retainedRecords.any { edition -> edition.records.any { it.originalRowFingerprint == null } }
        if (!legacy) return originals

        // Older records only have the joined text.
        val labels = originalHeaders ?: headers
        val byText = rowIDs.groupBy {
            check()
            ChangeNormalizer.originalText(rows[it - 1], labels)
        }.filterValues { it.size == 1 && hasClearBoundaries(it.single(), labels) }.mapValues { it.value.single() }
        return originals + byText
    }

    /** Whether the joined text of a row still tells its cells apart. Empty cells are not part of the text. */
    private fun ChangeEditTable.hasClearBoundaries(row: Int, labels: List<String>): Boolean {
        val cells = rows[row - 1].withIndex().filter { it.value.isNotEmpty() }
        val titles = cells.map { ChangeNormalizer.columnTitle(labels, it.index) }
        return titles.distinct().size == titles.size && titles.none { " | " in it || ':' in it } && cells.none { " | " in it.value }
    }

    private fun targetColumns(headers: List<String>) = headers.map {
        val name = ChangeNormalizer.text(it)
        val period = ChangeNormalizer.OptionalColumn.period
        when {
            name in ChangeNormalizer.requiredHeaders -> name
            ChangeNormalizer.token(name) in period.aliases -> period.rawValue
            else -> null
        }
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
        confirmation = null,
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
