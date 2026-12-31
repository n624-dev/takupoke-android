package jp.n624.takupoke.core.notifications

import java.time.Instant
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeParseAttempt
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.common.MemoryDocumentStore
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.materials.MaterialRecord
import jp.n624.takupoke.core.materials.MaterialSource
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleRecord
import jp.n624.takupoke.core.special.SpecialScheduleSource
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield

private class FakeDelivery : NotificationDelivery {
    var permitted = true
    var requestFails = false
    var listFails = false
    val blocked = mutableSetOf<NotificationCategory>()
    val failing = mutableSetOf<String>()
    val shown = mutableMapOf<String, NotificationContent>()
    val sent = mutableListOf<NotificationContent>()

    override fun allowed() = permitted
    override fun allowed(category: NotificationCategory) = permitted && category !in blocked
    override suspend fun requestAuthorization(): Boolean {
        check(!requestFails) { "no request" }
        return permitted
    }
    override fun shownRevisions(identifier: String): Set<String> {
        check(!listFails) { "no list" }
        return setOfNotNull(shown[identifier]?.revision)
    }
    override fun send(content: NotificationContent) {
        check(content.identifier !in failing) { "refused" }
        shown[content.identifier] = content
        sent += content
    }
    override fun remove(identifiers: Collection<String>) = identifiers.forEach { shown.remove(it) }
}

class ScheduleNotificationsTest {
    private val now = Instant.parse("2032-10-15T01:00:00Z")
    private val period = SchoolDataPeriod.current(now)
    private val delivery = FakeDelivery()
    private val preferences = MemoryPreferences()
    private val documents = MemoryDocumentStore()

    private fun TestScope.model(): ScheduleNotifications {
        val dispatcher = assertNotNull(coroutineContext[ContinuationInterceptor])
        return ScheduleNotifications(
            delivery, preferences, NotificationBaselineStore(documents), backgroundScope, dispatcher, dispatcher) { now }
    }

    private fun enable(changes: Boolean = true, specials: Boolean = true) {
        preferences.boolean("notifyScheduleChanges").value = changes
        preferences.boolean("notifySpecialSchedules").value = specials
        preferences.string("timetableSelectedClasses").value = "3_XY"
    }

    private fun state(digest: String, vararg subjects: String): MaterialLibraryState {
        val rows = subjects.mapIndexed { index, subject ->
            ScheduleChange(
                changeDate = "2032-10-20", className = "3_XY", period = "${index + 1}", beforeSubject = "",
                afterSubject = subject, teacher = "", room = "", note = "", rawText = "", canonicalText = "")
        }
        val analysis = ChangeAnalysis(
            sourceDigest = digest, sourceName = "synthetic.xlsx", defaultYear = 2032, parsedAt = now, records = rows)
        val record = MaterialRecord(
            kind = MaterialKind.changes, source = MaterialSource(selectionID = "selection"), originalName = "synthetic.xlsx",
            storedName = "stored.xlsx", byteCount = 1, digest = digest, acquiredAt = now)
        return MaterialLibraryState(records = listOf(record), changeAnalysis = analysis)
    }

    private fun source(kind: SpecialScheduleKind, digest: String) = SpecialScheduleSource(
        kind = kind, originalName = "synthetic.pdf", storedName = "stored.pdf", byteCount = 1, digest = digest, acquiredAt = now)

    private fun record(kind: SpecialScheduleKind, digest: String) = SpecialScheduleRecord(
        kind = kind, originalName = "synthetic.pdf", storedName = "stored.pdf", byteCount = 1, digest = digest, acquiredAt = now,
        analysis = SpecialScheduleAnalysis(
            kind = kind, sourceDigest = digest, sourceName = "synthetic.pdf", parsedAt = now, schoolYear = 2032,
            coveredDates = emptyList(), coveredClasses = emptyList(), periodTimes = emptyMap(), lessons = emptyList()),
    )

    private suspend fun ScheduleNotifications.check(state: MaterialLibraryState, specialDigest: String? = null) {
        val kinds = if (specialDigest == null) emptyList() else SpecialScheduleKind.entries
        reconcile(state, kinds.associateWith { record(it, specialDigest!!) }, kinds.associateWith { source(it, specialDigest!!) }, period)
    }

    private val changes = ScheduleUpdateNotice.Kind.changes.identifier
    private val exam = ScheduleUpdateNotice.Kind.exam.identifier
    private val examReturn = ScheduleUpdateNotice.Kind.examReturn.identifier

