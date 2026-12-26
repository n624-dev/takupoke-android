package jp.n624.takupoke.core.changes

import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.Change

/**
 * Keeps the last known results only for the day, grade and period whose 「全」 is still undefined.
 * Results that the user took back, by exclusion or by undoing a correction, do not return.
 */
fun ChangeAnalysis.retainLastKnown(
    previous: ChangeAnalysis?,
    excludedRows: Set<Int> = emptySet(),
    check: () -> Unit = {},
    undoneTargetRows: Set<Int> = emptySet(),
    undoneOriginals: Set<String> = emptySet(),
    excludedOriginals: Set<String> = emptySet(),
): ChangeAnalysis {
    if (!isPartial || previous == null) return this
    val decisions = TakenBack(this, excludedRows, undoneTargetRows, undoneOriginals, excludedOriginals)
    val undone = mutableSetOf<String>()
    if (previous.sourceDigest == sourceDigest) undone += previous.undonePersonalNoticeFingerprints.orEmpty()
    val unseen = UnseenPeriods(PendingChangeCoverage(pendingTargets))
    val current = records.map { Change.from(it) }.toSet()

    val retained = (listOf(previous.asEdition()) + previous.retainedRecords).mapNotNull { edition ->
        val sourceRows = decisions.sourceRows(edition, check)
        val kept = edition.records.mapNotNull { record ->
            check()
            if (!unseen.coverage.includes(record)) return@mapNotNull null
            val identity = Change.from(record)
            if (decisions.include(record, edition, sourceRows)) {
                undone += identity.fingerprint
                return@mapNotNull null
            }
            if (identity.fingerprint in undone || identity in current) null else unseen.take(record, identity)
        }
        if (kept.isEmpty()) null else edition.copy(records = kept)
    }
    if (retained.sumOf { it.records.size } > ChangeNormalizer.maximumRecords) throw ChangeParseError(ChangeParseError.Code.limit)
    return copy(
        retainedEditions = retained.ifEmpty { null },
        undonePersonalNoticeFingerprints = undone.sorted().ifEmpty { null },
    )
}

private fun ChangeAnalysis.asEdition() = RetainedChangeEdition(
    sourceDigest = sourceDigest, sourceName = sourceName, parserVersion = version, defaultYear = defaultYear, parsedAt = parsedAt,
    sourceModifiedAt = sourceModifiedAt, personalSourceIdentity = personalSourceIdentity,
    sourceSelectionIdentity = sourceSelectionIdentity, records = records,
)

/** Decides whether an earlier result comes from a row that the user excluded or whose correction was undone. */
private class TakenBack(
    private val analysis: ChangeAnalysis,
    private val excludedRows: Set<Int>,
    private val undoneTargetRows: Set<Int>,
    private val undoneOriginals: Set<String>,
    private val excludedOriginals: Set<String>,
) {
    private val currentRows by lazy { analysis.records.associateBy { it.sourceRow } }

    /** The rows of an edition that have a decided original text. */
    fun sourceRows(edition: RetainedChangeEdition, check: () -> Unit): Map<String, Set<Int>> {
        val rows = mutableMapOf<String, MutableSet<Int>>()
        for (record in edition.records) {
            if (record.rawText !in excludedOriginals && record.rawText !in undoneOriginals) continue
            check()
            record.sourceRow?.let { rows.getOrPut(record.rawText) { mutableSetOf() }.add(it) }
        }
        return rows
    }

    fun include(record: ScheduleChange, edition: RetainedChangeEdition, sourceRows: Map<String, Set<Int>>): Boolean {
        val corrected = record.personallyEdited == true
        val row = record.sourceRow
        if (edition.sourceDigest == analysis.sourceDigest && row != null) {
            if (row in excludedRows || (corrected && row in undoneTargetRows)) return true
            // A reset saved by an older reader no longer has an active edit to compare on reanalysis.
            if (corrected && edition.parserVersion < 18 && edition.defaultYear == analysis.defaultYear &&
                analysis.personalSourceIdentity != null && edition.personalSourceIdentity == analysis.personalSourceIdentity
            ) {
                val current = currentRows[row]
                return current != null && current.rawText == record.rawText &&
                    (current.changeDate != record.changeDate || current.period != record.period)
            }
            return false
        }
        // In another version of the file only a text that occurs once can identify the row.
        if (sourceRows[record.rawText]?.size != 1) return false
        val undone = corrected && analysis.personalSourceIdentity != null &&
            edition.personalSourceIdentity == analysis.personalSourceIdentity && record.rawText in undoneOriginals
        val excluded = analysis.sourceSelectionIdentity != null &&
            (edition.sourceSelectionIdentity ?: edition.personalSourceIdentity) == analysis.sourceSelectionIdentity &&
            record.rawText in excludedOriginals
        return undone || excluded
    }
}

/** An older edition only fills periods that no newer edition has filled. */
private class UnseenPeriods(val coverage: PendingChangeCoverage) {
    // The identity keeps repeated rows apart and follows a row across file versions.
    private val periods = mutableMapOf<Change, MutableSet<Int>>()
    private val unreadable = mutableSetOf<Change>()

    fun take(record: ScheduleChange, identity: Change): ScheduleChange? {
        val affected = coverage.affectedTimetablePeriods(record)
            ?: return if (record.retainedPeriods == null && unreadable.add(identity)) record else null
        val seen = periods.getOrPut(identity) { mutableSetOf() }
        val unseen = affected.filter { it !in seen }
        if (unseen.isEmpty()) return null
        seen += unseen
        return record.copy(retainedPeriods = unseen.takeIf { it != ScheduleChange.periods(record.period) })
    }
}
