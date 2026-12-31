package jp.n624.takupoke.core.countdown

import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import jp.n624.takupoke.core.common.MemoryDocumentStore
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.events.SchoolEventsPayload
import jp.n624.takupoke.core.events.SchoolEventsState
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleAvailability
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.SpecialScheduleRecord
import jp.n624.takupoke.core.special.SpecialScheduleSource
import jp.n624.takupoke.core.widget.WidgetSnapshot
import jp.n624.takupoke.core.widget.WidgetSnapshot.CountdownPhase as WidgetPhase
import jp.n624.takupoke.core.widget.WidgetSnapshotBuilder
import jp.n624.takupoke.core.widget.WidgetSnapshotSources
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class CountdownModelTest {
    private val documents = MemoryDocumentStore()
    private val schoolData = MemoryDocumentStore()
    private val delivery = FakeCountdownDelivery()
    private var alarm: Instant? = null
    private var now = day("2032-06-01").dateInJapan(12)!!
    private var inputs: CountdownInputs? = events(
        event("announce", "試験発表", "行事メモ", "2032-05-27"), event("exam", "架空試験", "テスト", "2032-06-10", "2032-06-12"),
        event("fair", "架空行事", "行事メモ", "2032-06-20"),
    )
    private val directory = Files.createTempDirectory("countdown-test").toFile()
    private val reminders = newReminders()
    private val model = open(reminders)

    @AfterTest fun clean() { directory.deleteRecursively() }

    private fun newReminders() = CountdownReminders(
        documents, delivery, { alarm = it }, { delivery.shown.keys.toSet() }, directory.resolve("receipt"),
    ) { now }

    private fun open(reminders: CountdownReminders = newReminders()) = CountdownModel(
        CountdownStore(documents, schoolData), reminders,
        delivery, { inputs }, Dispatchers.Unconfined, Dispatchers.Unconfined, { now },
    )

    private fun event(id: String, title: String, tag: String, first: String, last: String = first) =
        SchoolEventsPayload.IdentifiedEvent(id, title, tag, listOf(SchoolEventsPayload.Range(first, last)))

    private fun events(vararg events: SchoolEventsPayload.IdentifiedEvent) = CountdownInputs(
        events = mapOf(2032 to SchoolEventsPayload(2032, "fictional", null, events.toList())),
        sourceStates = mapOf(2032 to CountdownAvailability.available),
        loadedPeriod = SchoolDataPeriod(2032, 1),
    )

    private val notifying = CountdownPreferences(notifications = true, reminders = listOf(CountdownReminder(1, 20, 0)))

    private fun personal(first: String) = CountdownRegistration(
        UUID.randomUUID(), CountdownRegistration.Target.Personal(dates("架空予定A", first)), notifying,
    )

    private fun reopenedWidget(): WidgetSnapshot {
        val state = model.state.value
        val sources = WidgetSnapshotSources(
            scheduleReady = true, countdownsLoaded = true, namesSettled = true, timesSettled = true,
            timetable = null, changes = null, schoolEvents = SchoolEventsState(ready = true), specials = emptyList(),
            rules = null, times = null, countdowns = state.cards, classes = listOf("1_1"), changeClasses = emptyList(),
            international = false, automaticCandidates = state.automaticCandidates,
        )
        val snapshot = assertIs<WidgetSnapshotBuilder.Outcome.Ready>(WidgetSnapshotBuilder.capture(sources, now)).input.build()
        val json = storageJson.encodeToString(WidgetSnapshot.serializer(), snapshot)
        return storageJson.decodeFromString(WidgetSnapshot.serializer(), json)
    }

    private fun assertExamWeek(first: String, next: String) {
        val snapshot = reopenedWidget()
        fun shown(date: String) = assertNotNull(snapshot.countdowns(day(date).dateInJapan(12)!!)).single().let {
            Triple(it.countdown.title, it.countdown.start, it.phase)
        }
        assertEquals(Triple(first, "2026-12-15", WidgetPhase.Today), shown("2026-12-15"))
        assertEquals(Triple(next, "2026-12-18", WidgetPhase.Before(2)), shown("2026-12-16"))
        assertEquals(Triple(next, "2026-12-18", WidgetPhase.Today), shown("2026-12-18"))
        assertTrue(assertNotNull(snapshot.countdowns(day("2026-12-19").dateInJapan(12)!!)).isEmpty())
        val state = model.state.value
        assertEquals(day("2026-12-18"), state.homeCards.single().dates?.start)
        val automatic = assertNotNull(state.notificationCards).values.filter { it.id == CountdownAutomatic.identity }
        assertEquals(day("2026-12-18"), automatic.single().dates?.start)
        assertEquals(day("2026-12-17").dateInJapan(20), alarm)
    }

    @Test fun `widget keeps earlier school exams and respects a fixed registration after a clock correction`() = runBlocking {
        now = day("2026-12-16").dateInJapan(12)!!
        val exams = listOf(event("a", "架空試験A", "テスト", "2026-12-15"), event("b", "架空試験B", "テスト", "2026-12-18"))
        inputs = CountdownInputs(
            events = mapOf(2026 to SchoolEventsPayload(2026, "fictional", null, exams)),
            sourceStates = mapOf(2026 to CountdownAvailability.available),
        )
        model.update()
        assertTrue(model.save(CountdownAutomatic(enabled = true, preferences = notifying), model.state.value.library))
        assertExamWeek("架空試験A", "架空試験B")
        assertEquals("b", model.state.value.automaticSchoolExams.single().reference.eventID)
        val fixed = CountdownRegistration.Target.School(CountdownEventReference(2026, "a"), dates("架空試験A", "2026-12-15"), "架空登録")
        assertTrue(model.save(CountdownRegistration(UUID.randomUUID(), fixed, CountdownPreferences())))
        assertExamWeek("架空登録", "架空試験B")
    }

    @Test fun `widget keeps earlier class exams only within the loaded period`() = runBlocking {
        now = day("2026-12-16").dateInJapan(12)!!
        val kind = SpecialScheduleKind.exam
        val dates = listOf("2026-12-15", "2026-12-18", "2027-04-01")
        val analysis = SpecialScheduleAnalysis(
            kind = kind, sourceDigest = "fictional", sourceName = "fictional.pdf", parsedAt = now, schoolYear = 2026,
            coveredDates = dates, coveredClasses = listOf("1_1"), periodTimes = emptyMap(),
            lessons = dates.map { SpecialScheduleLesson(it, "1_1", 1, 1, 1, null, listOf("架空試験", "架空教員", "架空室"), 1) },
        )
        val record = SpecialScheduleRecord(kind, "fictional.pdf", "fictional.pdf", 10, analysis.sourceDigest, now, analysis)
        val source = SpecialScheduleSource(kind, "fictional.pdf", "fictional.pdf", 10, analysis.sourceDigest, now)
        val available = SpecialScheduleAvailability(true, false, false, mapOf(kind to source), mapOf(kind to record))
        inputs = CountdownInputs(
            loadedPeriod = SchoolDataPeriod(2026, 2), selection = CountdownClassSelection(listOf("1_1"), false),
            exams = CountdownExamSources(MaterialLibraryState(), true, false, 2026, available, listOf(analysis)),
        )
        model.update()
        val automatic = CountdownAutomatic(enabled = true, mode = CountdownExamMode.selectedClass, preferences = notifying)
        assertTrue(model.save(automatic, model.state.value.library))
        assertExamWeek(automatic.mode.label, automatic.mode.label)
        assertEquals(dates.take(2).map(::day), model.state.value.automaticCandidates.map { it.dates?.start })
    }

    @Test fun `registrations are shown, reserved and withdrawn`() = runBlocking {
        model.update()
        assertFalse(model.state.value.isConfigured)
        val registration = personal("2032-06-05")
        assertTrue(model.save(registration))
        val card = model.state.value.homeCards.single()
        assertEquals("1件予約済み", model.state.value.notificationStatuses[card.noticeTarget])
        assertEquals(day("2032-06-04").dateInJapan(20), alarm)
        assertNotNull(model.state.value.notificationCard(card.noticeTarget))
        val reopened = open()
        reopened.update()
        assertEquals(model.state.value.cards, reopened.state.value.cards)
        assertTrue(model.delete(registration.id))
        assertTrue(model.state.value.cards.isEmpty())
        assertNull(alarm)
    }

    @Test fun `the foreground observer refreshes the scheduled count on alarm delivery`() = runBlocking {
        model.update()
        assertTrue(model.save(personal("2032-06-05")))
        val target = model.state.value.cards.single().noticeTarget
        assertEquals("1件予約済み", model.state.value.notificationStatuses[target])
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            reminders.deliveries.first { it > 0 }
            model.update()
        }
        reminders.deliverDue()
        assertEquals(0, reminders.deliveries.value)
        now = checkNotNull(alarm)
        reminders.deliverDue()
        assertEquals(1, reminders.deliveries.value)
        observer.join()
        assertEquals("これからの通知日時はありません。", model.state.value.notificationStatuses[target])
        assertEquals(1, delivery.sent.size)
    }

    @Test fun `a stale edit cannot overwrite or restore a registration`() = runBlocking {
        model.update()
        val original = personal("2032-06-05")
        val updated = original.copy(preferences = notifying.copy(notifications = false))
        val stale = original.copy(target = personal("2032-06-06").target)
        assertTrue(model.save(original))
        assertTrue(model.save(updated, original))
        assertFalse(model.save(stale, original))
        assertNotNull(model.state.value.feedback)
        assertFalse(model.save(stale))
        assertEquals(listOf(updated), model.state.value.library.registrations)
        assertNull(alarm)
        assertTrue(model.delete(original.id))
        assertFalse(model.save(stale, original))
        assertNotNull(model.state.value.feedback)
        assertTrue(open().also { it.update() }.state.value.library.registrations.isEmpty())
        assertNull(alarm)
    }

    @Test fun `a school edit keeps newer published dates and a picker replacement checks the original`() = runBlocking {
        val school = CountdownRegistration.Target.School(CountdownEventReference(2032, "fair"), dates("架空行事", "2032-06-20"))
        val original = CountdownRegistration(UUID.randomUUID(), school, notifying)
        model.update()
        assertTrue(model.save(original))
        inputs = events(event("fair", "架空行事", "行事メモ", "2032-06-25"))
        model.update()
        inputs = events()
        val edited = original.copy(target = school.copy(alias = "架空予定"))
        assertTrue(model.save(edited, original))
        val latest = model.state.value.library.registrations.single()
        assertEquals(school.copy(alias = "架空予定", lastSaved = dates("架空行事", "2032-06-25")), latest.target)
        val replacement = edited.copy(target = school.copy(reference = CountdownEventReference(2032, "other")))
        assertFalse(model.save(replacement, original))
        assertTrue(model.save(replacement, edited))
        assertEquals(replacement, model.state.value.library.registrations.single())
    }

    @Test fun `a failed write keeps the previous settings`() = runBlocking {
        model.update()
        documents.beforeWrite = { error("fictional") }
        assertFalse(model.save(personal("2032-06-05")))
        assertTrue(model.state.value.library.registrations.isEmpty())
        assertNotNull(model.state.value.feedback)
        Unit
    }

    @Test fun `a school registration follows the published dates and keeps reminders of unconfirmed ones`() = runBlocking {
        val reference = CountdownEventReference(2032, "fair")
        val registration = CountdownRegistration(
            UUID.randomUUID(), CountdownRegistration.Target.School(reference, dates("架空行事", "2032-06-20")), notifying,
        )
        model.update()
        assertTrue(model.save(registration))
        assertNotNull(alarm)
        inputs = events(event("fair", "架空行事", "行事メモ", "2032-06-25"))
        model.update()
        assertEquals(day("2032-06-25"), model.state.value.cards.single().dates?.start)
        assertEquals(day("2032-06-24").dateInJapan(20), alarm)
        inputs = inputs!!.copy(sourceStates = emptyMap())
        model.update()
        assertEquals(CountdownAvailability.sourcePending, model.state.value.cards.single().availability)
        assertEquals(day("2032-06-24").dateInJapan(20), alarm)
        assertEquals("1件予約済み", model.state.value.notificationStatuses.values.single())
        inputs = events()
        model.update()
        assertEquals(CountdownAvailability.missingEvent, model.state.value.cards.single().availability)
        assertNull(alarm)
        assertEquals("通知する日程がありません。", model.state.value.notificationStatuses.values.single())
        assertEquals(day("2032-06-25"), model.state.value.cards.single().dates?.start)
    }

    @Test fun `a stale automatic editor cannot reenable reminders or replace a newer origin`() = runBlocking {
        model.update()
        val enabled = CountdownAutomatic(enabled = true, preferences = notifying.copy(progressEnabled = true))
        assertTrue(model.save(enabled, model.state.value.library))
        val original = model.state.value.library
        val key = assertNotNull(model.state.value.automaticProgress).key
        val edit = CountdownOriginEdit.Change(key, day("2032-06-01"), useUnlinked = false)
        assertTrue(model.save(enabled, original, edit))
        assertFalse(model.save(enabled, original, edit.copy(date = null)))
        assertEquals(edit.date, model.state.value.automaticProgress?.origin?.date)
        val disabled = enabled.copy(enabled = false)
        assertTrue(model.save(disabled, original))
        val saved = model.state.value.library
        assertFalse(model.save(enabled.copy(preferences = notifying), original))
        assertNotNull(model.state.value.feedback)
        assertEquals(saved, open().also { it.update() }.state.value.library)
        assertEquals(edit.date, saved.automatic.customOrigins?.single()?.date)
        assertFalse(saved.automatic.enabled)
        assertNull(alarm)
    }

    @Test fun `the automatic school exam takes its progress from the announcement until it is changed`() = runBlocking {
        model.update()
        val automatic = CountdownAutomatic(enabled = true, preferences = notifying.copy(progressEnabled = true))
        assertTrue(model.save(automatic, model.state.value.library))
        val original = model.state.value.library
        val progress = assertNotNull(model.state.value.automaticProgress)
        assertEquals(day("2032-05-27"), progress.origin.date)
        assertEquals(1, model.state.value.automaticSchoolExams.size)

        val late = CountdownOriginEdit.Change(progress.key, day("2032-06-10"), useUnlinked = false)
        assertFalse(model.save(automatic, original, late))
        val other = CountdownExamProgressKey.School(CountdownEventReference(2032, "other"))
        assertFalse(model.save(automatic, original, CountdownOriginEdit.Change(other, day("2032-06-01"), useUnlinked = false)))
        assertTrue(model.save(automatic, original, late.copy(date = day("2032-06-01"))))
        assertEquals(CountdownProgressOrigin.Custom(day("2032-06-01")), model.state.value.automaticProgress?.origin)
        assertEquals(day("2032-06-01"), model.previewAutomatic(model.state.value.library.automatic).progress?.origin?.date)
        assertTrue(model.save(automatic, model.state.value.library, late.copy(date = null)))
        assertIs<CountdownProgressOrigin.Announcement>(model.state.value.automaticProgress?.origin)
        Unit
    }

    @Test fun `the class exam explains missing classes and unopened documents`() = runBlocking {
        model.update()
        model.save(CountdownAutomatic(enabled = true, mode = CountdownExamMode.selectedClass), model.state.value.library)
        assertEquals(CountdownAvailability.noClass, model.state.value.cards.single().availability)
        inputs = inputs!!.copy(selection = CountdownClassSelection(listOf("1_1"), false))
        model.update()
        assertEquals(CountdownAvailability.loading, model.state.value.cards.single().availability)
        inputs = inputs!!.copy(loadedPeriod = null)
        model.update()
        assertEquals(CountdownAvailability.loading, model.state.value.cards.single().availability)
    }

    @Test fun `exam reminders stay while the exams cannot be read and leave with the exams`() = runBlocking {
        model.update()
        assertTrue(model.save(CountdownAutomatic(enabled = true, preferences = notifying), model.state.value.library))
        val reserved = day("2032-06-09").dateInJapan(20)
        assertEquals(reserved, alarm)
        val published = inputs!!
        inputs = published.copy(events = emptyMap(), sourceStates = emptyMap())
        model.update()
        assertEquals(CountdownAvailability.missingYear, model.state.value.cards.single().availability)
        assertEquals(reserved, alarm)
        assertEquals("前に予約した通知を残しています。", model.state.value.notificationStatuses.values.single())
        inputs = events(event("fair", "架空行事", "行事メモ", "2032-06-20"))
        model.update()
        assertNull(alarm)
    }

    @Test fun `damaged storage keeps the original until the user resets it`() = runBlocking {
        val damaged = "{broken".encodeToByteArray()
        documents.write("countdown/library", damaged)
        model.update()
        assertEquals(CountdownState.StorageState.corrupt, model.state.value.storageState)
        assertFalse(model.save(personal("2032-06-05")))
        model.retryStorageLoad()
        model.stopNoticesWhileStorageIsUnavailable()
        assertContentEquals(damaged, documents.read("countdown/library"))
        model.recoverCorruptStorage()
        assertEquals(CountdownState.StorageState.ready, model.state.value.storageState)
        assertTrue(model.save(personal("2032-06-05")))
    }

    @Test fun `missing inputs keep the cards and reminders`() = runBlocking {
        model.update()
        model.save(personal("2032-06-05"))
        val before = model.state.value
        inputs = null
        now = now.plusSeconds(60)
        model.update()
        assertEquals(before, model.state.value)
        assertNotNull(alarm)
        Unit
    }
}
