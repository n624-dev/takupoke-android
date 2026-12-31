package jp.n624.takupoke.core.notifications

import java.text.Normalizer
import java.time.LocalDate
import java.util.UUID
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeManualNoticeEvidence
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.changes.PendingChangeCoverage
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.changes.matches
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.mapping.SchoolNames
import jp.n624.takupoke.core.mapping.isInternationalStudentChangeField
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleRecord
import jp.n624.takupoke.core.special.SpecialScheduleSource
import jp.n624.takupoke.core.timetable.LessonVisibility
import jp.n624.takupoke.core.timetable.TimetableSchedule
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/**
 * The comparison baseline of the update notifications. Fingerprints contain no subject, teacher, room,
 * file name or original text. Keeping all classes prevents a class selection from becoming a false data
 * update; filtering is performed only when comparing snapshots.
 */
@Serializable
data class ScheduleNotificationSnapshot(
    val changeParserVersion: Int? = null,
    val changeDocument: String? = null,
    val changes: Set<Change>? = null,
    val changeVisibility: ChangeVisibility? = null,
    /** Queued comparisons for an unresolved slot, kept without delivering them. */
    val heldChangeTargets: List<ChangeTarget>? = null,
    @Required val specialDigests: Map<String, String> = emptyMap(),
    @Required val pending: Map<String, Pending> = emptyMap(),
    /** The digest of the last file seen for each kind, whether it could be read or not. */
    val seenFiles: Map<String, String>? = null,
    /** The rows without decided classes that were in the last changes file read. */
    val seenUnresolvedRows: List<String>? = null,
    /** The rows of the notice that waits in [pending]; without that notice they were announced. */
    val unsentUnresolvedRows: List<String>? = null,
    val formatVersion: Int? = CURRENT_FORMAT,
) {
    internal data class Slot(val date: String, val className: String, val period: String) {
        fun isRelevant(today: LocalDate, classes: Set<String>): Boolean {
            if (className !in classes) return false
            val day = SchoolDate(iso8601 = date) ?: return false
            return day >= today
        }

        fun target(fingerprints: List<String>) = ChangeTarget(date, className, period, fingerprints)
    }

    /** One changed row of one class. */
    @Serializable
    data class Change(
        val date: String,
        val className: String,
        val period: String,
        val fingerprint: String,
        val expansionID: String? = null,
        val legacyFingerprint: String? = null,
        val repeatedSourceRow: Boolean? = null,
        val periodIndependentFingerprint: String? = null,
        val projectedPeriod: Boolean? = null,
    ) {
        // The other values are presentation metadata, absent from older baselines.
        override fun equals(other: Any?): Boolean =
            other is Change && slot == other.slot && fingerprint == other.fingerprint

        override fun hashCode(): Int = 31 * slot.hashCode() + fingerprint.hashCode()

        internal val slot: Slot get() = Slot(date, className, period)

        internal fun projecting(period: String) = copy(period = period, projectedPeriod = true)

        /** Makes the restored periods one update in the current slot. */
        internal fun comparingInWiderPeriod(period: String) = projecting(period)
            .copy(fingerprint = ScheduleUpdateNotice.digest(fingerprint + "/period/" + this.period))

        companion object {
            fun from(row: ScheduleChange): Change {
                val period = ScheduleChange.notificationPeriod(row.period)
                val fields = mutableListOf(
                    row.changeDate, row.displayClassName, period,
                    row.beforeSubject, row.afterSubject, row.teacher, row.room, row.note,
                )
                val note = Normalizer.normalize(row.note, Normalizer.Form.NFKC).trim()
                val kindFromNote = if (note == "休講" || note == "補講") note else "変更"
                if (row.cardKindLabel != kindFromNote) fields += row.cardKindLabel
                val occurrence = row.notificationOccurrence
                val legacyFingerprint = if (row.hasMultipleTargets || occurrence != null) digest(fields) else null
                if (occurrence != null) fields += "occurrence/$occurrence"
                val content = fields.toMutableList().apply { removeAt(2) }
                var expansionID: String? = null
                if (row.hasMultipleTargets) {
                    val sources = row.sourceClasses.sorted()
                    val group = digest(fields.toMutableList().apply { removeAt(1) } + sources)
                    expansionID = group
                    fields += group
                    content += sources
                }
                return Change(
                    row.changeDate, row.displayClassName, period, digest(fields), expansionID, legacyFingerprint,
                    repeatedSourceRow = if (occurrence == null) null else true,
                    periodIndependentFingerprint = digest(content),
                )
            }

            private fun digest(values: List<String>): String = ScheduleUpdateNotice.digest(storageJson.encodeToString(values))
        }
    }

    /** A class slot to announce, with the rows it must still have when the notification is sent. */
    @Serializable
    data class ChangeTarget(
        val date: String,
        val className: String,
        val period: String,
        val expectedFingerprints: List<String>,
        val expansionIDs: List<String>? = null,
        val priorDeliveryFingerprints: List<String>? = null,
        val priorDeliveryPeriod: String? = null,
        val visibilityEvidence: VisibilityEvidence? = null,
        val earlierNoticeRevisions: List<String>? = null,
        /** Distinguishes separate updates with the same result, including withdrawals of the same slot. */
        val deliveryID: String? = null,
    ) {
        val key: String get() = listOf(date, className, period).joinToString("|")
        internal val slot: Slot get() = Slot(date, className, period)

        /** The identity a notification was first queued with, so a migrated target is not sent again. */
        internal val deliveryTarget: ChangeTarget
            get() = ChangeTarget(
                date, className, priorDeliveryPeriod ?: period, priorDeliveryFingerprints ?: expectedFingerprints,
                deliveryID = deliveryID,
            )

        internal fun removingUndonePersonalRows(undone: Set<String>): ChangeTarget? {
            val remaining = expectedFingerprints.filter { it !in undone }
            if (remaining == expectedFingerprints) return this
            if (remaining.isEmpty()) return null
            return copy(
                expectedFingerprints = remaining,
                visibilityEvidence = visibilityEvidence?.let { it.copy(updatedRows = it.updatedRows.filter { row -> row !in undone }) },
            )
        }

        internal fun revalidatedWithAdditionalRows(fingerprints: List<String>): ChangeTarget {
            if (expectedFingerprints.isEmpty() || expectedFingerprints == fingerprints ||
                !fingerprints.containsAll(expectedFingerprints)
            ) return this
            return copy(
                expectedFingerprints = fingerprints,
                priorDeliveryFingerprints = priorDeliveryFingerprints ?: expectedFingerprints,
            )
        }

        internal fun remembering(revision: String) =
            copy(earlierNoticeRevisions = (earlierNoticeRevisions.orEmpty() + revision).distinct().sorted())
    }

    @Serializable
    data class VisibilityEvidence(
        @Required val updatedRows: List<String> = emptyList(),
        @Required val removedVisibleRow: Boolean = false,
        val removedOrdinaryUnderRules: String? = null,
        val removedTimetableGroups: List<String>? = null,
        val removedOrdinaryGroups: List<String>? = null,
        val removedArtRevision: String? = null,
    )

    @Serializable
    data class Pending(
        val fingerprint: String,
        val count: Int,
        /** Null in count-only notices, which cannot prove that their target still exists. */
        val changeTargets: List<ChangeTarget>? = null,
    )

    /** Which rows the timetable shows, with and without the lessons for international students. */
    @Serializable
    data class ChangeVisibility(
        val timetable: Set<Change>,
        val ordinary: Set<Change>,
        val mappingRevision: String,
        val artRevision: String? = null,
    ) {
        constructor(rows: Map<Change, ScheduleChange>, mapping: SchoolNames?, visibility: LessonVisibility = LessonVisibility()) : this(
            timetable = rows.filterValues { it.detailPeriods != null && visibility.shows(it) }.keys.toSet(),
            ordinary = rows.filterValues { it.detailPeriods != null && visibility.shows(it) && isOrdinary(it, mapping) }.keys.toSet(),
            mappingRevision = revision(mapping, visibility),
            artRevision = visibility.artRevision,
        )

        internal fun retaining(rows: Set<Change>, previous: ChangeVisibility?): ChangeVisibility {
            if (rows.isEmpty() || previous == null) return this
            val sameRules = mappingRevision == previous.mappingRevision
            return copy(
                timetable = if (artRevision == previous.artRevision) timetable + previous.timetable.intersect(rows) else timetable,
                ordinary = if (sameRules) ordinary + previous.ordinary.intersect(rows) else ordinary,
            )
        }

        internal fun projecting(replacements: Map<Change, List<Change>>): ChangeVisibility {
            if (replacements.isEmpty()) return this
            return copy(
                timetable = timetable.flatMapTo(mutableSetOf()) { replacements[it] ?: listOf(it) },
                ordinary = ordinary.flatMapTo(mutableSetOf()) { replacements[it] ?: listOf(it) },
            )
        }

        companion object {
            fun revision(mapping: SchoolNames?, visibility: LessonVisibility = LessonVisibility()): String =
                listOfNotNull(mapping?.visibilityRevision ?: "no-mapping", visibility.artRevision).joinToString("|")

            private fun isOrdinary(row: ScheduleChange, mapping: SchoolNames?): Boolean =
                TimetableSchedule.shouldDisplay(row, isInternationalStudent = false, matchedByRule = { subject, name, year ->
                    mapping?.rules?.isInternationalStudentChangeField(subject, className = name, schoolYear = year) == true
                })
        }
    }

    /**
     * The rows of one accepted result in the form the comparison needs. Every row is hashed, so prepare a
     * result once, off the main thread, and keep it until the accepted result changes.
     */
    class PreparedChanges(val analysis: ChangeAnalysis) {
        val rows: Map<Change, ScheduleChange> = buildMap {
            for (record in analysis.records) putIfAbsent(Change.from(record), record)
        }
        val changes: Set<Change> = rows.keys
        val previousRows: Set<Change> =
            if (analysis.isPartial) analysis.retainedRecords.flatMap { it.records }.mapTo(mutableSetOf()) { Change.from(it) }
            else emptySet()

        fun matches(other: ChangeAnalysis): Boolean = TimetableSchedule.sameProjection(analysis, other)
    }

    data class ChangeScope(
        val visibility: ChangeVisibility,
        val international: Boolean,
        val showsChanges: Boolean = true,
        val previousRows: Set<Change> = emptySet(),
        val manualEvidence: ChangeManualNoticeEvidence? = null,
    )

    @Suppress("EnumEntryName")
    enum class Readiness { unavailable, absent, available }

    data class Availability(val changes: Readiness, val specials: Map<String, Readiness> = emptyMap()) {
        fun state(kind: String): Readiness = if (kind == CHANGES) changes else specials[kind] ?: Readiness.unavailable
    }

    fun undeliveredTargets(targets: List<ChangeTarget>, acceptedRevisions: Set<String>): List<ChangeTarget> =
        targets.filter { target -> target.earlierNoticeRevisions.orEmpty().none { it in acceptedRevisions } }

    fun acknowledgingHeldChanges(acceptedRevisions: Set<String>): ScheduleNotificationSnapshot =
        copy(heldChangeTargets = heldChangeTargets?.let { undeliveredTargets(it, acceptedRevisions) }?.ifEmpty { null })

    fun withoutPending(kind: String): ScheduleNotificationSnapshot = copy(pending = pending - kind)

    fun removingSpecialSchedule(kind: SpecialScheduleKind): ScheduleNotificationSnapshot =
        copy(
            pending = pending - kind.name - ScheduleUpdateNotice.Kind.of(kind).unreadableKey,
            specialDigests = specialDigests - kind.name, seenFiles = seenFiles?.minus(kind.name),
        )

    /** The files selected now and what could not be read in them. Files that are still being read are left out. */
    data class ReadState(
        val files: Map<ScheduleUpdateNotice.Kind, File> = emptyMap(),
        /** Null while the changes file is not read. */
        val unresolvedRows: List<UnresolvedRow>? = null,
        val absent: Set<ScheduleUpdateNotice.Kind> = emptySet(),
    ) {
        data class File(val digest: String, val readable: Boolean)
        data class UnresolvedRow(val fingerprint: String, val concernsUser: Boolean)
    }

    /**
     * Queues one notice for each updated file that could not be read completely. The first file of a kind and a file
     * that only a newer version of the app cannot read were not updated. [previous] is the snapshot before this
     * comparison.
     */
    fun notingUnreadableUpdates(
        current: ReadState, previous: ScheduleNotificationSnapshot, changesEnabled: Boolean, specialsEnabled: Boolean,
    ): ScheduleNotificationSnapshot = ScheduleUpdateNotice.Kind.entries.fold(this) { snapshot, kind ->
        val enabled = if (kind == ScheduleUpdateNotice.Kind.changes) changesEnabled else specialsEnabled
        snapshot.notingUnreadable(kind, current, previous, enabled)
    }

    private fun notingUnreadable(
        kind: ScheduleUpdateNotice.Kind, current: ReadState, previous: ScheduleNotificationSnapshot, enabled: Boolean,
    ): ScheduleNotificationSnapshot {
        val key = kind.unreadableKey
        val changes = kind == ScheduleUpdateNotice.Kind.changes
        var next = if (enabled) this else withoutPending(key)
        if (kind in current.absent) {
            next = next.withoutPending(key).copy(seenFiles = next.seenFiles?.minus(kind.rawValue))
            if (changes) next = next.copy(seenUnresolvedRows = null, unsentUnresolvedRows = null)
        }
        val file = current.files[kind] ?: return next
        // Records of earlier versions have only the last file that could be read.
        val known = previous.seenFiles?.get(kind.rawValue)
            ?: if (changes) previous.changeDocument?.substringAfterLast('/') else previous.specialDigests[kind.rawValue]
        val updated = known != null && known != file.digest
        val notice = Pending(file.digest, 1)
        if (file.readable) {
            val rows = current.unresolvedRows
            if (changes && rows != null) {
                // A row that stays undecided in later files is announced once; a notice that was not sent yet stays.
                val unsent = if (key in next.pending) next.unsentUnresolvedRows.orEmpty() else emptyList()
                val seen = next.seenUnresolvedRows.orEmpty()
                val waiting = rows.filter { row ->
                    row.concernsUser && (row.fingerprint in unsent || updated && row.fingerprint !in seen)
                }.map { it.fingerprint }
                val announces = enabled && waiting.isNotEmpty()
                next = next.copy(
                    pending = if (announces) next.pending + (key to notice) else next.pending - key,
                    unsentUnresolvedRows = waiting.takeIf { announces },
                    seenUnresolvedRows = rows.map { it.fingerprint },
                )
            } else {
                next = next.withoutPending(key)
                if (changes) next = next.copy(unsentUnresolvedRows = null)
            }
        } else if (updated) {
            next = if (enabled) next.copy(pending = next.pending + (key to notice)) else next.withoutPending(key)
        } else if (next.pending[key]?.fingerprint != file.digest) {
            next = next.withoutPending(key)
        }
        return next.copy(seenFiles = next.seenFiles.orEmpty() + (kind.rawValue to file.digest))
    }

    /** Compares the accepted data with this baseline; the result holds the new baseline and the notices to send. */
    fun reconciling(
        changes: Set<Change>?, specials: Map<String, String>, availability: Availability,
        today: LocalDate, classes: Set<String>, changesEnabled: Boolean, specialsEnabled: Boolean,
        changeDocument: String? = null, personalEdit: Boolean = false, scope: ChangeScope? = null,
        unresolved: PendingChangeCoverage? = null, undonePersonalRows: Set<String> = emptySet(),
    ): ScheduleNotificationSnapshot {
        var next = when (availability.changes) {
            Readiness.available -> if (changes == null) this else reconcilingChanges(
                changes, today, classes, changesEnabled, changeDocument, personalEdit, scope, unresolved, undonePersonalRows,
            )
            Readiness.absent -> copy(
                changeParserVersion = null, changes = null, changeDocument = null, changeVisibility = null,
                heldChangeTargets = null, pending = pending - CHANGES,
            )
            Readiness.unavailable -> this
        }
        for (kind in SpecialScheduleKind.entries) {
            val key = kind.name
            when (availability.state(key)) {
                Readiness.available -> {
                    val digest = specials[key] ?: continue
                    if (specialsEnabled && next.specialChanged(key, digest)) {
                        next = next.copy(pending = next.pending + (key to Pending(digest, 1)))
                    } else if (next.pending[key]?.fingerprint != digest) {
                        next = next.withoutPending(key)
                    }
                    next = next.copy(specialDigests = next.specialDigests + (key to digest))
                }
                Readiness.absent -> next = next.removingSpecialSchedule(kind)
                Readiness.unavailable -> Unit
            }
        }
        if (!changesEnabled) next = next.withoutPending(CHANGES).copy(heldChangeTargets = null)
        if (!specialsEnabled) next = SpecialScheduleKind.entries.fold(next) { value, kind -> value.withoutPending(kind.name) }
        return next
    }

    private fun reconcilingChanges(
        nextChanges: Set<Change>, today: LocalDate, classes: Set<String>, enabled: Boolean, document: String?,
        personalEdit: Boolean, scope: ChangeScope?, unresolved: PendingChangeCoverage?, undone: Set<String>,
    ): ScheduleNotificationSnapshot {
        // On the first personal save a baseline without a document adopts it without announcing the edit.
        val rebasePersonalEdit = personalEdit && document != null && (changeDocument == null || changeDocument == document)
        val upgrade = changeParserVersion != ChangeAnalysis.parserVersion
        val reparse = upgrade && document != null && changeDocument == document
        fun isUnresolved(slot: Slot) = unresolved?.includes(slot.date, slot.className, slot.period) == true

        val projection = projectedChanges(nextChanges, unresolved, undone, scope?.previousRows.orEmpty())
        var next = copy(changes = projection.previous, changeVisibility = projection.visibility)
        val comparison = nextChanges + projection.held
        val pendingNotice = pending[CHANGES]
        var active = projection.migrate(
            pendingNotice?.changeTargets.orEmpty().mapNotNull { it.removingUndonePersonalRows(undone) }, nextChanges)
        val waiting = projection.migrate(
            heldChangeTargets.orEmpty().mapNotNull { it.removingUndonePersonalRows(undone) }, nextChanges)
        val fingerprints = fingerprints((active + waiting).mapTo(mutableSetOf()) { it.slot }, nextChanges)
        val hasHeldDelivery = waiting.isNotEmpty() || active.any { isUnresolved(it.slot) || it.earlierNoticeRevisions != null }
        if (hasHeldDelivery && pendingNotice != null) active = active.map { it.remembering(pendingNotice.fingerprint) }
        val previousTargets = (active + waiting).map { target ->
            if (hasHeldDelivery) target.revalidatedWithAdditionalRows(fingerprints[target.slot].orEmpty()) else target
        }
        val deferred = previousTargets.filterTo(mutableSetOf()) { target ->
            isUnresolved(target.slot) && (target.expectedFingerprints.isEmpty() ||
                target.expectedFingerprints != fingerprints[target.slot].orEmpty())
        }
        var retained = previousTargets.filter { it !in deferred }
        if (upgrade && retained.isNotEmpty()) retained = migratingLegacyTargets(retained, nextChanges)
        if (upgrade && !reparse) next = next.copy(changes = next.changes?.let { migratingLegacyChanges(it, comparison) })

        // Compare against every last-known row in unresolved coverage.
        // For delivery use only the fingerprints confirmed by this edition.
        var targets = validTargets(retained, nextChanges, today, classes, scope)
        if (!rebasePersonalEdit && !reparse) {
            next = next.withoutPending(CHANGES)
            val updates = next.withoutPersonalDifferences(comparison, scope?.manualEvidence)
                .pendingChangeTargets(comparison, today, classes, scope)
            val updatedSlots = updates.mapTo(mutableSetOf()) { it.slot }
            val confirmed = fingerprints(updatedSlots, nextChanges)
            val deliveryID = if (enabled && updates.isNotEmpty()) UUID.randomUUID().toString() else null
            targets = targets.filterNot { it.earlierNoticeRevisions == null && it.slot in updatedSlots } +
                updates.map { it.copy(expectedFingerprints = confirmed[it.slot].orEmpty(), deliveryID = deliveryID) }
        }
        targets = coalescedTargets(targets)
        var outgoing: Pending? = null
        if (enabled && targets.isNotEmpty()) {
            val notice = notice(targets)
            outgoing = if (hasHeldDelivery) notice.copy(changeTargets = targets.map { it.remembering(notice.fingerprint) }) else notice
        }
        return next.copy(
            changeParserVersion = ChangeAnalysis.parserVersion,
            changeDocument = document,
            changes = comparison,
            changeVisibility = scope?.visibility?.retaining(projection.held, projection.visibility),
            heldChangeTargets = if (enabled && deferred.isNotEmpty()) previousTargets.filter { it in deferred } else null,
            pending = if (outgoing == null) next.pending - CHANGES else next.pending + (CHANGES to outgoing),
        )
    }

    /** The person's own corrections become part of the baseline, so only the school's differences remain. */
    private fun withoutPersonalDifferences(
        comparison: Set<Change>, evidence: ChangeManualNoticeEvidence?,
    ): ScheduleNotificationSnapshot {
        val previous = changes
        if (evidence == null || previous == null) return this
        val personalResults = evidence.personalResults.toSet()
        val protectedResults = evidence.protectedPreviousResults.toSet()
        val localAdditions = (comparison - previous).filter { it.fingerprint in personalResults }
        val localRemovals = (previous - comparison).filterTo(mutableSetOf()) { it.fingerprint in protectedResults }
        return copy(changes = (previous - localRemovals) + localAdditions)
    }

    /** The selected classes' slots, from today on, whose rows differ. */
    fun changeTargets(comparedWith: Set<Change>, today: LocalDate, classes: Set<String>): List<ChangeTarget> {
        val before = changes ?: return emptyList()
        val added = (comparedWith - before).groupBy { it.slot }
        val removed = (before - comparedWith).groupBy { it.slot }
        val slots = (added.keys + removed.keys).filterTo(mutableSetOf()) { it.isRelevant(today, classes) }
        if (slots.isEmpty()) return emptyList()
        val fingerprints = fingerprints(slots, comparedWith)
        return slots.map { slot ->
            val target = slot.target(fingerprints[slot].orEmpty())
            // A replacement in one slot is one update. For withdrawals use the
            // saved row identities, since the new workbook no longer contains them.
            val rows = added[slot] ?: removed[slot].orEmpty()
            val ids = rows.mapNotNull { it.expansionID }
            val individual = if (ids.size < rows.size) listOf("slot/${target.key}") else emptyList()
            if (ids.isEmpty()) target else target.copy(expansionIDs = ids.sorted() + individual)
        }.sortedBy { it.key }
    }

    /** The targets that still describe [next]; [scope] also removes what the timetable does not show. */
    fun validTargets(
        targets: List<ChangeTarget>, next: Set<Change>, today: LocalDate, classes: Set<String>, scope: ChangeScope? = null,
    ): List<ChangeTarget> {
        val eligible = targets.filter { it.slot.isRelevant(today, classes) }
        val fingerprints = fingerprints(eligible.mapTo(mutableSetOf()) { it.slot }, next)
        val matching = eligible.filter { it.expectedFingerprints == fingerprints[it.slot].orEmpty() }
        if (scope == null) return matching.sortedWith(targetOrder)
        val visible = visibleRows(scope)
        return matching.mapNotNull { visibleTarget(it, visible[it.slot].orEmpty(), scope) }.sortedWith(targetOrder)
    }

    fun pendingChangeTargets(
        next: Set<Change>, today: LocalDate, classes: Set<String>, scope: ChangeScope? = null,
    ): List<ChangeTarget> {
        val byKey = mutableMapOf<String, ChangeTarget>()
        validTargets(pending[CHANGES]?.changeTargets.orEmpty(), next, today, classes, scope).forEach { byKey[it.key] = it }
        val candidates = changeTargets(next, today, classes)
        val before = changes.orEmpty()
        if (scope == null) {
            candidates.forEach { byKey[it.key] = it }
        } else if (candidates.isNotEmpty()) {
            val added = fingerprints(candidates.mapTo(mutableSetOf()) { it.slot }, next - before)
            val removed = before - next
            val previous = changeVisibility
            val removedVisible = removed.filter { it in previous?.timetable.orEmpty() }.groupBy { it.slot }
            val removedOrdinary = removed.filter { it in previous?.ordinary.orEmpty() }.groupBy { it.slot }
            val visible = visibleRows(scope)
            for (candidate in candidates) {
                val timetableRows = removedVisible[candidate.slot].orEmpty()
                val ordinaryRows = removedOrdinary[candidate.slot].orEmpty()
                val target = candidate.copy(visibilityEvidence = VisibilityEvidence(
                    updatedRows = added[candidate.slot].orEmpty(),
                    removedVisibleRow = timetableRows.isNotEmpty(),
                    removedArtRevision = previous?.artRevision.takeIf { timetableRows.isNotEmpty() },
                    removedOrdinaryUnderRules = if (ordinaryRows.isEmpty()) null else previous?.mappingRevision,
                    removedTimetableGroups = groupIDs(timetableRows, candidate),
                    removedOrdinaryGroups = groupIDs(ordinaryRows, candidate),
                ))
                visibleTarget(target, visible[target.slot].orEmpty(), scope)?.let { byKey[target.key] = it }
            }
        }
        return byKey.values.sortedBy { it.key }
    }

    fun changeCount(comparedWith: Set<Change>, today: LocalDate, classes: Set<String>): Int =
        notificationCount(changeTargets(comparedWith, today, classes))

    fun specialChanged(kind: String, digest: String): Boolean = specialDigests[kind].let { it != null && it != digest }

    /** Splits saved rows whose periods are partly unresolved, and follows rows that were split before. */
    private fun projectedChanges(
        confirmed: Set<Change>, unresolved: PendingChangeCoverage?, undone: Set<String>, evidence: Set<Change>,
    ): ChangeProjection {
        val changes = changes ?: return ChangeProjection(null, emptySet(), changeVisibility, emptyMap())
        if (unresolved == null && undone.isEmpty() && changes.none { it.projectedPeriod == true }) {
            return ChangeProjection(changes, emptySet(), changeVisibility, emptyMap())
        }
        fun content(row: Change, fingerprint: String?) = Triple(row.date, row.className, fingerprint)
        val currentByContent = (confirmed - changes).groupBy { content(it, it.periodIndependentFingerprint) }
        val evidenceRows = evidence.associateBy { it }
        val previous = mutableSetOf<Change>()
        val held = mutableSetOf<Change>()
        val replacements = mutableMapOf<Change, List<Change>>()
        val claimed = mutableSetOf<Change>()
        for (old in changes.sortedWith(compareBy({ it.date }, { it.className }, { it.period }, { it.fingerprint }))) {
            if (old in confirmed) {
                previous += old
                continue
            }
            if (old.fingerprint in undone) {
                replacements[old] = emptyList()
                continue
            }
            val fingerprint = old.periodIndependentFingerprint ?: evidenceRows[old]?.periodIndependentFingerprint
            val priorPeriods = if (old.projectedPeriod == true) ScheduleChange.periods(old.period)?.toSet() else null
            if (fingerprint != null && priorPeriods != null) {
                val resolved = currentByContent[content(old, fingerprint)].orEmpty().filter { candidate ->
                    candidate !in claimed && ScheduleChange.periods(candidate.period)?.containsAll(priorPeriods) == true
                }.singleOrNull()
                if (resolved != null) {
                    claimed += resolved
                    val samePeriods = ScheduleChange.periods(resolved.period)?.toSet() == priorPeriods
                    val matched = if (samePeriods) resolved else old.comparingInWiderPeriod(resolved.period)
                    previous += matched
                    replacements[old] = listOf(matched)
                    continue
                }
            }
            if (unresolved?.includes(old.date, old.className, old.period) != true) {
                previous += old
                continue
            }
            val division = unresolved.partition(old.date, old.className, old.period)
            if (division != null) {
                // The old row may span both confirmed withdrawals and periods awaiting an answer.
                val (pendingPeriods, confirmedPeriods) = division
                val uncertain = old.projecting(pendingPeriods).copy(periodIndependentFingerprint = fingerprint)
                val resolved = old.projecting(confirmedPeriods)
                previous += listOf(uncertain, resolved)
                held += uncertain
                replacements[old] = listOf(uncertain, resolved)
            } else {
                previous += old
                held += old
            }
        }
        return ChangeProjection(previous, held, changeVisibility?.projecting(replacements), replacements)
    }

    companion object {
        const val CHANGES = "changes"
        internal const val CURRENT_FORMAT = 1

        /** The notice for these targets. Its fingerprint identifies the update across restarts. */
        fun notice(targets: List<ChangeTarget>): Pending {
            val identity = targets.map { it.deliveryTarget }.sortedWith(targetOrder)
            val fingerprint = ScheduleUpdateNotice.digest(storageJson.encodeToString(identity))
            return Pending(fingerprint, notificationCount(targets), targets)
        }

        fun acceptedChanges(state: MaterialLibraryState): List<ScheduleChange>? {
            val analysis = state.changeAnalysis ?: return null
            val source = state.record(MaterialKind.changes) ?: return null
            return if (analysis.matches(source, analysis.defaultYear)) analysis.records else null
        }

        fun acceptedSpecialDigests(
            records: Map<SpecialScheduleKind, SpecialScheduleRecord>, sources: Map<SpecialScheduleKind, SpecialScheduleSource>,
        ): Map<String, String> = records.filter { (kind, record) ->
            record.analysis.version == SpecialScheduleAnalysis.parserVersion &&
                record.digest == record.analysis.sourceDigest && record.digest == sources[kind]?.digest
        }.entries.associate { (kind, record) -> kind.name to record.digest }

        fun readState(
            materialsReady: Boolean, specialsReady: Boolean, state: MaterialLibraryState, schoolYear: Int?,
            sources: Map<SpecialScheduleKind, SpecialScheduleSource>, acceptedChanges: ChangeAnalysis?,
            acceptedSpecials: Map<String, String>, classes: Set<String>, today: LocalDate,
        ): ReadState {
            val files = mutableMapOf<ScheduleUpdateNotice.Kind, ReadState.File>()
            val absent = mutableSetOf<ScheduleUpdateNotice.Kind>()
            var unresolved: List<ReadState.UnresolvedRow>? = null
            if (materialsReady) {
                val kind = ScheduleUpdateNotice.Kind.changes
                val source = state.record(MaterialKind.changes)
                val failure = state.changeParseAttempt?.takeIf { source != null && it.matches(source.digest, schoolYear) }?.failure
                when {
                    source == null -> absent += kind
                    acceptedChanges != null -> {
                        files[kind] = ReadState.File(source.digest, readable = true)
                        unresolved = acceptedChanges.pendingTargets.map { row ->
                            ReadState.UnresolvedRow(
                                ScheduleUpdateNotice.digest(listOf(row.date, row.period, row.original).joinToString("\u0000")),
                                SchoolDate(iso8601 = row.date)?.let { it >= today } == true && classes.any(row.scope::includes),
                            )
                        }
                    }
                    failure != null && failure.code != ChangeParseError.Code.cancelled &&
                        failure.code != ChangeParseError.Code.storage -> files[kind] = ReadState.File(source.digest, readable = false)
                }
            }
            if (specialsReady) for (special in SpecialScheduleKind.entries) {
                val kind = ScheduleUpdateNotice.Kind.of(special)
                val source = sources[special]
                val failure = source?.failure?.takeIf { source.attemptParserVersion == SpecialScheduleAnalysis.parserVersion }
                when {
                    source == null -> absent += kind
                    special.name in acceptedSpecials -> files[kind] = ReadState.File(source.digest, readable = true)
                    failure != null && failure.code != PDFParseError.Code.cancelled &&
                        failure.code != PDFParseError.Code.storage -> files[kind] = ReadState.File(source.digest, readable = false)
                }
            }
            return ReadState(files, unresolved, absent)
        }

        fun availability(
            materialsReady: Boolean, specialsReady: Boolean, state: MaterialLibraryState,
            records: Map<SpecialScheduleKind, SpecialScheduleRecord>, sources: Map<SpecialScheduleKind, SpecialScheduleSource>,
        ): Availability {
            val changes = when {
                !materialsReady -> Readiness.unavailable
                state.record(MaterialKind.changes) == null -> Readiness.absent
                acceptedChanges(state) == null -> Readiness.unavailable
                else -> Readiness.available
            }
            val accepted = acceptedSpecialDigests(records, sources)
            return Availability(changes, SpecialScheduleKind.entries.associate { kind ->
                kind.name to when {
                    !specialsReady -> Readiness.unavailable
                    sources[kind] == null -> Readiness.absent
                    accepted[kind.name] == null -> Readiness.unavailable
                    else -> Readiness.available
                }
            })
        }
    }
}
