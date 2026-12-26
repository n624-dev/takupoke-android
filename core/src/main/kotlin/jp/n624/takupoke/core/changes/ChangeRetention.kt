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
    uniqueOriginalRows: Map<String, Int> = emptyMap(),
): ChangeAnalysis {
    if (!isPartial || previous == null) return this
    val decisions = TakenBack(this, excludedRows, undoneTargetRows, uniqueOriginalRows)
    val undone = mutableSetOf<String>()
    if (previous.sourceDigest == sourceDigest) undone += previous.undonePersonalNoticeFingerprints.orEmpty()
    val unseen = UnseenPeriods(PendingChangeCoverage(pendingTargets))
    val pendingRows = pendingTargets.associateBy { it.sourceRow }
    fun possiblyPending(record: ScheduleChange): Boolean {
        val row = record.sourceRow ?: return true
        val pending = pendingRows[row] ?: return false
        // Older records cannot distinguish the same row number on different worksheets.
        val fingerprint = record.originalRowFingerprint ?: return true
        return pending.originalRowFingerprint == null || pending.originalRowFingerprint == fingerprint
    }
    val rejected = mutableSetOf<Change>()
    val current = records.map { Change.from(it) }.toSet()
    val currentFingerprints = current.mapTo(mutableSetOf()) { it.fingerprint }
    undone.removeAll(currentFingerprints)
    val settled = records.mapNotNull { record ->
        val row = record.sourceRow ?: return@mapNotNull null
        if (row in pendingRows) null else row to record.originalRowFingerprint
    }.toMap()

    val retained = (listOf(previous.asEdition()) + previous.retainedRecords).mapNotNull { edition ->
        val reinterpreted = edition.sourceDigest == sourceDigest && edition.parserVersion < version
        val sourceRows = decisions.sourceRows(edition, check)
        val kept = edition.records.mapNotNull { record ->
            check()
            if (!unseen.coverage.includes(record)) return@mapNotNull null
            val identity = Change.from(record)
            if (decisions.include(record, edition, sourceRows)) {
                if (identity.fingerprint !in currentFingerprints) undone += identity.fingerprint
                return@mapNotNull null
            }
            // A confirmed correction replaces the same physical row, even under another row's pending 「全」.
            if (edition.sourceDigest == sourceDigest && record.sourceRow != null && record.originalRowFingerprint != null &&
                settled[record.sourceRow] == record.originalRowFingerprint
            ) return@mapNotNull null
            if (reinterpreted && record.personallyEdited != true && possiblyPending(record)) {
                rejected += identity
                return@mapNotNull null
            }
            if (identity.fingerprint in undone || identity in current) null else unseen.take(record, identity)
        }
        if (kept.isEmpty()) null else edition.copy(records = kept)
    }
    if (retained.sumOf { it.records.size } > ChangeNormalizer.maximumRecords) throw ChangeParseError(ChangeParseError.Code.limit)
    // Retire obsolete notification baselines only after giving other editions a chance to supply the same lesson.
    for (identity in rejected) {
        if (identity !in current && !unseen.hasKept(identity)) undone += identity.fingerprint
    }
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
    private val uniqueOriginalRows: Map<String, Int>,
) {
    private val currentRows by lazy { analysis.records.associateBy { it.sourceRow } }

    /** One row can expand to several classes. Only distinct physical rows make a match ambiguous. */
    fun sourceRows(edition: RetainedChangeEdition, check: () -> Unit): Map<String, Set<Int?>> {
        if (edition.sourceDigest == analysis.sourceDigest || uniqueOriginalRows.isEmpty()) return emptyMap()
        val rows = mutableMapOf<String, MutableSet<Int?>>()
        for (record in edition.records) {
            check()
            val key = record.originalRowFingerprint
            if (key != null && key in uniqueOriginalRows) rows.getOrPut(key) { mutableSetOf() }.add(record.sourceRow)
            if (record.rawText in uniqueOriginalRows) rows.getOrPut(record.rawText) { mutableSetOf() }.add(record.sourceRow)
        }
        return rows
    }

    fun include(record: ScheduleChange, edition: RetainedChangeEdition, sourceRows: Map<String, Set<Int?>>): Boolean {
        val sameFile = edition.sourceDigest == analysis.sourceDigest
        val row = if (sameFile) {
            record.sourceRow ?: return false
        } else {
            val key = record.originalRowFingerprint ?: record.rawText
            if (sourceRows[key]?.singleOrNull() == null) return false
            if (record.originalRowFingerprint == null && record.hasOriginalSeparator()) return false
            uniqueOriginalRows[key] ?: return false
        }
        val sameSelection = analysis.sourceSelectionIdentity != null &&
            (edition.sourceSelectionIdentity ?: edition.personalSourceIdentity) == analysis.sourceSelectionIdentity
        if (row in excludedRows && (sameFile || sameSelection)) return true
        if (record.personallyEdited != true) return false
        val personal = analysis.personalSourceIdentity != null && edition.personalSourceIdentity == analysis.personalSourceIdentity
        if (row in undoneTargetRows && (sameFile || personal)) return true
        // A reset saved by an older reader no longer has an active edit to compare on reanalysis.
        if (!personal || edition.parserVersion >= 18 || edition.defaultYear != analysis.defaultYear) return false
        val current = currentRows[row] ?: return false
        val matches = if (record.originalRowFingerprint == null) current.rawText == record.rawText
        else current.originalRowFingerprint == record.originalRowFingerprint
        return matches && (current.changeDate != record.changeDate || current.period != record.period)
    }

    /** A separator inside an original cell hides where the cell ends. One that was only typed as a correction does not. */
    private fun ScheduleChange.hasOriginalSeparator(): Boolean {
        val original by lazy { ChangeNormalizer.text(rawText) }
        return listOf(beforeSubject, afterSubject, teacher, room, note, period, changeKind.orEmpty())
            .any { " | " in it && it in original }
    }
}

/** An older edition only fills periods that no newer edition has filled. */
private class UnseenPeriods(val coverage: PendingChangeCoverage) {
    // The identity keeps repeated rows apart and follows a row across file versions.
    private val periods = mutableMapOf<Change, MutableSet<Int>>()
    private val unreadable = mutableSetOf<Change>()

    fun hasKept(identity: Change): Boolean = !periods[identity].isNullOrEmpty() || identity in unreadable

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
