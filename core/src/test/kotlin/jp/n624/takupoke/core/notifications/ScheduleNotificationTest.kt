package jp.n624.takupoke.core.notifications

import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeEditTable
import jp.n624.takupoke.core.changes.ChangeManualNoticeEvidence
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.changes.ChangeParseAttempt
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.changes.ChangeUnresolvedTargets
import jp.n624.takupoke.core.changes.PendingChangeCoverage
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.changes.SchoolClassCatalog
import jp.n624.takupoke.core.changes.resolution
import jp.n624.takupoke.core.changes.retainLastKnown
import jp.n624.takupoke.core.common.MemoryDocumentStore
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.mapping.MappingRule
import jp.n624.takupoke.core.mapping.MappingRules
import jp.n624.takupoke.core.mapping.SchoolNames
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.materials.MaterialRecord
import jp.n624.takupoke.core.materials.MaterialSource
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.Availability
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.Change
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.ChangeScope
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.ChangeTarget
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.ChangeVisibility
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.Companion.notice
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.Pending
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.PreparedChanges
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.ReadState
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.Readiness
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.VisibilityEvidence
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleSource
import jp.n624.takupoke.core.timetable.ArtElective
import jp.n624.takupoke.core.timetable.LessonVisibility
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScheduleNotificationTest {
    private val header = listOf("学 年", "学科・クラス", "月日", "時限", "変更後")
    private val today = LocalDate.parse("2032-10-15")
    private val classes = setOf("3_XY")
    private val changesOnly = Availability(Readiness.available)

    private fun change(fingerprint: String, date: String = "2032-10-15", className: String = "3_XY", period: String = "1") =
        Change(date, className, period, fingerprint)

    private fun rowsByChange(rows: List<ScheduleChange>): Map<Change, ScheduleChange> {
        val result = rows.associateBy { Change.from(it) }
        assertEquals(rows.size, result.size)
        return result
    }

    private fun parsed(vararg rows: List<String>): Set<Change> =
        ChangeNormalizer.parse(listOf(header) + rows, defaultYear = 2026).mapTo(mutableSetOf()) { Change.from(it) }

    private fun ScheduleNotificationSnapshot.restored(): ScheduleNotificationSnapshot =
        storageJson.decodeFromString(storageJson.encodeToString(ScheduleNotificationSnapshot.serializer(), this))

    private fun ScheduleNotificationSnapshot.changeNotice() = pending["changes"]
    private fun ScheduleNotificationSnapshot.targets() = pending["changes"]?.changeTargets
    private fun ScheduleNotificationSnapshot.sent() = withoutPending("changes")

    @Test fun artChoiceFiltersTargetsWithoutChangingTheBaseline() {
        val own = setOf("1_1")
        fun row(period: String, subject: String) =
            ScheduleChange(today.toString(), "1_1", period, subject, subject, "", "架空室", "", "", "")
        val known = row("3", "架空科目")
        val rows = listOf(known, row("1", "芸術（音楽）"), row("2", "芸術（美術）"))
        val chosen = LessonVisibility(ArtElective.art, own)
        val all = LessonVisibility()
        for (international in listOf(false, true)) {
            fun ScheduleNotificationSnapshot.update(records: List<ScheduleChange>, visibility: LessonVisibility): ScheduleNotificationSnapshot {
                val changes = rowsByChange(records)
                return reconciling(
                    changes.keys, emptyMap(), changesOnly, today, own, changesEnabled = true, specialsEnabled = false,
                    scope = ChangeScope(ChangeVisibility(changes, null, visibility), international),
                ).restored()
            }
            val initial = ScheduleNotificationSnapshot()
            val both = initial.update(listOf(known), all).update(rows, all)
            assertEquals(listOf("1", "2"), both.targets()?.map { it.period })
            val narrowed = initial.update(listOf(known), chosen).update(rows, chosen)
            assertEquals(listOf("2"), narrowed.targets()?.map { it.period })
            assertEquals(listOf("2"), both.update(rows, chosen).targets()?.map { it.period })
            val baseline = initial.update(rows, all).update(rows, chosen)
            assertNull(baseline.changeNotice())
            assertNull(baseline.update(rows, all).changeNotice())
            val withoutMusic = rows.filterNot { it.period == "1" }
            assertNull(baseline.update(withoutMusic, chosen).changeNotice())
            val withdrawal = initial.update(rows, all).update(withoutMusic, all)
            assertEquals(listOf("1"), withdrawal.targets()?.map { it.period })
            assertNull(withdrawal.update(withoutMusic, chosen).changeNotice())
        }
    }

    /** Resolves the rows as a partial edition and compares them. */
    private fun ScheduleNotificationSnapshot.resolving(
        rows: List<List<String>>, day: LocalDate, classes: Set<String>, document: String? = null,
    ): ScheduleNotificationSnapshot {
        val result = ChangeNormalizer.resolve(listOf(header) + rows, defaultYear = 2026)
        val changes = rowsByChange(result.records)
        return reconciling(
            changes.keys, emptyMap(), changesOnly, day, classes, changesEnabled = true, specialsEnabled = false,
            changeDocument = document, scope = ChangeScope(ChangeVisibility(changes, null), international = false),
            unresolved = result.unresolved.takeIf { it.isNotEmpty() }?.let { PendingChangeCoverage(it) },
        )
    }

    @Test fun anotherWorksheetsRetainedRowStillAnnouncesAConfirmedWithdrawal() {
        val rows = listOf(header, listOf("3", "全", "2032/10/15", "1", "架空科目A"))
        val table = ChangeEditTable("A", header, rows, headerRow = 1)
        val defined = mapOf(2032 to SchoolClassCatalog.Edition(18, mapOf("3" to listOf("3_XY"))))
        val first = ChangeAnalysis(
            "same", "架空資料.xlsx", 2032, Instant.EPOCH, table.resolution(emptyMap(), 2032, editions = defined),
        ).copy(version = 18)
        fun pending(sheet: String) = ChangeAnalysis(
            "same", "架空資料.xlsx", 2032, Instant.EPOCH, table.copy(sheet = sheet).resolution(emptyMap(), 2032),
        )
        val second = pending("B")
        assertTrue(pending("A").retainLastKnown(first).hasOnlyUnresolvedTargets)
        val legacy = first.copy(records = first.records.map { it.copy(originalRowFingerprint = null) })
        assertTrue(second.retainLastKnown(legacy).hasOnlyUnresolvedTargets)
        val old = second.copy(version = 18).retainLastKnown(first)
        val saved = storageJson.encodeToString(ChangeAnalysis.serializer(), old)
        val current = second.retainLastKnown(storageJson.decodeFromString<ChangeAnalysis>(saved))
        assertEquals(first.records, current.retainedRecords.single().records)
        assertNull(current.undonePersonalNoticeFingerprints)

        val baseline = ScheduleNotificationSnapshot(
            changes = PreparedChanges(first).changes, changeDocument = "same", changeParserVersion = old.version,
        )
        val upgraded = baseline.reconciling(
            PreparedChanges(current).changes, emptyMap(), changesOnly, today, classes, changesEnabled = true, specialsEnabled = false,
            changeDocument = "same", unresolved = PendingChangeCoverage(current.pendingTargets),
            undonePersonalRows = current.undonePersonalNoticeFingerprints.orEmpty().toSet(),
        )
        assertNull(upgraded.changeNotice())
        val withdrawn = upgraded.restored().reconciling(
            emptySet(), emptyMap(), changesOnly, today, classes, changesEnabled = true, specialsEnabled = false, changeDocument = "new",
        )
        assertEquals(1, withdrawn.changeNotice()?.count)
    }

    @Test fun rejectingAnObsoleteAssignmentDoesNotAnnounceALaterWithdrawal() {
        fun analysis(target: String) = ChangeAnalysis(
            "same", "架空資料.xlsx", 2032, Instant.EPOCH,
            ChangeNormalizer.resolve(listOf(header, listOf("3", target, "2032/10/15", "1", "架空科目A")), 2032),
        )
        val old = analysis("XY").copy(version = 18)
        val current = analysis("全").retainLastKnown(old)
        val baseline = ScheduleNotificationSnapshot(
            changes = PreparedChanges(old).changes, changeDocument = "same", changeParserVersion = old.version,
        )
        val upgraded = baseline.reconciling(
            PreparedChanges(current).changes, emptyMap(), changesOnly, today, classes, changesEnabled = true, specialsEnabled = false,
            changeDocument = "same", unresolved = PendingChangeCoverage(current.pendingTargets),
            undonePersonalRows = current.undonePersonalNoticeFingerprints.orEmpty().toSet(),
        )
        assertNull(upgraded.changeNotice())
        assertTrue(upgraded.changes?.isEmpty() == true)
        val other = listOf("3", "ZZ", "2032/10/15", "1", "架空科目B")
        assertNull(upgraded.resolving(listOf(other), today, classes, "new").changeNotice())
    }

    @Test fun spanningWithdrawalIsIssuedOnlyForConfirmedPeriods() {
        val day = LocalDate.parse("2026-06-04")
        val spanning = listOf("6", "IT", "2026-06-04", "1,3", "架空科目A")
        val uncertain = listOf("6", "全", "2026-06-04", "1", "架空科目A")
        val confirmed = listOf("6", "IT", "2026-06-04", "1", "架空科目A")
        val unrelated = listOf("5", "IT", "2026-06-04", "2", "架空科目B")
        fun reconcile(previous: ScheduleNotificationSnapshot, vararg rows: List<String>) =
            previous.resolving(rows.toList() + listOf(unrelated), day, setOf("6_IT"))

        val partial = reconcile(reconcile(ScheduleNotificationSnapshot(), spanning), uncertain)
        val withdrawal = assertNotNull(partial.targets()?.firstOrNull())
        assertEquals("3", withdrawal.period)
        assertEquals(emptyList(), withdrawal.expectedFingerprints)
        assertEquals(1, partial.changeNotice()?.count)
        assertEquals(listOf("1"), partial.changes?.filter { it.className == "6_IT" }?.map { it.period })
        val restarted = partial.sent().restored()
        assertNull(reconcile(restarted, uncertain).changeNotice())
        assertNull(reconcile(restarted, confirmed).changeNotice())
        assertEquals(listOf("1"), reconcile(restarted).targets()?.map { it.period })
        assertEquals(listOf("1,3"), reconcile(restarted, spanning).targets()?.map { it.period })

        val priorEdit = listOf("6", "IT", "2026-06-04", "1,3", "架空科目C")
        val queued = reconcile(reconcile(ScheduleNotificationSnapshot(), priorEdit), spanning)
        val oldDelivery = assertNotNull(queued.changeNotice()).fingerprint
        val held = reconcile(queued, uncertain)
        assertEquals(listOf("1"), held.heldChangeTargets?.map { it.period })
        val resumed = reconcile(held.sent(), confirmed)
        assertNull(resumed.heldChangeTargets)
        assertEquals(listOf("1"), resumed.targets()?.map { it.period })
        assertEquals(oldDelivery, resumed.changeNotice()?.fingerprint)

        val matchingSeparateRow = reconcile(ScheduleNotificationSnapshot(), spanning, confirmed)
        val withSeparateRow = reconcile(matchingSeparateRow, uncertain, confirmed).sent()
        assertEquals(listOf("1"), reconcile(withSeparateRow, confirmed).targets()?.map { it.period })
    }

    @Test fun partialComparisonDefersUnconfirmedNoticeAndContinuesOtherUpdates() {
        val day = LocalDate.parse("2026-06-04")
        val first = listOf("6", "IT", "2026-06-04", "1", "架空科目A")
        val affected = listOf("6", "IT", "2026-06-04", "1", "架空科目B")
        val known = listOf("3", "IT", "2026-06-04", "2", "架空科目C")
        val pending = listOf("5〜6", "全", "2026-06-04", "1", "架空科目D")
        fun reconcile(previous: ScheduleNotificationSnapshot, document: String, vararg rows: List<String>) =
            previous.resolving(rows.toList(), day, setOf("3_IT", "6_IT", "5_IT"), document)

        val waiting = reconcile(reconcile(ScheduleNotificationSnapshot(), "fictional-1", first), "fictional-2", affected)
        val affectedFingerprint = assertNotNull(waiting.changeNotice()).fingerprint
        val partial = reconcile(waiting, "fictional-3", pending, known)
        assertEquals(listOf("3_IT", "5_IT"), partial.targets()?.map { it.className })
        assertEquals(listOf("6_IT"), partial.heldChangeTargets?.map { it.className })
        assertTrue(partial.changes.orEmpty().any { it.className == "6_IT" })
        val stillPartial = reconcile(partial.restored().sent(), "fictional-3", pending, known)
        assertNull(stillPartial.changeNotice())
        assertEquals(listOf("6_IT"), stillPartial.heldChangeTargets?.map { it.className })

        val fiveTargets = listOf("5", "全", "2026-06-04", "1", "架空科目D")
        val resolved = reconcile(stillPartial, "fictional-4", fiveTargets, affected, known)
        assertNull(resolved.heldChangeTargets)
        assertEquals(affectedFingerprint, resolved.changeNotice()?.fingerprint)
        assertNull(reconcile(resolved.sent(), "fictional-4", fiveTargets, affected, known).changeNotice())
        val withdrawal = reconcile(resolved.sent(), "fictional-5", fiveTargets, known).targets()?.first()
        assertEquals("6_IT", withdrawal?.className)
        assertEquals(emptyList(), withdrawal?.expectedFingerprints)

        val manualBase = reconcile(ScheduleNotificationSnapshot(), "fictional-original", pending, known)
        val manuallyResolved = manualBase.reconciling(
            parsed(fiveTargets, affected, known), emptyMap(), changesOnly, day, setOf("6_IT"),
            changesEnabled = true, specialsEnabled = false, changeDocument = "fictional-original", personalEdit = true,
        )
        assertNull(manuallyResolved.changeNotice())
        assertTrue(manuallyResolved.changes.orEmpty().any { it.className == "6_IT" })
    }

    @Test fun heldNoticeResumesEvenWithAnotherConfirmedChangeInTheSameSlot() {
        val day = LocalDate.parse("2026-06-04")
        fun row(subject: String, className: String = "IT") = listOf("6", className, "2026-06-04", "1", subject)
        val held = row("架空科目B")
        val new = row("架空科目C")
        fun reconcile(previous: ScheduleNotificationSnapshot, vararg rows: List<String>) =
            previous.resolving(rows.toList(), day, setOf("6_IT"))

        val waiting = reconcile(reconcile(ScheduleNotificationSnapshot(), row("架空科目A")), held)
        val expectedID = assertNotNull(waiting.changeNotice()).fingerprint
        val partial = reconcile(waiting, row("架空科目D", "全"), new)
        assertEquals(1, partial.heldChangeTargets?.size)
        assertEquals(1, partial.changeNotice()?.count)
        val separateID = assertNotNull(partial.changeNotice()).fingerprint

        // Either earlier notification may already have been shown without an acknowledgement in the app.
        val both = reconcile(partial, held, new)
        assertNull(both.heldChangeTargets)
        val outgoing = assertNotNull(both.targets())
        assertEquals(listOf(2, 2), outgoing.map { it.expectedFingerprints.size })
        assertEquals(expectedID, notice(both.undeliveredTargets(outgoing, setOf(separateID))).fingerprint)
        assertEquals(separateID, notice(both.undeliveredTargets(outgoing, setOf(expectedID))).fingerprint)
        assertTrue(both.undeliveredTargets(outgoing, setOf(expectedID, separateID)).isEmpty())
        assertEquals(both.changeNotice()?.fingerprint, reconcile(both.restored(), held, new).changeNotice()?.fingerprint)

        val accepted = partial.acknowledgingHeldChanges(setOf(expectedID))
        assertNull(accepted.heldChangeTargets)
        assertEquals(separateID, reconcile(accepted, held, new).changeNotice()?.fingerprint)

        val resolved = reconcile(partial.sent(), held, new)
        assertNull(resolved.heldChangeTargets)
        assertEquals(expectedID, resolved.changeNotice()?.fingerprint)
        assertEquals(2, resolved.targets()?.first()?.expectedFingerprints?.size)
    }

    @Test fun removingExamResetsOnlyItsComparisonAndFirstReselectionIsQuiet() {
        val snapshot = ScheduleNotificationSnapshot(
            specialDigests = mapOf("exam" to "exam-old", "examReturn" to "return-old"),
            pending = mapOf("exam" to Pending("exam-old", 1), "examReturn" to Pending("return-old", 1)),
        ).removingSpecialSchedule(SpecialScheduleKind.exam)
        val result = snapshot.reconciling(
            null, mapOf("exam" to "exam-new", "examReturn" to "return-old"),
            Availability(Readiness.unavailable, mapOf("exam" to Readiness.available, "examReturn" to Readiness.available)),
            today, emptySet(), changesEnabled = true, specialsEnabled = true,
        )
        assertNull(result.pending["exam"])
        assertEquals("exam-new", result.specialDigests["exam"])
        assertEquals(Pending("return-old", 1), result.pending["examReturn"])
        assertEquals("return-old", result.specialDigests["examReturn"])
    }

    @Test fun expandedRowsStayDistinctAndAParserUpgradeOnlyRebasesTheSameDocument() {
        val row = listOf("1", "1・IT", "2026/10/16", "1", "架空科目A")
        val unrelated = listOf("3", "ES", "2026/10/16", "2", "架空科目B")
        val day = LocalDate.parse("2026-10-16")
        fun reconcile(previous: ScheduleNotificationSnapshot, records: Set<Change>, document: String) = previous.reconciling(
            records, emptyMap(), changesOnly, day, setOf("1_1", "1_IT"),
            changesEnabled = true, specialsEnabled = false, changeDocument = document,
        )
        val records = parsed(row, row)
        val baseline = reconcile(ScheduleNotificationSnapshot(), emptySet(), "old")
        val updated = reconcile(baseline, records, "new")
        assertEquals(2, updated.changeNotice()?.count)
        assertEquals(listOf("1_1", "1_IT"), updated.targets()?.map { it.className })
        assertNull(reconcile(updated.sent(), parsed(unrelated, row, row), "rows-moved").changeNotice())
        assertEquals(2, reconcile(updated.sent(), emptySet(), "withdrawn").changeNotice()?.count)
        val legacy = baseline.copy(changeParserVersion = null)
        assertNull(reconcile(legacy, records, "old").changeNotice())
        assertEquals(2, reconcile(legacy, records, "changed").changeNotice()?.count)
    }

    @Test fun addingOrRemovingAnIdenticalExplicitRowAlongsideAllIsARealChange() {
        val all = listOf("2", "全", "2026/10/16", "1", "架空科目A")
        val one = listOf("2", "CN", "2026/10/16", "1", "架空科目A")
        val day = LocalDate.parse("2026-10-16")
        val first = parsed(all)
        val both = parsed(all, one)
        assertEquals(4, both.size)
        assertEquals(both, parsed(one, all))
        assertEquals(1, ScheduleNotificationSnapshot(changes = first).changeCount(both, day, setOf("2_CN")))
        assertEquals(1, ScheduleNotificationSnapshot(changes = both).changeCount(first, day, setOf("2_CN")))
    }

    @Test fun overlappingAffiliationsCountNewPhysicalRowOnceInEitherOrder() {
        val first = listOf("1", "1・CN", "2026/10/16", "1", "架空科目A")
        val second = listOf("1", "1・IT", "2026/10/16", "1", "架空科目A")
        val day = LocalDate.parse("2026-10-16")
        val baseline = ScheduleNotificationSnapshot(changes = parsed(first))
        assertEquals(1, baseline.changeCount(parsed(first, second), day, setOf("1_1", "1_IT")))
        assertEquals(1, baseline.changeCount(parsed(second, first), day, setOf("1_1", "1_IT")))
    }

    @Test fun sharedAndIndividualChangesInOneSlotRetainCountsAndLegacyPendingEvidence() {
        val a = listOf("2", "全", "2026/10/16", "1", "架空科目A")
        val b = listOf("2", "全", "2026/10/16", "1", "架空科目B")
        val c = listOf("2", "CN", "2026/10/16", "1", "架空科目C")
        val day = LocalDate.parse("2026-10-16")
        val selected = setOf("2_CN", "2_ES")
        val empty = ScheduleNotificationSnapshot(changes = emptySet())
        assertEquals(3, empty.changeCount(parsed(a, b, c), day, selected))
        val old = parsed(listOf("2", "CN・ES", "2026/10/16", "1", "架空科目A"))
        val targets = old.map { row ->
            val hash = assertNotNull(row.legacyFingerprint)
            ChangeTarget(row.date, row.className, row.period, listOf(hash), visibilityEvidence = VisibilityEvidence(listOf(hash)))
        }
        val snapshot = empty.copy(
            changeDocument = "same-file", pending = mapOf("changes" to notice(targets.sortedBy { it.key })))
        val adopted = snapshot.reconciling(
            old, emptyMap(), changesOnly, day, selected,
            changesEnabled = true, specialsEnabled = false, changeDocument = "same-file",
        )
        assertEquals(snapshot.changeNotice()?.fingerprint, adopted.changeNotice()?.fingerprint)
        assertEquals(1, adopted.changeNotice()?.count)
        val pending = assertNotNull(adopted.targets())
        assertEquals(old.map { it.fingerprint }.toSet(), pending.flatMap { it.expectedFingerprints }.toSet())
        for (target in pending) assertEquals(target.expectedFingerprints, target.visibilityEvidence?.updatedRows)
    }

    @Test fun sharedRowsInOneSlotCountOnlyVisibleAdditionsAndWithdrawals() {
        val rows = ChangeNormalizer.parse(listOf(
            header,
            listOf("2", "全", "2026/10/16", "1", "架空科目A"),
            listOf("2", "全", "2026/10/16", "1", "留架空科目B"),
        ), defaultYear = 2026)
        fun reconcile(old: ScheduleNotificationSnapshot, records: List<ScheduleChange>, international: Boolean): ScheduleNotificationSnapshot {
            val values = rowsByChange(records)
            return old.reconciling(
                values.keys, emptyMap(), changesOnly, LocalDate.parse("2026-10-16"), setOf("2_CN", "2_IT"),
                changesEnabled = true, specialsEnabled = false,
                scope = ChangeScope(ChangeVisibility(values, null), international),
            )
        }
        val empty = reconcile(ScheduleNotificationSnapshot(), emptyList(), international = true)
        val added = reconcile(empty, rows, international = true)
        assertEquals(2, added.changeNotice()?.count)
        assertEquals(1, reconcile(empty, rows, international = false).changeNotice()?.count)
        assertEquals(1, reconcile(added, rows, international = false).changeNotice()?.count)
        val removed = reconcile(added, emptyList(), international = true)
        assertEquals(2, removed.changeNotice()?.count)
        assertEquals(1, reconcile(removed, emptyList(), international = false).changeNotice()?.count)
    }

    @Test fun unrelatedWorkbookUpdateDuringUpgradeKeepsUnchangedLegacyMembershipsQuiet() {
        val prior = listOf("1", "1・IT", "2026/10/16", "1", "架空科目A")
        val unrelated = listOf("3", "ES", "2026/10/17", "1", "架空科目B")
        val overlapping = listOf("1", "1・CN", "2026/10/16", "1", "架空科目A")
        val single = listOf("1", "CN", "2026/10/16", "1", "架空科目A")
        fun oldRows(row: List<String>): Set<Change> = parsed(row).mapTo(mutableSetOf()) {
            Change(it.date, it.className, it.period, assertNotNull(it.legacyFingerprint))
        }
        fun count(before: Set<Change>, vararg rows: List<String>, classes: Set<String> = setOf("1_1", "1_IT")): Int? =
            ScheduleNotificationSnapshot(changeDocument = "before", changes = before).reconciling(
                parsed(*rows), emptyMap(), changesOnly, LocalDate.parse("2026-10-16"), classes,
                changesEnabled = true, specialsEnabled = false, changeDocument = "after",
            ).changeNotice()?.count

        assertNull(count(oldRows(prior), unrelated, prior))
        assertEquals(1, count(oldRows(prior), prior, prior, unrelated))
        assertNotNull(count(oldRows(prior), unrelated))
        for (before in listOf(oldRows(prior), oldRows(overlapping))) {
            assertEquals(1, count(before, prior, overlapping))
            assertEquals(1, count(before, overlapping, prior))
        }
        val cn = setOf("1_1", "1_CN")
        assertEquals(1, count(oldRows(prior) + parsed(single), prior, single, overlapping, classes = cn))
        assertNull(count(oldRows(prior) + oldRows(overlapping), prior, overlapping, unrelated, classes = cn))
    }

    private fun scheduleChange(subject: String, period: String = "1", note: String = "") = ScheduleChange(
        changeDate = "2032-10-15", className = "3_XY", period = period, beforeSubject = "", afterSubject = subject,
        teacher = "", room = "", note = note, rawText = "", canonicalText = "",
    )

    @Test fun changesAfterTheEighthPeriodAreCountedAndTargeted() {
        val row = scheduleChange("架空夜間科目", period = "9,10", note = "補講")
        val late = Change.from(row)
        assertEquals(1, ScheduleNotificationSnapshot(changes = emptySet()).changeCount(setOf(late), today, classes))
        fun reconcile(previous: ScheduleNotificationSnapshot, rows: Map<Change, ScheduleChange>) = previous.reconciling(
            rows.keys, emptyMap(), changesOnly, today, classes, changesEnabled = true, specialsEnabled = false,
            scope = ChangeScope(ChangeVisibility(rows, null), international = false),
        )
        val result = reconcile(reconcile(ScheduleNotificationSnapshot(), emptyMap()), mapOf(late to row))
        assertEquals(listOf("9,10"), result.targets()?.map { it.period })
    }

    @Test fun noticesUseVisibleChangedRowsAndRecheckBeforeSending() {
        val rule = MappingRule("留 架空略号B", "架空科目B", classes = listOf("3_XY"), internationalStudent = true)
        val mapping = SchoolNames(
            rules = MappingRules(listOf(rule), emptyList(), emptyList()),
        )
        fun scope(rows: List<ScheduleChange>, international: Boolean, mapping: SchoolNames?) =
            ChangeScope(ChangeVisibility(rowsByChange(rows), mapping), international)
        fun reconcile(
            previous: ScheduleNotificationSnapshot, rows: List<ScheduleChange>,
            international: Boolean = false, using: SchoolNames? = mapping,
        ) = previous.reconciling(
            rowsByChange(rows).keys, emptyMap(), changesOnly, today, classes, changesEnabled = true, specialsEnabled = false,
            scope = scope(rows, international, using),
        )
        val ordinary = scheduleChange("架空科目A")
        val hiddenRows = listOf(
            scheduleChange("留架空科目C"), scheduleChange("架空科目B", period = "2"), scheduleChange("架空科目D", period = "未確定"))
        val all = listOf(ordinary) + hiddenRows
        val baseline = reconcile(ScheduleNotificationSnapshot(), listOf(ordinary))
        val hidden = reconcile(baseline, all)
        assertNull(hidden.changeNotice())
        assertEquals(4, hidden.changes?.size)
        assertNull(reconcile(hidden, all, international = true).changeNotice())
        assertNull(reconcile(hidden, all, using = null).changeNotice())
        val visible = reconcile(baseline, all, international = true)
        val targets = assertNotNull(visible.targets())
        assertEquals(listOf("1", "2"), targets.map { it.period })
        assertTrue(visible.validTargets(targets, rowsByChange(all).keys, today, classes, scope(all, false, mapping)).isEmpty())
        assertNull(reconcile(visible, all).changeNotice())

        val removed = reconcile(hidden, hiddenRows)
        assertEquals(listOf("1"), removed.targets()?.map { it.period })
        assertEquals(removed, removed.restored())
        assertEquals(1, reconcile(hidden, listOf(scheduleChange("架空科目E")) + hiddenRows).changeNotice()?.count)
    }

    @Test fun changingOnlyDisplayNamesKeepsThePrintedBaselineSilent() {
        val row = scheduleChange("架空科目A")
        fun reconcile(previous: ScheduleNotificationSnapshot, printed: ScheduleChange, names: SchoolNames?) =
            rowsByChange(listOf(printed)).let { rows ->
                previous.reconciling(rows.keys, emptyMap(), changesOnly, today, classes,
                    changesEnabled = true, specialsEnabled = false, scope = ChangeScope(ChangeVisibility(rows, names), false))
            }
        val first = reconcile(ScheduleNotificationSnapshot(), row, null)
        val old = first.copy(changeVisibility = first.changeVisibility?.copy(mappingRevision = "old-archive"))
        val names = SchoolNames(MappingRules(listOf(MappingRule("架空科目A", "架空正式科目A")), emptyList(), emptyList()))
        val migrated = reconcile(old, row, names)
        assertEquals(old.changes, migrated.changes)
        assertNull(migrated.changeNotice())
        val renamed = SchoolNames(names.rules.copy(rooms = listOf(MappingRule("架A", "架空教室A"))))
        val same = reconcile(migrated, row, renamed)
        assertEquals(migrated.changeVisibility, same.changeVisibility)
        assertNull(same.changeNotice())
        assertNotNull(reconcile(same, scheduleChange("架空科目B"), renamed).changeNotice())
    }

    @Test fun hiddenChangesInTheTimetableDoNotNotify() {
        val rows = rowsByChange(listOf(scheduleChange("架空科目A")))
        val scope = ChangeScope(ChangeVisibility(rows, null), international = false, showsChanges = false)
        val result = ScheduleNotificationSnapshot(changes = emptySet()).reconciling(
            rows.keys, emptyMap(), changesOnly, today, classes, changesEnabled = true, specialsEnabled = false, scope = scope)
        assertNull(result.changeNotice())
        assertEquals(rows.keys, result.changes)
    }

    @Test fun personalResultsInANewFileDoNotNotifyButSchoolRowsDo() {
        val personal = scheduleChange("架空科目P")
        val school = scheduleChange("架空科目S", period = "2")
        val rows = rowsByChange(listOf(personal, school))
        val evidence = ChangeManualNoticeEvidence(listOf(Change.from(personal).fingerprint), emptyList(), emptyMap(), emptyList())
        val scope = ChangeScope(ChangeVisibility(rows, null), international = false, manualEvidence = evidence)
        val before = ScheduleNotificationSnapshot(changeDocument = "selection/first", changes = emptySet())
        val result = before.reconciling(
            rows.keys, emptyMap(), changesOnly, today, classes, changesEnabled = true, specialsEnabled = false,
            changeDocument = "selection/second", scope = scope,
        )
        assertEquals(listOf("2"), result.targets()?.map { it.period })
        assertEquals(rows.keys, result.changes)
    }

    @Test fun updateNoticeSelectsNearestCurrentDateOrMatchingRememberedDate() {
        val next = today.plusDays(2)
        val later = today.plusDays(4)
        val past = today.minusDays(1)
        val selected = setOf("2_IT", "1_ES")
        val digest = ScheduleUpdateNotice.digest("fictional-document")
        val update = assertNotNull(ScheduleUpdateNotice(
            "takupoke.changes", digest, documentRevision = digest,
            classRevision = ScheduleUpdateNotice.selectedClassesRevision(selected),
            days = listOf(later, past, next, next).map { it.toString() } + "invalid",
        ))
        assertEquals(listOf(past, next, later), update.days)
        assertEquals(ScheduleUpdateNotice.Edition.same, update.edition(digest))
        assertEquals(ScheduleUpdateNotice.Edition.replaced, update.edition(ScheduleUpdateNotice.digest("another")))
        assertEquals(ScheduleUpdateNotice.Edition.unavailable, update.edition(null))
        fun date(
            upcoming: Set<LocalDate>, edition: ScheduleUpdateNotice.Edition = ScheduleUpdateNotice.Edition.same,
            classes: Set<String> = selected, remembered: Boolean = true, international: Boolean = false,
            rules: String = "no-mapping",
        ) = update.date(today, upcoming, edition, classes, remembered, international, rules)
        assertEquals(next, date(setOf(today, later)))
        assertEquals(later, date(setOf(past, later), ScheduleUpdateNotice.Edition.replaced))
        assertNull(date(setOf(past), classes = setOf("3_IT")))
        assertNull(date(setOf(past), remembered = false))
        assertEquals(today, date(setOf(today, later), international = true))
        assertEquals(today, date(setOf(today, later), rules = "different-rules"))
        assertNull(ScheduleUpdateNotice("unrelated", digest))
        for (kind in listOf(ScheduleUpdateNotice.Kind.exam, ScheduleUpdateNotice.Kind.examReturn)) {
            val special = assertNotNull(ScheduleUpdateNotice("takupoke.${kind.rawValue}", digest))
            assertEquals(kind, special.kind)
            assertEquals(ScheduleUpdateNotice.Edition.same, special.edition(digest))
            assertEquals(next, special.date(today, setOf(later, next), ScheduleUpdateNotice.Edition.same, selected, false))
        }
    }

    private fun ScheduleNotificationSnapshot.comparing(
        changes: Set<Change>, document: String? = null, personalEdit: Boolean = false,
    ) = reconciling(
        changes, emptyMap(), changesOnly, today, classes, changesEnabled = true, specialsEnabled = false,
        changeDocument = document, personalEdit = personalEdit,
    )

    @Test fun personalEditRebasesSameDocumentAndLaterSchoolUpdateNotifies() {
        val baseline = ScheduleNotificationSnapshot(changeDocument = "selection/first", changes = setOf(change("original")))
        val personal = baseline.comparing(setOf(change("personal")), "selection/first", personalEdit = true)
        assertNull(personal.changeNotice())
        assertEquals(setOf(change("personal")), personal.changes)
        assertEquals(1, personal.comparing(setOf(change("school")), "selection/second").changeNotice()?.count)
    }

    @Test fun legacyBaselineAdoptsDocumentOnPersonalSaveAndPreservesSchoolNotices() {
        val prior = change("pending school change", period = "2")
        val target = ChangeTarget(prior.date, prior.className, prior.period, listOf(prior.fingerprint))
        val old = ScheduleNotificationSnapshot(
            changes = setOf(change("original"), prior), pending = mapOf("changes" to notice(listOf(target))))
        assertFalse("changeDocument" in storageJson.encodeToString(ScheduleNotificationSnapshot.serializer(), old))
        val legacy = old.restored()
        val personalRows = setOf(change("my edit"), prior)
        val adopted = legacy.comparing(personalRows, "selected/first", personalEdit = true)
        assertEquals(personalRows, adopted.changes)
        assertEquals("selected/first", adopted.changeDocument)
        assertEquals(listOf(target), adopted.targets())

        val schoolRows = setOf(change("school revision"), prior)
        val updated = legacy.comparing(schoolRows, "selected/second")
        assertEquals(listOf("1", "2"), updated.targets()?.map { it.period })
        // If the known source changed while a person edited it, keep the school's difference.
        val changedDocument = adopted.comparing(schoolRows, "selected/second", personalEdit = true)
        // Independent comparisons queue different deliveries for the new slot.
        assertEquals(
            updated.targets()?.map { it.copy(deliveryID = null) },
            changedDocument.targets()?.map { it.copy(deliveryID = null) },
        )
        assertEquals(target, changedDocument.targets()?.last())
    }

    @Test fun firstImportAndUnchangedContentDoNotNotify() {
        val rows = setOf(change("synthetic-fingerprint-A"))
        assertEquals(0, ScheduleNotificationSnapshot().changeCount(rows, today, classes))
        val saved = ScheduleNotificationSnapshot(changes = rows)
        assertEquals(0, saved.changeCount(rows, today, classes))
        assertFalse(saved.specialChanged("exam", "synthetic-digest-A"))
    }

    @Test fun updatesOnlyCountSelectedClassesTodayOrLaterAndCountReplacementsOnce() {
        val before = setOf(change("old"), change("past-old", date = "2032-10-14"), change("other-old", className = "4_XY"))
        val after = setOf(
            change("new"), change("past-new", date = "2032-10-14"), change("other-new", className = "4_XY"),
            change("future", date = "2032-10-16", period = "2,3"),
        )
        val saved = ScheduleNotificationSnapshot(changes = before)
        assertEquals(2, saved.changeCount(after, today, classes))
        assertEquals(0, saved.changeCount(after, today, emptySet()))
        // A removal is also an update to the selected class's schedule.
        assertEquals(1, saved.changeCount(emptySet(), today, classes))
    }

    @Test fun selectionChangeAndReorderingDoNotBecomeDataUpdates() {
        val a = change("a")
        val b = change("b", className = "4_XY")
        assertEquals(0, ScheduleNotificationSnapshot(changes = setOf(a, b)).changeCount(setOf(b, a), today, setOf("4_XY")))
    }

    @Test fun savedBaselineSurvivesRestartAndSeparatesExamAndReturn() {
        val saved = ScheduleNotificationSnapshot(
            changes = setOf(change("a")),
            specialDigests = mapOf("exam" to "synthetic-exam-A", "examReturn" to "synthetic-return-A"),
            pending = mapOf("examReturn" to Pending("synthetic-return-A", 1)),
        )
        val restored = saved.restored()
        assertEquals(saved, restored)
        assertFalse(restored.specialChanged("exam", "synthetic-exam-A"))
        assertTrue(restored.specialChanged("examReturn", "synthetic-return-B"))
        assertFalse(restored.specialChanged("unknown", "synthetic-digest-A"))
        assertEquals(0, restored.changeCount(setOf(change("a")), today, classes))
    }

    private val everything =
        Availability(Readiness.available, mapOf("exam" to Readiness.available, "examReturn" to Readiness.available))

    private fun ScheduleNotificationSnapshot.importing(fingerprint: String, exam: String, examReturn: String) = reconciling(
        setOf(change(fingerprint)), mapOf("exam" to exam, "examReturn" to examReturn), everything, today, classes,
        changesEnabled = true, specialsEnabled = true,
    )

    @Test fun malformedStoredBaselineRecoversWithoutInventingAnUpdate() {
        val documents = MemoryDocumentStore()
        val store = NotificationBaselineStore(documents)
        val malformed = "{\"specialDigests\":{\"exam\":\"fictional".toByteArray()
        documents.write(NotificationBaselineStore.KEY, malformed)
        val first = store.load()
        assertEquals(ScheduleNotificationSnapshot(), first)
        val retained = documents.keys(NotificationBaselineStore.MALFORMED).single()
        assertContentEquals(malformed, documents.read(retained))
        assertEquals(first, store.load())

        val original = first.importing("first-school-revision", "first-exam", "first-return")
        assertTrue(original.pending.isEmpty())
        store.save(original)
        val update = store.load().importing("next-school-revision", "next-exam", "next-return")
        assertEquals(setOf("changes", "exam", "examReturn"), update.pending.keys)
        assertEquals(1, update.changeNotice()?.count)
    }

    @Test fun storedBaselinePreservesUnrecognizedFormat() {
        val documents = MemoryDocumentStore()
        val store = NotificationBaselineStore(documents)
        assertEquals(ScheduleNotificationSnapshot(), store.load())
        assertNull(documents.read(NotificationBaselineStore.KEY))
        for (text in listOf("{\"futureVersion\": 2, \"history\": []}", "{\"formatVersion\":2,\"specialDigests\":{},\"pending\":{}}")) {
            val unknown = text.toByteArray()
            documents.write(NotificationBaselineStore.KEY, unknown)
            val error = assertFailsWith<NotificationBaselineStore.ReadError> { store.load() }
            assertEquals(NotificationBaselineStore.ReadError.Code.unsupportedFormat, error.code)
            assertFailsWith<NotificationBaselineStore.ReadError> { store.restoreKnownStructure(ScheduleNotificationSnapshot()) }
            assertContentEquals(unknown, documents.read(NotificationBaselineStore.KEY))
        }
        assertEquals(listOf(NotificationBaselineStore.KEY), documents.keys("notifications/"))
    }

    @Test fun knownInvalidNotificationBaselineCanBeRebuiltWithoutReplayingCurrentData() {
        val documents = MemoryDocumentStore()
        val store = NotificationBaselineStore(documents)
        val current = ScheduleNotificationSnapshot().importing("current", "fictional-exam", "fictional-return")
        assertTrue(current.pending.isEmpty())
        val legacy = "{\"specialDigests\":{},\"pending\":{}}".toByteArray()
        documents.write(NotificationBaselineStore.KEY, legacy)
        assertEquals(ScheduleNotificationSnapshot(), store.load())
        assertFailsWith<IllegalStateException> { store.restoreKnownStructure(current) }
        assertContentEquals(legacy, documents.read(NotificationBaselineStore.KEY))

        val damaged = listOf("{}", "{\"formatVersion\":1,\"pending\":[]}")
        for (text in damaged) {
            documents.write(NotificationBaselineStore.KEY, text.toByteArray())
            val error = assertFailsWith<NotificationBaselineStore.ReadError> { store.load() }
            assertEquals(NotificationBaselineStore.ReadError.Code.invalidStructure, error.code)
            assertContentEquals(text.toByteArray(), documents.read(NotificationBaselineStore.KEY))
            store.restoreKnownStructure(current)
            val restored = store.load()
            assertEquals(current, restored)
            val update = restored.importing("actual-update", "fictional-exam", "fictional-return")
            assertEquals(setOf("changes"), update.pending.keys)
        }
        val retained = documents.keys(NotificationBaselineStore.INVALID).map { documents.read(it)?.decodeToString() }
        assertEquals(damaged.toSet(), retained.toSet())
    }

    @Test fun failedChangeSendCannotSurviveClassSwitchTargetExpiryOrChangedContent() {
        val current = setOf(change("new"))
        val before = ScheduleNotificationSnapshot(changes = setOf(change("old")))
        val targets = before.changeTargets(current, today, classes)
        val baseline = before.copy(changes = current, pending = mapOf("changes" to Pending("failed", 1, targets)))
        assertEquals(1, baseline.pendingChangeTargets(current, today, classes).size)
        assertTrue(baseline.pendingChangeTargets(current, today, setOf("4_XY")).isEmpty())
        assertTrue(baseline.pendingChangeTargets(current, today.plusDays(1), classes).isEmpty())
        assertTrue(baseline.validTargets(targets, setOf(change("superseded")), today, classes).isEmpty())
        assertEquals(targets, baseline.restored().targets())
        val countOnly = baseline.copy(pending = mapOf("changes" to Pending("legacy", 1)))
        assertTrue(countOnly.pendingChangeTargets(current, today, classes).isEmpty())
    }

    @Test fun indexedChangesRetainAllContentsAndMergeOnlyEligiblePendingSlots() {
        val inside = change("unchanged-content")
        val removed = change("removed", period = "2")
        val pending = change("retry-content", period = "3")
        val past = change("past", date = "2032-10-14")
        val other = change("other", className = "4_XY")
        val next = setOf(
            change("changed-content"), inside, pending,
            change("new-past", date = past.date), change("new-other", className = other.className),
        )
        fun target(row: Change, vararg fingerprints: String) =
            ChangeTarget(row.date, row.className, row.period, fingerprints.toList())
        val changed = target(inside, "changed-content", "unchanged-content")
        val cancellation = target(removed)
        val stillPending = target(pending, "retry-content")
        val prior = listOf(target(past, "past"), stillPending, target(inside, "old-content", "unchanged-content"), target(other, "other"))
        val baseline = ScheduleNotificationSnapshot(
            changes = setOf(change("old-content"), inside, removed, pending, past, other),
            pending = mapOf("changes" to notice(prior)),
        )
        assertEquals(listOf(changed, cancellation), baseline.changeTargets(next, today, classes))
        assertEquals(listOf(stillPending), baseline.validTargets(prior, next, today, classes))
        assertEquals(listOf(changed, cancellation, stillPending), baseline.pendingChangeTargets(next, today, classes))
        assertEquals(emptyList(), baseline.pendingChangeTargets(next, today, emptySet()))
    }

    @Test fun failedRemovalNoticeRemainsRelevantOnlyWhileSlotIsAbsent() {
        val before = ScheduleNotificationSnapshot(changes = setOf(change("removed")))
        val targets = before.changeTargets(emptySet(), today, classes)
        val baseline = before.copy(changes = emptySet(), pending = mapOf("changes" to Pending("removed", 1, targets)))
        assertEquals(1, baseline.pendingChangeTargets(emptySet(), today, classes).size)
        assertTrue(baseline.validTargets(targets, setOf(change("restored")), today, classes).isEmpty())
    }

    @Test fun persistedPendingSurvivesPartialStartupAndOnlyConfirmedAbsenceClearsIt() {
        val loaded = ScheduleNotificationSnapshot(
            changes = setOf(change("old")), specialDigests = mapOf("exam" to "old-exam", "examReturn" to "old-return"))
        val current = setOf(change("new"))
        val specials = mapOf("exam" to "new-exam", "examReturn" to "new-return")
        fun reconcile(
            changes: Set<Change>?, specials: Map<String, String>, availability: Availability,
            classes: Set<String> = this.classes, enabled: Boolean = true, from: ScheduleNotificationSnapshot,
        ) = from.reconciling(changes, specials, availability, today, classes, enabled, enabled)

        val pending = reconcile(current, specials, everything, from = loaded)
        assertEquals(3, pending.pending.size)
        val reopened = pending.restored()
        val partialStates = listOf(
            changesOnly,
            Availability(Readiness.unavailable, mapOf("exam" to Readiness.available)),
            Availability(Readiness.unavailable, mapOf("examReturn" to Readiness.available)),
        )
        for (partial in partialStates) assertEquals(reopened, reconcile(current, specials, partial, from = reopened))
        val absent = Availability(Readiness.absent, mapOf("exam" to Readiness.absent))
        val removed = reconcile(null, emptyMap(), absent, from = reopened)
        assertNull(removed.changes)
        assertEquals(setOf("examReturn"), removed.pending.keys)
        val disabled = reconcile(null, emptyMap(), Availability(Readiness.unavailable), emptySet(), false, reopened)
        assertTrue(disabled.pending.isEmpty())
        assertNull(reconcile(current, emptyMap(), everything, setOf("4_XY"), from = reopened).changeNotice())
    }

    @Test fun hexadecimalMatchesTheFormattedDigest() {
        val bytes = ByteArray(256) { it.toByte() }
        assertEquals(bytes.joinToString("") { "%02x".format(it) }, bytes.hexadecimal)
        assertEquals("", ByteArray(0).hexadecimal)
    }

    @Test fun preparedChangesHoldTheAcceptedRowsAndMatchOnlyTheSameResult() {
        val records = ChangeNormalizer.parse(listOf(
            header, listOf("6", "IT", "2026-06-04", "1,3", "架空科目A"), listOf("5", "IT", "2026-06-04", "2", "架空科目B"),
        ), defaultYear = 2026)
        val at = Instant.ofEpochSecond(1_780_000_000)
        fun analysis(records: List<ScheduleChange>, at: Instant) = ChangeAnalysis(
            sourceDigest = "synthetic-A", sourceName = "synthetic.xlsx", defaultYear = 2026, parsedAt = at, records = records)
        val accepted = analysis(records, at)
        val prepared = PreparedChanges(accepted)
        assertEquals(records.map { Change.from(it) }.toSet(), prepared.changes)
        assertEquals(prepared.changes, prepared.rows.keys)
        assertTrue(prepared.previousRows.isEmpty())
        assertTrue(prepared.matches(accepted))
        assertFalse(prepared.matches(analysis(records.dropLast(1), at)))
        assertFalse(prepared.matches(analysis(records, at.plusSeconds(1))))
    }

    @Test fun invalidDateCannotNotify() {
        val saved = ScheduleNotificationSnapshot(changes = emptySet())
        assertEquals(0, saved.changeCount(setOf(change("a", date = "invalid")), today, classes))
    }

    @Test fun failedParseCannotReplaceNotificationBaselineWithPreviousAnalysis() {
        val analysis = ChangeAnalysis(
            sourceDigest = "synthetic-A", sourceName = "synthetic.xlsx", defaultYear = 2032,
            parsedAt = Instant.EPOCH, records = emptyList())
        val record = MaterialRecord(
            kind = MaterialKind.changes, source = MaterialSource(), originalName = "synthetic.xlsx",
            storedName = "synthetic.xlsx", byteCount = 10, digest = "synthetic-A", acquiredAt = Instant.EPOCH)
        fun accepted(record: MaterialRecord?, analysis: ChangeAnalysis) = ScheduleNotificationSnapshot.acceptedChanges(
            MaterialLibraryState(records = listOfNotNull(record), changeAnalysis = analysis))
        assertNull(accepted(null, analysis))
        assertNotNull(accepted(record, analysis))
        assertNull(accepted(record.copy(digest = "synthetic-B"), analysis))
        assertNull(accepted(record, analysis.copy(version = ChangeAnalysis.parserVersion - 1)))
    }

    @Test fun differentWithdrawalsInTheSameSlotHaveStableDistinctIdentities() {
        fun withdrawing(content: String) =
            ScheduleNotificationSnapshot(changes = setOf(change(content))).comparing(emptySet(), "document-$content")
        val waiting = withdrawing("first")
        val first = assertNotNull(waiting.changeNotice())
        val second = assertNotNull(withdrawing("second").changeNotice())
        for (notice in listOf(first, second)) assertEquals(emptyList(), notice.changeTargets?.single()?.expectedFingerprints)
        assertTrue(first.fingerprint != second.fingerprint)
        // A retry after a restart stays the same notice.
        assertEquals(first, waiting.restored().comparing(emptySet(), "document-first").changeNotice())
        val both = first.changeTargets.orEmpty() + second.changeTargets.orEmpty()
        assertEquals(2, both.size)
        assertEquals(notice(both).fingerprint, notice(both.reversed()).fingerprint)
    }

    @Test fun identicalExpandedRowsKeepEveryClassAndPhysicalSourceRow() {
        val row = listOf("1", "1・IT", "2026/10/16", "1", "架空科目A")
        val records = ChangeNormalizer.parse(listOf(header, row, row), defaultYear = 2026)
        val targets = listOf("1_1", "1_IT")
        assertEquals(4, records.size)
        assertEquals(listOf(2, 3), ScheduleChange.distinctSourceRows(records).map { it.sourceRow })
        assertEquals(listOf(targets, targets), ScheduleChange.sourceRowGroups(records).map { group -> group.map { it.displayClassName } })
        assertTrue(records.all { it.sourceClasses == targets && it.detailPeriods == listOf(1) && it.afterSubject == "架空科目A" })
    }

    @Test fun anUpdatedFileThatCannotBeReadIsAnnouncedOnce() {
        for (kind in ScheduleUpdateNotice.Kind.entries) {
            fun file(digest: String, readable: Boolean) = ReadState(
                mapOf(kind to ReadState.File(digest, readable)),
                unresolvedRows = if (readable && kind == ScheduleUpdateNotice.Kind.changes) emptyList() else null,
            )
            fun ScheduleNotificationSnapshot.note(current: ReadState, changes: Boolean = true, specials: Boolean = true) =
                notingUnreadableUpdates(current, this, changes, specials)
            fun ScheduleNotificationSnapshot.noted() = pending[kind.unreadableKey]?.fingerprint
            val empty = ScheduleNotificationSnapshot()
            assertTrue(empty.note(file("a", false)).pending.isEmpty(), "The first file is not an update")
            val read = empty.note(file("a", true))
            assertTrue(read.note(file("a", false)).pending.isEmpty(), "Only the app changed")
            assertEquals(read, read.note(ReadState()), "A file that is still being read decides nothing")
            val failed = read.note(file("b", false))
            assertEquals(mapOf(kind.unreadableKey to Pending("b", 1)), failed.pending)
            assertEquals(failed.pending, failed.note(file("b", false)).pending, "An unsent notice stays")
            val sent = failed.withoutPending(kind.unreadableKey).restored()
            assertTrue(sent.note(file("b", false)).pending.isEmpty())
            assertEquals("c", sent.note(file("c", false)).noted())
            assertTrue(failed.note(file("b", true)).pending.isEmpty())
            val changes = kind == ScheduleUpdateNotice.Kind.changes
            val off = read.note(file("b", false), changes = !changes, specials = changes)
            assertTrue(off.pending.isEmpty())
            assertTrue(off.note(file("b", false)).pending.isEmpty())
            val removed = sent.note(ReadState(absent = setOf(kind)))
            assertTrue(removed.note(file("d", false)).pending.isEmpty())
            // A record of an earlier version knows only the last file that was read.
            val earlier = if (changes) empty.copy(changeDocument = "fictional/a") else empty.copy(specialDigests = mapOf(kind.rawValue to "a"))
            assertTrue(earlier.note(file("a", false)).pending.isEmpty())
            assertEquals("b", earlier.note(file("b", false)).noted())
            assertEquals(kind, ScheduleUpdateNotice(kind.unreadableIdentifier, null)?.kind)
        }
    }

    @Test fun aRowWithoutDecidedClassesIsAnnouncedOnceWhileItStaysInLaterFiles() {
        val kind = ScheduleUpdateNotice.Kind.changes
        fun ScheduleNotificationSnapshot.note(digest: String, vararg rows: Pair<String, Boolean>, sent: Boolean = true): ScheduleNotificationSnapshot {
            val previous = if (sent) copy(pending = emptyMap()) else this
            val current = ReadState(
                mapOf(kind to ReadState.File(digest, readable = true)), rows.map { ReadState.UnresolvedRow(it.first, it.second) },
            )
            return previous.notingUnreadableUpdates(current, previous, changesEnabled = true, specialsEnabled = false)
        }
        fun ScheduleNotificationSnapshot.noted() = pending[kind.unreadableKey]?.fingerprint
        val first = ScheduleNotificationSnapshot().note("a", "row 1" to true)
        assertNull(first.noted())
        assertNull(first.note("b", "row 1" to true).noted())
        assertNull(first.note("b", "row 1" to true, "row 2" to false).noted())
        val second = first.note("b", "row 1" to true, "row 2" to true)
        assertEquals("b", second.noted())
        assertNull(second.note("c", "row 2" to true).noted())
        // A notice that could not be sent stays until its rows are decided.
        assertEquals("b", second.note("b", "row 1" to true, "row 2" to true, sent = false).noted())
        assertEquals("c", second.note("c", "row 2" to true, sent = false).noted())
        assertNull(second.note("c", "row 3" to false, sent = false).noted())
        assertNull(second.note("c", "row 1" to true, sent = false).noted(), "Row 1 was in the first file")
    }

    @Test fun readStateLeavesOutFilesThatAreStillBeingRead() {
        val kinds = ScheduleUpdateNotice.Kind.entries.toSet()
        var state = MaterialLibraryState()
        fun read(exam: SpecialScheduleSource? = null, accepted: ChangeAnalysis? = null, ready: Boolean = true) =
            ScheduleNotificationSnapshot.readState(
                ready, ready, state, 2032, listOfNotNull(exam).associateBy { it.kind }, accepted, emptyMap(), setOf("1_1"),
                LocalDate.parse("2032-05-24"),
            )
        assertEquals(ReadState(absent = kinds), read())
        assertEquals(ReadState(), read(ready = false))
        state = MaterialLibraryState(
            records = listOf(
                MaterialRecord(
                    MaterialKind.changes, MaterialSource(), "fictional.xlsx", "fictional.xlsx", 10, "fictional", acquiredAt = Instant.EPOCH,
                ),
            ),
        )
        val exam = SpecialScheduleSource(
            SpecialScheduleKind.exam, "fictional.pdf", "fictional.pdf", 10, "fictional-exam", Instant.EPOCH,
            attemptParserVersion = SpecialScheduleAnalysis.parserVersion,
        )
        assertEquals(ReadState(absent = setOf(ScheduleUpdateNotice.Kind.examReturn)), read(exam))
        for ((code, settled) in listOf(
            ChangeParseError.Code.headers to true, ChangeParseError.Code.cancelled to false, ChangeParseError.Code.storage to false,
        )) {
            state = state.copy(
                changeParseAttempt = ChangeParseAttempt(
                    Instant.EPOCH, "fictional", 2032, ChangeParseError(code), ChangeAnalysis.parserVersion,
                ),
            )
            val expected = if (settled) ReadState.File("fictional", readable = false) else null
            assertEquals(expected, read(exam).files[ScheduleUpdateNotice.Kind.changes])
        }
        val failed = exam.copy(failure = PDFParseError(PDFParseError.Code.unsupported))
        assertEquals(ReadState.File("fictional-exam", readable = false), read(failed).files[ScheduleUpdateNotice.Kind.exam])
        val older = failed.copy(attemptParserVersion = SpecialScheduleAnalysis.parserVersion - 1)
        assertNull(read(older).files[ScheduleUpdateNotice.Kind.exam])

        fun row(number: Int, date: String, grade: String) = ChangeUnresolvedTargets(
            number, date, "1", ChangeUnresolvedTargets.Scope(2032, listOf(grade), ChangeUnresolvedTargets.Scope.Reason.undefinedGrade),
            emptyList(), original = "架空行$number", readableOriginal = "架空行$number",
        )
        val analysis = ChangeAnalysis(
            sourceDigest = "fictional", sourceName = "fictional.xlsx", defaultYear = 2032, parsedAt = Instant.EPOCH, records = emptyList())
        assertEquals(ReadState.File("fictional", readable = true), read(accepted = analysis).files[ScheduleUpdateNotice.Kind.changes])
        assertEquals(emptyList(), read(accepted = analysis).unresolvedRows)
        val partial = analysis.copy(unresolvedTargets = listOf(row(2, "2032-05-24", "1"), row(3, "2032-05-23", "1"), row(4, "2032-05-24", "2")))
        assertEquals(listOf(true, false, false), read(accepted = partial).unresolvedRows?.map { it.concernsUser })
    }
}