    @Test fun firstImportIsQuietAndEachUpdateIsSentOnce() = runTest {
        enable()
        val model = model()
        model.check(state("a", "架空科目A"), "pdf-a")
        assertTrue(delivery.sent.isEmpty())
        model.check(state("b", "架空科目A", "架空科目B", "架空科目C"), "pdf-a")
        val content = delivery.sent.single()
        assertEquals(changes, content.identifier)
        assertEquals("2件の時間割変更を確認してください。", content.body)
        assertEquals(listOf("2032-10-20"), content.days)
        model.check(state("b", "架空科目A", "架空科目B", "架空科目C"), "pdf-a")
        // A new process reads the saved baseline.
        model().check(state("b", "架空科目A", "架空科目B", "架空科目C"), "pdf-a")
        assertEquals(1, delivery.sent.size)
        model.check(state("b", "架空科目A", "架空科目B", "架空科目C"), "pdf-b")
        assertEquals(listOf(changes, exam, examReturn), delivery.sent.map { it.identifier })
    }

    @Test fun anUpdateIsSentEvenIfTheShownNotificationsCannotBeListed() = runTest {
        enable()
        val model = model()
        model.check(state("a", "架空科目A"), "pdf-a")
        delivery.listFails = true
        model.check(state("b", "架空科目B"), "pdf-b")
        assertEquals(listOf(changes, exam, examReturn), delivery.sent.map { it.identifier })
        assertNull(model.state.value.status)
    }

    @Test fun anUpdatedChangesFileThatCannotBeReadIsAnnouncedOnceAndLeavesWithTheSetting() = runTest {
        enable()
        val model = model()
        model.check(state("a", "架空科目A"))
        val read = state("b", "架空科目B")
        val failed = state("a", "架空科目A").copy(
            records = read.records,
            changeParseAttempt = ChangeParseAttempt(
                now, "b", 2032, ChangeParseError(ChangeParseError.Code.headers), ChangeAnalysis.parserVersion,
            ),
        )
        model.check(failed)
        val content = delivery.sent.single()
        assertEquals(ScheduleUpdateNotice.Kind.changes.unreadableIdentifier, content.identifier)
        assertEquals("時間割変更が更新されました", content.title)
        assertEquals("読み取れない部分があります。元のファイルを確認してください。", content.body)
        model().check(failed)
        assertEquals(1, delivery.sent.size)
        model.setEnabled(changes = true, value = false)
        assertTrue(delivery.shown.isEmpty())
    }

    @Test fun oneFailingTypeIsRetriedWithoutRepeatingTheOthers() = runTest {
        enable()
        val model = model()
        model.check(state("a", "架空科目A"), "pdf-a")
        delivery.failing += exam
        model.check(state("b", "架空科目B"), "pdf-b")
        assertEquals(listOf(changes, examReturn), delivery.sent.map { it.identifier })
        assertEquals(ScheduleNotifications.Status.deliveryFailed, model.state.value.status)
        delivery.failing.clear()
        model.check(state("b", "架空科目B"), "pdf-b")
        assertEquals(listOf(changes, examReturn, exam), delivery.sent.map { it.identifier })
        assertNull(model.state.value.status)
    }

    @Test fun aNotificationShownBeforeTheAcknowledgementWasSavedIsNotRepeated() = runTest {
        enable()
        model().check(state("a", "架空科目A"))
        var writes = 0
        // Comparison, revalidated notice, then the acknowledgement.
        documents.beforeWrite = { writes += 1; check(writes < 3) { "storage" } }
        val interrupted = model()
        interrupted.check(state("b", "架空科目B"))
        assertEquals(1, delivery.sent.size)
        assertEquals(ScheduleNotifications.Status.saveFailed, interrupted.state.value.status)
        documents.beforeWrite = {}
        model().check(state("b", "架空科目B"))
        assertEquals(1, delivery.sent.size)
    }

    @Test fun classSwitchDuringOutgoingSaveDiscardsTheOldClassNotice() = runTest {
        enable()
        val model = model()
        model.check(state("a", "架空科目A"))
        var writes = 0
        documents.beforeWrite = {
            writes += 1
            if (writes == 2) preferences.string("timetableSelectedClasses").value = "4_XY"
        }
        model.check(state("b", "架空科目B"))
        assertTrue(writes >= 2)
        assertTrue(delivery.sent.isEmpty())
        assertTrue(NotificationBaselineStore(documents).load().pending.isEmpty())
    }

    @Test fun separateWithdrawalsOfTheSameSlotBothAlertEvenWithTheFirstStillShown() = runTest {
        enable()
        val model = model()
        model.check(state("a", "架空科目A"))
        model.check(state("b"))
        val first = delivery.sent.single()
        val visible = preferences.boolean("timetableIncludesChanges", true)
        visible.value = false
        model.check(state("c", "架空科目B"))
        visible.value = true
        model.check(state("c", "架空科目B"))
        assertEquals(first, delivery.shown[changes])
        model.check(state("d"))
        assertEquals(2, delivery.sent.size)
        val second = assertNotNull(delivery.shown[changes])
        assertNotEquals(first.revision, second.revision)
        assertEquals(ScheduleUpdateNotice.digest("selection/d"), second.information[ScheduleNotifications.DOCUMENT])
    }

