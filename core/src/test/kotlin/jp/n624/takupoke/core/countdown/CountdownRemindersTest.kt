package jp.n624.takupoke.core.countdown

import java.time.Instant
import java.util.UUID
import jp.n624.takupoke.core.common.MemoryDocumentStore
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.notifications.NotificationCategory
import jp.n624.takupoke.core.notifications.NotificationContent
import jp.n624.takupoke.core.notifications.NotificationDelivery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class FakeCountdownDelivery : NotificationDelivery {
    var allowed = true
    val shown = mutableMapOf<String, NotificationContent>()

    override fun allowed() = allowed
    override fun allowed(category: NotificationCategory) = allowed && category == NotificationCategory.countdown
    override suspend fun requestAuthorization() = allowed
    override fun shownRevisions(identifier: String) = setOfNotNull(shown[identifier]?.revision)
    override fun send(content: NotificationContent) { shown[content.identifier] = content }
    override fun remove(identifiers: Collection<String>) { identifiers.forEach(shown::remove) }
}

class CountdownRemindersTest {
    private val documents = MemoryDocumentStore()
    private val delivery = FakeCountdownDelivery()
    private var alarm: Instant? = null
    private var now = at("2032-06-01", 12)
    private val reminders = open()

    /** A new process: only the documents and the shown notifications remain. */
    private fun open() = CountdownReminders(documents, delivery, { alarm = it }, { delivery.shown.keys.toSet() }, { now })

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
