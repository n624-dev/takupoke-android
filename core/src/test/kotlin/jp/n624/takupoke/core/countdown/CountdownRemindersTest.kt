package jp.n624.takupoke.core.countdown

import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import jp.n624.takupoke.core.common.MemoryDocumentStore
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.notifications.NotificationCategory
import jp.n624.takupoke.core.notifications.NotificationContent
import jp.n624.takupoke.core.notifications.NotificationDelivery
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.encodeToString

internal class FakeCountdownDelivery : NotificationDelivery {
    var allowed = true
    val shown = mutableMapOf<String, NotificationContent>()
    val sent = mutableListOf<NotificationContent>()

    override fun allowed() = allowed
    override fun allowed(category: NotificationCategory) = allowed && category == NotificationCategory.countdown
    override suspend fun requestAuthorization() = allowed
    override fun shownRevisions(identifier: String) = setOfNotNull(shown[identifier]?.revision)
    override fun send(content: NotificationContent) {
        sent += content
        shown[content.identifier] = content
    }
    override fun remove(identifiers: Collection<String>) { identifiers.forEach(shown::remove) }
}

class CountdownRemindersTest {
    private val documents = MemoryDocumentStore()
    private val directory = Files.createTempDirectory("reminder-test").toFile()
    private val receipt = directory.resolve("receipt")
    private val delivery = FakeCountdownDelivery()
    private var alarm: Instant? = null
    private var now = at("2032-06-01", 12)
    private val reminders = open()

    @AfterTest fun clean() { directory.deleteRecursively() }

    private fun open() = CountdownReminders(documents, delivery, { alarm = it }, { delivery.shown.keys.toSet() }, receipt) { now }

    private fun at(date: String, hour: Int) = day(date).dateInJapan(hour)!!

    private val preferences = CountdownPreferences(
        notifications = true, reminders = listOf(CountdownReminder(1, 20, 0), CountdownReminder(0, 8, 0)),
    )
    private val card = CountdownCard(
        UUID.randomUUID(), "架空予定A", dates("架空予定A", "2032-06-10"), preferences, CountdownAvailability.available,
    )

    private fun plan(vararg cards: CountdownCard) =
        CountdownNoticePlan(CountdownNotice.planned(cards.toList(), now), cards.associateBy { it.noticeTarget })

    @Test fun `reminders are delivered in turn and survive a restart`() {
        assertEquals("2件予約済み", reminders.reconcile(plan(card))[card.noticeTarget])
        assertEquals(at("2032-06-09", 20), alarm)
        alarm = null
        val restarted = open()
        restarted.deliverDue()
        assertEquals(at("2032-06-09", 20), alarm)
        assertTrue(delivery.shown.isEmpty())

        now = at("2032-06-09", 21)
        restarted.deliverDue()
        val content = delivery.shown.values.single()
        assertEquals("架空予定A", content.title)
        assertEquals(card.id.toString(), content.information["countdownID"])
        assertEquals(card.targetKey, content.information["targetKey"])
        assertEquals(at("2032-06-10", 8), alarm)
        now = at("2032-06-10", 8)
        restarted.deliverDue()
        assertEquals(2, delivery.shown.size)
        assertNull(alarm)
        assertEquals("これからの通知日時はありません。", restarted.reconcile(plan(card))[card.noticeTarget])
        assertEquals(2, delivery.shown.size)
    }

    @Test fun `a failed write still arms the next reminder without repeating a dismissed delivery`() {
        reminders.reconcile(plan(card))
        now = at("2032-06-09", 20)
        alarm = null
        var attempts = 0
        documents.beforeWrite = { attempts += 1; error("fictional") }
        reminders.deliverDue()
        assertEquals(2, attempts)
        assertEquals(at("2032-06-10", 8), alarm)
        assertEquals(1, delivery.sent.size)
        delivery.shown.clear()
        documents.beforeWrite = {}
        now = at("2032-06-10", 8)
        open().deliverDue()
        assertEquals(2, delivery.sent.size)
        assertEquals(2, delivery.sent.map { it.identifier }.distinct().size)
        assertNull(alarm)
        assertFalse(receipt.exists())
    }

    @Test fun `reconciliation repairs a failed delivery write and skips the same shown revision`() {
        reminders.reconcile(plan(card))
        val original = checkNotNull(documents.read(CountdownReminders.RESERVATIONS))
        now = at("2032-06-09", 20)
        documents.beforeWrite = { error("fictional") }
        reminders.reconcile(plan(card))
        assertEquals(at("2032-06-10", 8), alarm)
        val shown = delivery.shown.toMap()
        delivery.shown.clear()
        documents.beforeWrite = {}
        assertEquals("1件予約済み", open().reconcile(plan(card))[card.noticeTarget])
        assertFalse(receipt.exists())
        assertEquals(1, delivery.sent.size)

        // The process ended after posting but before any record of delivery was written.
        documents.write(CountdownReminders.RESERVATIONS, original)
        delivery.shown.putAll(shown)
        open().deliverDue()
        assertEquals(1, delivery.sent.size)
        assertEquals(at("2032-06-10", 8), alarm)
    }

    @Test fun `a transient write failure is retried while the reservation list is locked`() {
        reminders.reconcile(plan(card))
        now = at("2032-06-09", 20)
        var writes = 0
        documents.beforeWrite = { check(++writes > 1) }
        reminders.deliverDue()
        assertEquals(2, writes)
        assertFalse(receipt.exists())
        delivery.shown.clear()
        open().deliverDue()
        assertEquals(1, delivery.sent.size)
        assertEquals(at("2032-06-10", 8), alarm)
    }