    @Test fun updatesWhileOffBecomeTheBaseline() = runTest {
        enable(changes = false, specials = false)
        val model = model()
        model.check(state("a", "架空科目A"))
        model.check(state("b", "架空科目B"))
        model.setEnabled(changes = true, value = true)
        model.check(state("b", "架空科目B"))
        assertTrue(delivery.sent.isEmpty())
        model.check(state("c", "架空科目C"))
        assertEquals(1, delivery.sent.size)
    }

    @Test fun turningATypeOffRemovesItsNoticeAndKeepsTheOther() = runTest {
        enable()
        val model = model()
        model.check(state("a", "架空科目A"), "pdf-a")
        delivery.failing += changes
        model.check(state("b", "架空科目B"), "pdf-b")
        model.setEnabled(changes = true, value = false)
        assertEquals(setOf(exam, examReturn), delivery.shown.keys)
        delivery.failing.clear()
        model.setEnabled(changes = true, value = true)
        model.check(state("b", "架空科目B"), "pdf-b")
        assertFalse(changes in delivery.shown)
    }

    @Test fun denialLeavesTheTypeOffAndABlockedTypeIsNamed() = runTest {
        enable(changes = false, specials = false)
        val model = model()
        delivery.permitted = false
        model.setEnabled(changes = true, value = true)
        assertFalse(model.changesEnabled.value)
        assertEquals(ScheduleNotifications.PermissionProblem.Denied, model.state.value.permissionProblem)
        delivery.permitted = true
        delivery.blocked += NotificationCategory.specials
        model.enableFromSetup()
        assertTrue(model.changesEnabled.value && model.specialsEnabled.value)
        val problem = assertIs<ScheduleNotifications.PermissionProblem.CategoryOff>(model.state.value.permissionProblem)
        assertEquals(listOf(NotificationCategory.specials), problem.categories)
        // A finished setup does not turn a type on again.
        model.setEnabled(changes = true, value = false)
        model.enableFromSetup()
        assertFalse(model.changesEnabled.value)
    }

    @Test fun aFailedPermissionRequestIsReportedAndCanBeRepeated() = runTest {
        enable(changes = false, specials = false)
        val model = model()
        delivery.requestFails = true
        model.setEnabled(changes = true, value = true)
        assertFalse(model.changesEnabled.value)
        assertFalse(model.state.value.requestingPermission)
        assertEquals(ScheduleNotifications.PermissionProblem.Unknown, model.state.value.permissionProblem)
        delivery.requestFails = false
        model.setEnabled(changes = true, value = true)
        assertTrue(model.changesEnabled.value)
        assertNull(model.state.value.permissionProblem)
    }

    @Test fun removedExamStartsAsAFirstImportAgain() = runTest {
        enable()
        val model = model()
        model.check(state("a", "架空科目A"), "pdf-a")
        model.removeSpecialSchedule(SpecialScheduleKind.exam)
        model.check(state("a", "架空科目A"), "pdf-b")
        assertEquals(listOf(examReturn), delivery.sent.map { it.identifier })
    }

    @Test fun retentionEndsARunningCheckAndRemovesNotices() = runTest {
        enable()
        val model = model()
        model.check(state("a", "架空科目A"))
        model.check(state("b", "架空科目B"))
        assertEquals(setOf(changes), delivery.shown.keys)
        val running = launch { model.check(state("c", "架空科目C")) }
        yield()
        model.resetForRetention()
        documents.removeAll("notifications/")
        running.join()
        assertTrue(delivery.shown.isEmpty())
        assertNull(documents.read(NotificationBaselineStore.KEY))
    }

    @Test fun anotherHalfYearIsNotCompared() = runTest {
        enable()
        model().reconcile(state("a", "架空科目A"), emptyMap(), emptyMap(), SchoolDataPeriod(2031, 1))
        assertNull(documents.read(NotificationBaselineStore.KEY))
    }

    @Test fun openedNotificationsAreValidated() = runTest {
        val model = model()
        val digest = ScheduleUpdateNotice.digest("fictional")
        model.open("unrelated", emptyList()) { digest }
        assertNull(model.openedUpdate.value)
        model.open(changes, listOf("2032-10-20", "invalid")) { if (it == "revision") digest else "invalid" }
        val update = assertNotNull(model.openedUpdate.value)
        assertEquals(1, update.days.size)
        assertNull(update.documentRevision)
        model.open("takupoke.countdown.personal.x", emptyList()) { "not-an-id" }
        assertNull(model.openedCountdown.value)
        val id = "00000000-0000-4000-8000-000000000001"
        model.open("takupoke.countdown.personal.x", emptyList()) { if (it == "countdownID") id else "key" }
        assertEquals("key", model.openedCountdown.value?.target?.key)
    }
}
