package jp.n624.takupoke.android.e2e

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import jp.n624.takupoke.android.countdown.CountdownRow
import jp.n624.takupoke.android.notifications.NotificationCenter
import jp.n624.takupoke.android.notifications.NotificationSettingsView
import jp.n624.takupoke.android.shell.*
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.common.*
import jp.n624.takupoke.core.countdown.*
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.materials.*
import jp.n624.takupoke.core.notifications.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ReminderDeliveryTest {
    @get:Rule val compose = createComposeRule()
    private val language = L10n.language
    private val root = TestData.newRoot()
    private val database = SchoolDatabase(TestData.IsolatedContext(root))
    private val center = NotificationCenter(targetContext)
    private val manager = targetContext.getSystemService(NotificationManager::class.java)
    private val sent = mutableListOf<NotificationContent>()
    private val errors = mutableListOf<Throwable>()
    private val scope = MainScope() + CoroutineExceptionHandler { _, error -> errors += error }
    private val preferences = MemoryPreferences()
    private var now = Instant.parse("2032-10-15T01:00:00Z")
    private var alarm: Instant? = null
    private var permissionError = false
    private var allowed = true
    private var system = false
    private var deliveryError = false
    private val delivery = object : NotificationDelivery {
        override fun allowed() = allowed
        override fun allowed(category: NotificationCategory) = allowed
        override suspend fun requestAuthorization(): Boolean {
            if (permissionError) throw SecurityException("permission unavailable")
            return allowed
        }
        override fun shownRevisions(identifier: String) = if (system) center.shownRevisions(identifier) else emptySet()
        override fun send(content: NotificationContent) {
            if (deliveryError) throw SecurityException("posting unavailable")
            sent += content
            if (system) center.send(content)
        }
        override fun remove(identifiers: Collection<String>) {
            if (system) center.remove(identifiers)
        }
    }

    @After fun close() {
        scope.cancel()
        if (system) center.remove(sent.map { it.identifier })
        database.close()
        root.deleteRecursively()
        L10n.language = language
        if (system) center.createChannels()
    }

    private fun useSystem() {
        if (Build.VERSION.SDK_INT >= 33 && !center.allowed()) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
                targetContext.packageName, Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        center.createChannels()
        assertTrue(center.allowed())
        system = true
    }

    private fun posted(title: String, body: String) {
        val expected = sent.last()
        fun matching() = manager.activeNotifications.filter {
            it.tag == expected.identifier && it.notification.extras.getString(NotificationCenter.REVISION) == expected.revision
        }
        compose.waitUntil(10_000) { matching().isNotEmpty() }
        val notification = matching().single().notification
        assertEquals(title, notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(body, notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(expected.category.channelId, notification.channelId)
        assertNotNull(notification.contentIntent)
    }

    private fun schedules() = ScheduleNotifications(delivery, preferences, NotificationBaselineStore(database.school),
        scope, Dispatchers.Main.immediate, Dispatchers.IO) { now }

    private fun update(model: ScheduleNotifications, count: Int) {
        val digest = "revision-$count"
        val rows = (1..count).map { ScheduleChange("2032-10-20", "3_IT", "$it", "", "架空科目$it", "", "", "", "", "") }
        val analysis = ChangeAnalysis(sourceDigest = digest, sourceName = "example.xlsx", defaultYear = 2032, parsedAt = now, records = rows)
        val record = MaterialRecord(MaterialKind.changes, MaterialSource(selectionID = "selection"), "example.xlsx",
            "saved.xlsx", 1, digest, acquiredAt = now)
        runBlocking {
            model.reconcile(MaterialLibraryState(records = listOf(record), changeAnalysis = analysis),
                emptyMap(), emptyMap(), SchoolDataPeriod.current(now))
        }
    }

    @Test fun backgroundChangesUseSingularAndPluralOnTheSystemChannel() {
        L10n.language = AppLanguage.ENGLISH
        useSystem()
        preferences.string("timetableSelectedClasses").value = "3_IT"
        preferences.boolean("notifyScheduleChanges").value = true
        update(schedules(), 1)
        assertTrue(sent.isEmpty())
        update(schedules(), 2)
        posted("Timetable Changes", "Check 1 timetable change.")
        update(schedules(), 4)
        posted("Timetable Changes", "Check 2 timetable changes.")
        update(schedules(), 4)
        assertEquals(2, sent.size)
        assertEquals(2, sent.map { it.revision }.distinct().size)
        sent.forEach {
            assertEquals(ScheduleUpdateNotice.Kind.changes.identifier, it.identifier)
            assertEquals(listOf("2032-10-20"), it.days)
        }
    }

    private fun settings(): ScheduleNotifications {
        L10n.language = AppLanguage.JAPANESE
        preferences.string("timetableSelectedClasses").value = "3_IT"
        val model = schedules()
        compose.setContent { TakupokeTheme { NavigationHost(Navigator()) { NotificationSettingsView(model, center) } } }
        return model
    }

    @Test fun permissionRequestFailureIsDifferentFromDenial() {
        settings()
        val toggle = compose.onNodeWithText("時間割変更")
        allowed = false
        toggle.assertIsOff().performClick()
        compose.await(hasText("端末で通知が許可されていません。"))
        toggle.assertIsOff()
        permissionError = true
        toggle.performClick()
        compose.runOnIdle { assertTrue(errors.toString(), errors.isEmpty()) }
        compose.await(hasText("通知の許可を確認できませんでした。"))
        compose.onNodeWithText("端末で通知が許可されていません。").assertDoesNotExist()
        compose.onNodeWithText("端末の通知設定を開く").assertIsEnabled()
        toggle.assertIsOff().assertIsEnabled()
    }

    @Test fun postingFailureKeepsIndependentChoicesEnabled() {
        val model = settings()
        val changes = compose.onNodeWithText("時間割変更")
        val exams = compose.onNodeWithText("試験・返却")
        exams.assertIsOff().performClick().assertIsOn()
        changes.assertIsOff().performClick().assertIsOn()
        update(model, 1)
        deliveryError = true
        update(model, 2)
        compose.onNodeWithText("更新通知を送信できませんでした。次の更新確認で再試行します。").assertIsDisplayed()
        changes.assertIsOn()
        exams.assertIsOn().performClick().assertIsOff()
        changes.assertIsOn()
    }

    private fun open() = CountdownReminders(database.personal, delivery, { alarm = it },
        { if (system) center.shownIdentifiers() else emptySet() }, File(root, "receipt")) { now }
    private fun day(number: Int) = LocalDate.of(2032, 10, number)
    private fun card(start: Int, exam: Boolean = false): CountdownCard {
        val title = "架空予定$start"
        return CountdownCard(if (exam) CountdownAutomatic.identity else UUID.randomUUID(), title,
            CountdownDates(title, listOf(CountdownRange(day(start), day(start + 1)))),
            CountdownPreferences(notifications = true), CountdownAvailability.available,
            reference = if (exam) CountdownEventReference(2032, "example-$start") else null)
    }

    private fun plan(cards: List<CountdownCard>) =
        CountdownNoticePlan(CountdownNotice.planned(cards, now), cards.associateBy { it.noticeTarget })

    private fun reservations() = Json.parseToJsonElement(requireNotNull(database.personal.read("countdown/reservations"))
        .decodeToString()).jsonObject.getValue("reservations").jsonArray.map {
        storageJson.decodeFromJsonElement(CountdownReservation.serializer(), it)
    }

    @Test fun currentExamStaysVisibleWhileBothFutureExamsAreReserved() {
        L10n.language = AppLanguage.JAPANESE
        val exams = CountdownAutomaticCards(listOf(14, 23, 29).map { card(it, exam = true) })
        val status = open().reconcile(plan(exams.notificationTargets))
        compose.setContent { TakupokeTheme { CountdownRow(requireNotNull(exams.displayed), day(15)) } }
        compose.onNode(hasText("架空予定14") and hasText("最終日")).assertIsDisplayed()
        for (number in listOf(23, 29)) compose.onNodeWithText("架空予定$number").assertDoesNotExist()
        val expected = listOf(23 to 16, 29 to 22, 23 to 22, 29 to 28).map { (start, fire) ->
            exams.ordered.single { it.title == "架空予定$start" }.noticeTarget to day(fire).dateInJapan(20)
        }
        val saved = reservations()
        assertEquals(4, saved.size)
        assertEquals(4, saved.map { it.identifier }.distinct().size)
        assertEquals(expected.toSet(), saved.map { it.target to it.fireAt }.toSet())
        exams.ordered.drop(1).forEach { assertEquals("2件予約済み", status[it.noticeTarget]) }
        assertEquals(day(16).dateInJapan(20), alarm)
    }

    @Test fun reopeningRemovesOnlyTheChosenRegistrationAndDeliversOnceInTheNewLanguage() {
        L10n.language = AppLanguage.ENGLISH
        useSystem()
        val first = card(23)
        val second = card(26)
        val other = NotificationContent("sample-control", NotificationCategory.changes, "Control", "Sample", "control")
        delivery.send(other)
        posted("Control", "Sample")
        val status = open().reconcile(plan(listOf(first, second)))
        assertEquals(mapOf(first.noticeTarget to "2 notifications scheduled", second.noticeTarget to "2 notifications scheduled"), status)
        val before = reservations()
        assertEquals(4, before.size)
        assertEquals(day(16).dateInJapan(20), alarm)
        assertTrue(open().remove { it == first.noticeTarget })
        assertEquals(before.filter { it.target == second.noticeTarget }, reservations())
        assertEquals(day(19).dateInJapan(20), alarm)
        L10n.language = AppLanguage.JAPANESE
        center.createChannels()
        now = requireNotNull(alarm)
        open().deliverDue()
        posted(second.title, "カウントダウンを確認してください。")
        val notice = sent.last()
        assertEquals(second.id.toString(), notice.information["countdownID"])
        assertEquals(second.targetKey, notice.information["targetKey"])
        assertEquals(day(25).dateInJapan(20), reservations().single().fireAt)
        open().deliverDue()
        assertEquals(listOf(other, notice), sent)
        assertTrue(open().remove { it == second.noticeTarget })
        open().reconcile(plan(emptyList()))
        assertTrue(reservations().isEmpty())
        assertNull(alarm)
        compose.waitUntil(10_000) { notice.identifier !in center.shownIdentifiers() }
        assertTrue(other.identifier in center.shownIdentifiers())
    }
}
