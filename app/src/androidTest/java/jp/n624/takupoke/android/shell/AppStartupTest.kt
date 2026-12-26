package jp.n624.takupoke.android.shell

import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Looper
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import jp.n624.takupoke.android.AppStartup
import jp.n624.takupoke.android.MainActivity
import jp.n624.takupoke.android.TakupokeApplication
import jp.n624.takupoke.android.countdown.CountdownAlarmReceiver
import jp.n624.takupoke.android.notifications.NotificationCenter
import jp.n624.takupoke.android.testing.ScriptedNetwork
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.await
import jp.n624.takupoke.android.testing.onMain
import jp.n624.takupoke.android.testing.shows
import jp.n624.takupoke.android.testing.tap
import jp.n624.takupoke.android.testing.targetContext
import jp.n624.takupoke.android.testing.waitUntil
import jp.n624.takupoke.android.widget.WidgetClockReceiver
import jp.n624.takupoke.android.widget.WidgetDestination
import jp.n624.takupoke.android.widget.WidgetSnapshotReader
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.countdown.CountdownAlarm
import jp.n624.takupoke.core.countdown.CountdownReminders
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.LinkPreferencesStore
import jp.n624.takupoke.core.personal.PersonalEventSettings
import jp.n624.takupoke.core.widget.WidgetAppGroup
import jp.n624.takupoke.core.widget.WidgetKind
import jp.n624.takupoke.core.widget.WidgetSnapshot
import jp.n624.takupoke.core.widget.WidgetSnapshotPublication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AppStartupTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val application = targetContext.applicationContext as TakupokeApplication
    private val previous = application.startup
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val root = TestData.newRoot()
    private val context = TestData.IsolatedContext(root)
    private val directory = File(root, "settings").apply { mkdirs() }
    private val file = File(directory, "preferences.json")
    private val widgetFile = File(directory, WidgetAppGroup.fileName)
    private val widgetContext = object : ContextWrapper(targetContext) {
        @Volatile var allowed = true
        override fun getNoBackupFilesDir() = directory
        override fun checkSelfPermission(permission: String) =
            if (allowed) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
    }

    private fun widgetSnapshot() = WidgetSnapshot(
        days = listOf(WidgetSnapshot.Day(
            day = "2032-04-12", lessons = emptyList(), note = "架空の休み",
            personal = listOf(WidgetSnapshot.Personal("架空の面談", "終日")),
        )),
        personalSelection = PersonalEventSettings.widgetSelection(setOf("fictional")),
    )

    private fun start(
        loader: AppPreferences.Loader = AppPreferences.Loader { directory },
        alarm: CountdownAlarm = CountdownAlarm {},
    ) = onMain {
        val database = SchoolDatabase(context)
        val center = NotificationCenter(context)
        AppStartup(scope, loader::load, {
            CountdownReminders(database.personal, center, alarm, center::shownIdentifiers, File(root, "receipt"))
        }) { preferences, reminders ->
            ApplicationData(context, ScriptedNetwork(), preferences, database, notificationCenter = center, reminders = reminders)
        }.also { application.startup = it }
    }

    @After fun close() {
        onMain {
            scope.cancel()
            if (application.startup !== previous) application.startup.state.value.data?.close()
            application.startup = previous
        }
        root.deleteRecursively()
    }

    @Test fun alarmFinishesEvenOnFailureWhileSettingsAreBlockedAndSharesTheAppsReminders() {
        val resume = CountDownLatch(1)
        val armed = CountDownLatch(2)
        val startup = start(AppPreferences.Loader {
            check(resume.await(15, TimeUnit.SECONDS))
            directory
        }) {
            armed.countDown()
            if (armed.count == 0L) error("fictional alarm failure")
        }
        val receiver = CountdownAlarmReceiver()
        try {
            repeat(2) {
                val finished = CountDownLatch(1)
                onMain { receiver.deliver(targetContext, finished::countDown) }
                assertTrue(finished.await(3, TimeUnit.SECONDS))
            }
            assertEquals(0L, armed.count)
            assertNull(startup.state.value.data)
        } finally {
            resume.countDown()
        }
        val data = runBlocking { checkNotNull(startup.awaitData()) }
        assertSame(startup.reminders, data.reminders)
    }

    @Test fun slowStorageLeavesMainFreeAndWorkersWaitForMigratedSettings() {
        val reading = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val legacy = File(directory, "settings.json")
        legacy.writeText("""{"primaryClass":"2_X","changeNotifications":true}""")
        val startup = start(AppPreferences.Loader {
            check(Looper.myLooper() != Looper.getMainLooper())
            reading.countDown()
            check(resume.await(15, TimeUnit.SECONDS))
            directory
        })
        val worker = scope.async { startup.awaitData() }
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            onMain {
                assertNull(startup.state.value.data)
                assertFalse(worker.isCompleted)
            }
        } finally {
            resume.countDown()
        }
        val data = runBlocking { checkNotNull(worker.await()) }
        assertEquals("2_X", data.preferences.timetableSelectedClasses.value)
        assertTrue(data.preferences.notifyScheduleChanges.value)
        assertFalse(legacy.exists())
        assertTrue(file.isFile)
    }

    @Test fun widgetClockRedrawsAndSchedulesBeforeSettingsThenRestoresConfirmedEvents() {
        val saved = widgetSnapshot()
        val clean = checkNotNull(saved.withoutPersonalEvents())
        widgetFile.writeBytes(WidgetAppGroup.encode(saved))
        file.writeText(
            """{"timetableSelectedClasses":"2_X","personalEventsEnabled":true,"personalEventsInWidgets":true,"personalEventsCalendars":"[\"fictional\"]"}""",
        )
        val resume = CountDownLatch(1)
        val startup = start(AppPreferences.Loader {
            check(resume.await(15, TimeUnit.SECONDS))
            directory
        })
        val publication = WidgetSnapshotPublication<Int>()
        val draws = mutableListOf<WidgetSnapshot?>()
        val alarms = mutableListOf<WidgetSnapshot?>()
        val reader = WidgetSnapshotReader(
            scope, publication,
            redraw = { draws.add(publication.shown.value.snapshot) },
            schedule = { _, value -> alarms.add(value) },
        )
        try {
            reader.start(widgetContext)
            waitUntil("the initial widget redraw", seconds = 3) { alarms.isNotEmpty() }
            val finished = CountDownLatch(1)
            onMain { WidgetClockReceiver().deliver(widgetContext, finished::countDown, reader::refresh) }
            assertTrue(finished.await(3, TimeUnit.SECONDS))
            assertNull(startup.state.value.data)
            assertEquals(listOf(clean, clean), draws)
            assertEquals(draws, alarms)
            assertEquals(saved, WidgetAppGroup.decode(widgetFile.readBytes()))
        } finally {
            resume.countDown()
        }
        waitUntil("settings authorize a new redraw") { alarms.lastOrNull() == saved }
        assertEquals(saved, draws.last())
    }

    @Test fun failedSettingsDoNotDelayCalendarWithdrawalOrTheNextAlarm() {
        val saved = widgetSnapshot()
        widgetFile.writeBytes(WidgetAppGroup.encode(saved))
        check(file.mkdir())
        val startup = start()
        assertNull(runBlocking { startup.awaitData() })
        val publication = WidgetSnapshotPublication<Int>()
        val alarms = mutableListOf<WidgetSnapshot?>()
        val reader = WidgetSnapshotReader(scope, publication, {}, { _, value -> alarms.add(value) })
        runBlocking { reader.refresh(widgetContext).join() }
        val clean = saved.withoutPersonalEvents()
        assertEquals(clean, alarms.single())
        assertEquals(saved, WidgetAppGroup.decode(widgetFile.readBytes()))
        widgetContext.allowed = false
        runBlocking { reader.refresh(widgetContext).join() }
        assertEquals(listOf(clean, clean), alarms)
        assertEquals(clean, WidgetAppGroup.decode(widgetFile.readBytes()))
    }

    @Test fun restartedWidgetCannotShowAClearedClassWhileItsOldRemovalIsBlocked() = runBlocking {
        val old = File(root, "before").apply { mkdirs() }
        val preferences = AppPreferences.Loader { old }.load()
        preferences.timetableSelectedClasses.value = "2_X"
        preferences.flush()
        val saved = File(old, WidgetAppGroup.fileName)
        saved.writeBytes(WidgetAppGroup.encode(widgetSnapshot()))
        val original = WidgetSnapshotPublication<Int>()
        val reading = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val read = async(Dispatchers.IO) {
            original.load(saved) {
                reading.countDown()
                check(resume.await(15, TimeUnit.SECONDS))
                true
            }
        }
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            preferences.timetableSelectedClasses.value = ""
            preferences.flush()
            val removal = async(start = CoroutineStart.UNDISPATCHED) { original.remove { saved } }
            assertFalse(removal.isCompleted)
            old.copyRecursively(directory, overwrite = true)
            val loading = CountDownLatch(1)
            val startup = start(AppPreferences.Loader {
                check(loading.await(10, TimeUnit.SECONDS))
                directory
            })
            val restarted = WidgetSnapshotPublication<Int>()
            val reader = WidgetSnapshotReader(scope, restarted)
            try {
                reader.load(widgetContext)
                assertNull(restarted.shown.value.snapshot)
                assertTrue(widgetFile.isFile)
            } finally {
                loading.countDown()
            }
            val data = checkNotNull(startup.awaitData())
            assertNull(data.state.value.loadedPeriod)
            assertEquals("", data.preferences.timetableSelectedClasses.value)
            assertTrue(reader.load(widgetContext))
            assertNull(restarted.shown.value.snapshot)
            assertFalse(widgetFile.exists())
        } finally {
            resume.countDown()
            read.await()
        }
    }

    @Test fun unreadableSettingsSurviveRetryAndTheWidgetIntentSurvivesRecreation() {
        check(file.mkdir())
        val startup = start()
        val intent = WidgetDestination.intent(targetContext, WidgetKind.schoolEvents)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            compose.await(shows(tr("設定の読み込みまたは保存に失敗しました。端末の空き容量を確認して再試行してください。")))
            assertNull(runBlocking { startup.awaitData() })
            assertTrue(file.isDirectory)
            scenario.recreate()
            check(file.delete())
            file.writeText("""{"setupPresented":true,"eventsSelectedSchoolYear":"2032"}""")
            compose.tap(hasText(tr("再試行")))
            compose.await("events-year")
            compose.await(shows("2032"))
        }
    }

    @Test fun aReadErrorDuringMigrationKeepsTheCurrentSettingsIntact() {
        val original = """{"eventsSelectedSchoolYear":"2032"}"""
        file.writeText(original)
        val legacy = File(directory, "settings.json")
        check(legacy.mkdir())
        val startup = start()
        assertNull(runBlocking { startup.awaitData() })
        assertEquals(original, file.readText())
        check(legacy.delete())
        legacy.writeText("""{"primaryClass":"3_X"}""")
        onMain { startup.retry() }
        val data = runBlocking { checkNotNull(startup.awaitData()) }
        assertEquals("2032", data.preferences.eventsSelectedSchoolYear.value)
        assertEquals("3_X", data.preferences.timetableSelectedClasses.value)
    }

    @Test fun damagedSettingsAreBackedUpBeforeStartingWithDefaults() {
        val database = SchoolDatabase(context)
        database.personal.write("sample", byteArrayOf(7))
        database.close()
        val previousBackup = File(directory, "preferences.json.damaged").apply { writeText("previous") }
        val bytes = byteArrayOf(123, -1)
        file.writeBytes(bytes)
        val startup = start()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.tap(hasText(tr("あとで設定")))
            compose.await("home")
            val data = runBlocking { checkNotNull(startup.awaitData()) }
            assertEquals("", data.preferences.timetableSelectedClasses.value)
            assertArrayEquals(byteArrayOf(7), data.database.personal.read("sample"))
            runBlocking { data.preferences.flush() }
            scenario.recreate()
            compose.await("home")
        }
        assertEquals("previous", previousBackup.readText())
        assertArrayEquals(bytes, directory.listFiles()!!.single { it != previousBackup && it.name.endsWith(".damaged") }.readBytes())
        assertTrue(Json.parseToJsonElement(file.readText()).jsonObject.containsKey("setupPresented"))
    }

    @Test fun damagedLegacySettingsAreBackedUpAndCurrentSettingsStillOpen() {
        file.writeText("""{"setupPresented":true,"eventsSelectedSchoolYear":"2032"}""")
        val legacy = File(directory, "settings.json")
        legacy.writeText("{")
        val startup = start()
        val data = runBlocking { checkNotNull(startup.awaitData()) }
        assertEquals("2032", data.preferences.eventsSelectedSchoolYear.value)
        assertEquals("{", directory.listFiles()!!.single { it.name.endsWith(".damaged") }.readText())
        assertFalse(legacy.exists())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.await("home")
            scenario.recreate()
            compose.await("home")
        }
    }

    @Test fun failedLinkEditsStayPendingUntilTheLatestSettingsAreSaved() {
        file.writeText("""{"setupPresented":true,"eventsSelectedSchoolYear":"2032"}""")
        val startup = start()
        val data = runBlocking { checkNotNull(startup.awaitData()) }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.await("home")
            // Make the settings directory unavailable without disturbing the other app storage.
            val backup = File(root, "backup")
            check(directory.renameTo(backup))
            check(directory.createNewFile())
            onMain { data.links.toggleFavorite("first") }
            compose.await(shows(tr("設定の変更を保存できませんでした。アプリを終了する前に再試行してください。")))
            assertTrue(data.links.preferences.value.isFavorite("first"))
            check(directory.delete())
            check(backup.renameTo(directory))
            compose.tap(hasText(tr("再試行")))
            waitUntil("the retry saves the favorite") { !data.preferences.saveFailed.value }
            onMain {
                data.links.hide("second")
                data.links.setColor("teal", "first")
            }
            runBlocking { data.preferences.flush() }
            val stored = MemoryPreferences(Json.parseToJsonElement(file.readText()).jsonObject)
            assertEquals("2032", stored.string("eventsSelectedSchoolYear").value)
            val links = LinkPreferencesStore(stored).load()
            assertEquals(setOf("first"), links.favoriteIDs)
            assertEquals(setOf("second"), links.hiddenIDs)
            assertEquals("teal", links.colorOverrides["first"])
        }
    }
}
