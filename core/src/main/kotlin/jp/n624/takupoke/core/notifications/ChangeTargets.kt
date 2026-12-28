package jp.n624.takupoke.core.notifications

import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.Change
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.ChangeScope
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.ChangeTarget
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.ChangeVisibility
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.Slot

internal class ChangeProjection(
    val previous: Set<Change>?,
    val held: Set<Change>,
    val visibility: ChangeVisibility?,
    private val replacements: Map<Change, List<Change>>,
) {
    /** Moves queued targets to the rows that replaced theirs, keeping the identity they were queued with. */
    fun migrate(targets: List<ChangeTarget>, confirmed: Set<Change>): List<ChangeTarget> {
        if (replacements.isEmpty()) return targets
        val bySlot = replacements.keys.groupBy { it.slot }
        return targets.map { target ->
            val expected = target.expectedFingerprints.toSet()
            val migrated = bySlot[target.slot].orEmpty().filter { it.fingerprint in expected }.mapNotNull { old ->
                replacements.getValue(old).singleOrNull { it in held || it in confirmed }?.let { old.fingerprint to it }
            }.toMap()
            val period = migrated.values.map { it.period }.distinct().singleOrNull()
            if (period == null || migrated.size != expected.size) return@map target
            target.copy(
                period = period,
                expectedFingerprints = migrated.values.map { it.fingerprint }.sorted(),
                priorDeliveryFingerprints = target.priorDeliveryFingerprints ?: target.expectedFingerprints,
                priorDeliveryPeriod = target.priorDeliveryPeriod ?: target.period,
                visibilityEvidence = target.visibilityEvidence?.let { evidence ->
                    evidence.copy(updatedRows = evidence.updatedRows.mapNotNull { migrated[it]?.fingerprint }.sorted())
                },
            )
        }
    }
}

internal val targetOrder: Comparator<ChangeTarget> = Comparator { left, right ->
    val first = left.deliveryTarget
    val second = right.deliveryTarget
    val order = left.key.compareTo(right.key)
    when {
        order != 0 -> order
        first.key != second.key -> first.key.compareTo(second.key)
        first.expectedFingerprints != second.expectedFingerprints ->
            compareLists(first.expectedFingerprints, second.expectedFingerprints)
        // Two withdrawals of one slot differ only in their delivery.
        else -> first.deliveryID.orEmpty().compareTo(second.deliveryID.orEmpty())
    }
}

private fun compareLists(left: List<String>, right: List<String>): Int {
    for ((first, second) in left.zip(right)) if (first != second) return first.compareTo(second)
    return left.size - right.size
}

/** Each class slot is kept for revalidation and routing, but a shared source row counts once. */
internal fun notificationCount(targets: List<ChangeTarget>): Int =
    targets.count { it.expansionIDs == null } + targets.flatMap { it.expansionIDs.orEmpty() }.distinct().size

internal fun coalescedTargets(targets: List<ChangeTarget>): List<ChangeTarget> {
    val unique = mutableMapOf<ChangeTarget, ChangeTarget>()
    for (target in targets) {
        val key = target.deliveryTarget
        val revisions = (unique[key]?.earlierNoticeRevisions.orEmpty() + target.earlierNoticeRevisions.orEmpty()).distinct().sorted()
        unique[key] = target.copy(earlierNoticeRevisions = revisions.ifEmpty { null })
    }
    return unique.values.sortedWith(targetOrder)
}

internal fun fingerprints(slots: Set<Slot>, changes: Set<Change>): Map<Slot, List<String>> =
    if (slots.isEmpty()) emptyMap()
    else changes.filter { it.slot in slots }.groupBy({ it.slot }, { it.fingerprint }).mapValues { it.value.sorted() }

internal fun visibleRows(scope: ChangeScope): Map<Slot, List<Change>> =
    (if (scope.international) scope.visibility.timetable else scope.visibility.ordinary).groupBy { it.slot }

internal fun groupIDs(rows: List<Change>, target: ChangeTarget): List<String>? =
    rows.map { it.expansionID ?: "slot/${target.key}" }.distinct().sorted().ifEmpty { null }

/** The target with only the updates the timetable shows, or null when it shows none of them. */
internal fun visibleTarget(target: ChangeTarget, rows: List<Change>, scope: ChangeScope): ChangeTarget? {
    if (!scope.showsChanges) return null
    val evidence = target.visibilityEvidence ?: return target.takeIf { rows.isNotEmpty() }
    val updated = evidence.updatedRows.toSet()
    groupIDs(rows.filter { it.fingerprint in updated }, target)?.let { return target.copy(expansionIDs = it) }
    val removed = if (scope.international) {
        evidence.removedVisibleRow && evidence.removedArtRevision == scope.visibility.artRevision
    } else {
        evidence.removedOrdinaryUnderRules == scope.visibility.mappingRevision
    }
    if (!removed) return null
    return target.copy(
        expansionIDs = if (scope.international) evidence.removedTimetableGroups else evidence.removedOrdinaryGroups)
}

/**
 * Baselines without occurrence numbers collapsed equal fingerprints inside each class slot. A shared row can
 * therefore match an old slot alongside another row. Reserve unchanged single rows, then recover first
 * occurrences whose full membership is accounted for.
 */
internal fun migratingLegacyChanges(old: Set<Change>, current: Set<Change>): Set<Change> {
    val matched = old.intersect(current).toMutableSet()
    val remaining = old - matched
    val available = remaining.mapTo(mutableSetOf()) { it.fingerprint }
    val candidates = current.filter { it.legacyFingerprint != null && it.repeatedSourceRow != true }
    val covered = mutableSetOf<String>()
    for (members in candidates.filter { it.expansionID != null }.groupBy { it.expansionID }.values) {
        val prior = members.mapNotNullTo(mutableSetOf()) { it.legacyFingerprint }
        if (available.containsAll(prior)) {
            matched += members
            covered += prior
        }
    }
    val byPrior = candidates.groupBy { it.legacyFingerprint }
    for (previous in remaining) {
        if (previous.fingerprint in covered) continue
        // Preserve withdrawals and the remaining old slot when membership changed.
        matched += byPrior[previous.fingerprint].orEmpty().filter { it.slot == previous.slot }
            .minWithOrNull(compareBy({ it.expansionID.orEmpty() }, { it.fingerprint })) ?: previous
    }
    return matched
}

internal fun migratingLegacyTargets(targets: List<ChangeTarget>, current: Set<Change>): List<ChangeTarget> {
    val rowsBySlot = current.groupBy { it.slot }
    return targets.map { old ->
        val rows = rowsBySlot[old.slot].orEmpty()
        val prior = rows.mapTo(mutableSetOf()) { it.legacyFingerprint ?: it.fingerprint }
        if (prior != old.expectedFingerprints.toSet() || rows.none { it.legacyFingerprint != null }) return@map old
        val previouslyAdded = (old.visibilityEvidence?.updatedRows ?: old.expectedFingerprints).toSet()
        val matching = rows.filter { (it.legacyFingerprint ?: it.fingerprint) in previouslyAdded }
        val groups = matching.mapNotNull { it.expansionID }.sorted()
        val individual = if (matching.size > groups.size) listOf("slot/${old.key}") else emptyList()
        old.copy(
            expectedFingerprints = rows.map { it.fingerprint }.sorted(),
            expansionIDs = if (groups.isEmpty()) null else groups + individual,
            priorDeliveryFingerprints = old.priorDeliveryFingerprints ?: old.expectedFingerprints,
            visibilityEvidence = old.visibilityEvidence?.copy(updatedRows = matching.map { it.fingerprint }.sorted()),
        )
    }
}