    @Test fun `a preallocated receipt survives a restart when neither atomic write is possible`() {
        reminders.reconcile(plan(card))
        val spare = directory.resolve("receipt.reserve")
        assertTrue(spare.length() > 0)
        val original = Files.createLink(directory.resolve("allocated").toPath(), spare.toPath())
        now = at("2032-06-09", 20)
        assertTrue(receipt.mkdir())
        documents.beforeWrite = { error("fictional") }
        reminders.deliverDue()
        assertTrue(Files.isSameFile(original, spare.toPath()))
        assertEquals(1, delivery.sent.size)
        assertEquals(at("2032-06-10", 8), alarm)

        delivery.shown.clear()
        documents.beforeWrite = {}
        assertTrue(receipt.delete())
        now = at("2032-06-10", 8)
        open().deliverDue()
        assertEquals(2, delivery.sent.size)
        assertEquals(2, delivery.sent.map { it.identifier }.distinct().size)
        assertNull(alarm)
    }

    @Test fun `when no write is possible the running receiver still posts and remembers the delivery`() {
        reminders.reconcile(plan(card))
        now = at("2032-06-09", 20)
        assertTrue(receipt.mkdir())
        val spare = directory.resolve("receipt.reserve")
        assertTrue(spare.delete())
        assertTrue(spare.mkdir())
        documents.beforeWrite = { error("fictional") }
        assertFailsWith<IllegalStateException> { reminders.deliverDue() }
        assertEquals(1, delivery.sent.size)
        assertEquals(at("2032-06-10", 8), alarm)
        documents.beforeWrite = {}
        delivery.shown.clear()
        reminders.reconcile(plan(card))
        assertEquals(1, delivery.sent.size)
    }

    @Test fun `an older reservation list can recover a write and still erase private reminders`() {
        val exam = card.copy(
            id = CountdownAutomatic.identity, expiry = at("2032-10-01", 0), classScope = "b".repeat(64), evidence = "fictional",
        )
        val old = plan(exam).desired.map(::CountdownReservation)
        val bytes = """{"reservations":${storageJson.encodeToString(old)}}""".encodeToByteArray()
        documents.write(CountdownReminders.RESERVATIONS, bytes)
        now = at("2032-06-09", 20)
        documents.beforeWrite = { error("fictional") }
        reminders.deliverDue()
        assertEquals(1, delivery.sent.size)
        assertTrue(receipt.exists())
        assertFalse(reminders.expirePrivate(removeDelivered = true))
        documents.beforeWrite = {}
        assertTrue(open().expirePrivate(removeDelivered = true))
        assertFalse(receipt.exists())
        assertTrue(delivery.shown.isEmpty())
        assertNull(alarm)
        assertFalse(checkNotNull(documents.read(CountdownReminders.RESERVATIONS)).decodeToString().contains("fictional"))
    }

    @Test fun `a reminder is not delivered after its event`() {
        reminders.reconcile(plan(card))
        now = at("2032-06-11", 0)
        reminders.deliverDue()
        assertTrue(delivery.shown.isEmpty())
        assertNull(alarm)
    }

    @Test fun `a changed date replaces the reservations and the shown reminder`() {
        reminders.reconcile(plan(card))
        now = at("2032-06-09", 20)
        reminders.deliverDue()
        assertEquals(1, delivery.shown.size)
        val moved = card.copy(dates = dates("架空予定A", "2032-06-20"))
        reminders.reconcile(plan(moved))
        assertTrue(delivery.shown.isEmpty())
        assertEquals(at("2032-06-19", 20), alarm)
    }

    @Test fun `a missed reminder of a removed card is not shown`() {
        reminders.reconcile(plan(card))
        now = at("2032-06-09", 21)
        reminders.reconcile(plan())
        assertTrue(delivery.shown.isEmpty())
        assertNull(alarm)
    }

    @Test fun `no permission clears the reservations and says so`() {
        reminders.reconcile(plan(card))
        delivery.allowed = false
        assertEquals("端末で通知が許可されていません。", reminders.reconcile(plan(card))[card.noticeTarget])
        assertNull(alarm)
    }

    @Test fun `a failed write is reported and a damaged list is rebuilt`() {
        documents.beforeWrite = { error("fictional") }
        assertEquals("通知の予約状況を確認できません。", reminders.reconcile(plan(card))[card.noticeTarget])
        assertFalse(reminders.removeAll())
        documents.beforeWrite = {}
        documents.write(CountdownReminders.RESERVATIONS, "{".encodeToByteArray())
        reminders.deliverDue()
        assertEquals("2件予約済み", reminders.reconcile(plan(card))[card.noticeTarget])
    }

    @Test fun `class reminders wait while the documents load and are withdrawn with them`() {
        val scope = "a".repeat(64)
        val exam = card.copy(
            id = CountdownAutomatic.identity, expiry = at("2032-10-01", 0), classScope = scope, evidence = "fictional",
        )
        val keys = preferences.reminders.map { it.key }.toSet()
        fun loading(scope: String) = CountdownNoticePlan(emptyList(), emptyMap(), scope, keys)
        reminders.reconcile(plan(exam))
        reminders.reconcile(loading(scope))
        assertEquals(at("2032-06-09", 20), alarm)
        now = at("2032-06-09", 20)
        reminders.deliverDue()
        assertFalse(delivery.shown.values.single().title.contains("架空予定A"))
        reminders.reconcile(loading(scope))
        assertEquals(1, delivery.shown.size)

        assertTrue(reminders.expirePrivate(removeDelivered = false))
        assertNull(alarm)
        assertEquals(1, delivery.shown.size)
        assertTrue(reminders.expirePrivate(removeDelivered = true))
        assertTrue(delivery.shown.isEmpty())

        now = at("2032-06-01", 12)
        reminders.reconcile(plan(exam))
        reminders.reconcile(loading("b".repeat(64)))
        assertNull(alarm)
    }
}
