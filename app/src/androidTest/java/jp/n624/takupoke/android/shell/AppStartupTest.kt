package jp.n624.takupoke.android.shell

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
import jp.n624.takupoke.android.testing.ScriptedNetwork
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.await
import jp.n624.takupoke.android.testing.onMain
import jp.n624.takupoke.android.testing.shows
import jp.n624.takupoke.android.testing.tap
import jp.n624.takupoke.android.testing.targetContext
import jp.n624.takupoke.android.testing.waitUntil
import jp.n624.takupoke.android.widget.WidgetDestination
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.LinkPreferencesStore
import jp.n624.takupoke.core.widget.WidgetKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    private fun start(loader: AppPreferences.Loader = AppPreferences.Loader { directory }) = onMain {
        AppStartup(scope, loader::load) { ApplicationData(context, ScriptedNetwork(), it) }
            .also { application.startup = it }
    }

    @After fun close() {
        onMain {
            scope.cancel()
            if (application.startup !== previous) application.startup.state.value.data?.close()
            application.startup = previous
        }
        root.deleteRecursively()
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

    @Test fun unreadableSettingsSurviveRetryAndTheWidgetIntentSurvivesRecreation() {
        file.writeText("{")
        val startup = start()
        val intent = WidgetDestination.intent(targetContext, WidgetKind.schoolEvents)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            compose.await(shows(tr("設定の読み込みまたは保存に失敗しました。端末の空き容量を確認して再試行してください。")))
            assertNull(runBlocking { startup.awaitData() })
            assertEquals("{", file.readText())
            scenario.recreate()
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

    @Test fun aFailedMigrationKeepsTheLegacyFileUntilRetrySucceeds() {
        val legacy = File(directory, "settings.json")
        legacy.writeText("{")
        val startup = start()
        assertNull(runBlocking { startup.awaitData() })
        assertEquals("{", legacy.readText())
        assertFalse(file.exists())
        legacy.writeText("""{"primaryClass":"3_X"}""")
        onMain { startup.retry() }
        val data = runBlocking { checkNotNull(startup.awaitData()) }
        assertEquals("3_X", data.preferences.timetableSelectedClasses.value)
        assertFalse(legacy.exists())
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
