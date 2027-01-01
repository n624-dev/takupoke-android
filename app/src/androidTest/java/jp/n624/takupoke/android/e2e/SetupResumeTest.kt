package jp.n624.takupoke.android.e2e

import androidx.compose.ui.test.*
import androidx.test.espresso.Espresso
import java.io.File
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.android.widget.WidgetDestination
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.widget.WidgetKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class SetupResumeTest : ScreenFlow() {
    private fun step(index: Int) {
        val position = hasText("${index + 1} / 6")
        compose.await(position)
        compose.onNode(position).assertIsDisplayed()
        assertTrue(data.preferences.setupOpen)
        assertEquals(index, data.preferences.setupStep.value)
    }

    /** The decision is an effect of the screen, so the screen has to run once the saved data is loaded. */
    private fun setupDecided() {
        waitUntil("saved data after restart") {
            data.materials.state.value.ready && data.specialSchedules.state.value.ready &&
                data.links.state.value.ready && data.mappings.state.value.ready
        }
        compose.waitForIdle()
    }

    private fun staysClosed() {
        compose.await("home")
        assertFalse(data.preferences.setupOpen)
        reopen()
        launch()
        compose.await("home")
        setupDecided()
        compose.onNodeWithText(tr("あとで設定")).assertDoesNotExist()
        assertTrue(data.preferences.setupPresented.value)
        assertFalse(data.preferences.setupOpen)
    }

    @Test fun setUpLaterEndsSetupOnEveryPage() {
        launch()
        for (last in 0..5) {
            if (last > 0) {
                compose.tap("tab-settings")
                tap("初期設定")
            }
            step(0)
            repeat(last) { tap("次へ") }
            step(last)
            tap("あとで設定")
            compose.onNodeWithText(tr("あとで設定")).assertDoesNotExist()
            assertFalse(data.preferences.setupStep.isSet)
            assertTrue(data.preferences.setupPresented.value)
            if (last > 0) compose.tap("tab-home")
            staysClosed()
        }
    }

    @Test fun savingDataDuringFirstSetupDoesNotEndIt() {
        launch()
        step(0)
        runBlocking { data.links.refresh(force = true) }
        tap("次へ")
        step(1)
        reopen()
        launch()
        step(1)
        waitUntil("saved links") { data.links.state.value.current != null }
        compose.onNodeWithText(tr("OneDriveの準備")).assertIsDisplayed()
        tap("次へ")
        step(2)
        reopen()
        launch()
        step(2)
        compose.await("material-row-timetable")
        tap("あとで設定")
        staysClosed()
    }

    @Test fun settingsSetupSurvivesRotationAndRestartIncludingPageZero() {
        SampleData.fill(test, documents = false)
        LaunchedApp(test).use { app ->
            compose.tap("tab-settings")
            tap("初期設定")
            step(0)
            tap("次へ")
            app.scenario.recreate()
            step(1)
            compose.onNodeWithText(tr("OneDriveの準備")).assertIsDisplayed()
            compose.onNodeWithTag("tab-settings").assertIsSelected()
            tap("戻る")
            step(0)
        }
        reopen()
        launch()
        step(0)
        Espresso.pressBack()
        staysClosed()
    }

    @Test fun finishingResumedSettingsSetupClearsTheStep() {
        onMain {
            data.preferences.setupPresented.value = true
            data.preferences.notificationsSetupCompleted.value = true
        }
        launch()
        compose.tap("tab-settings")
        tap("初期設定")
        repeat(3) { tap("次へ") }
        step(3)
        reopen()
        launch()
        step(3)
        compose.await("class-primary")
        tap("次へ")
        step(4)
        tap("次へ")
        step(5)
        reopen()
        launch()
        step(5)
        compose.await("events-year")
        tap("はじめる")
        staysClosed()
    }

    @Test fun selectingTheSettingsTabAgainLeavesItsSetup() {
        SampleData.fill(test, documents = false)
        launch()
        compose.tap("tab-settings")
        tap("初期設定")
        tap("次へ")
        step(1)
        compose.tap("tab-settings")
        compose.await("settings-school-events")
        compose.tap("tab-home")
        staysClosed()
    }

    @Test fun anotherTabKeepsTheSetupOpenInSettings() {
        SampleData.fill(test, documents = false)
        launch()
        compose.tap("tab-settings")
        tap("初期設定")
        tap("次へ")
        compose.tap("tab-home")
        compose.await("home")
        compose.tap("tab-settings")
        step(1)
        reopen()
        launch()
        step(1)
        tap("あとで設定")
        staysClosed()
    }

    @Test fun widgetWaitsForResumedSetupAcrossRotation() {
        launch()
        tap("次へ")
        step(1)
        reopen()
        LaunchedApp(test, WidgetDestination.intent(targetContext, WidgetKind.schoolEvents)).use { app ->
            step(1)
            app.scenario.recreate()
            step(1)
            compose.onNodeWithTag("events-year").assertDoesNotExist()
            tap("あとで設定")
            compose.await("events-year")
            compose.onNodeWithTag("tab-settings").assertIsSelected()
            assertFalse(data.preferences.setupOpen)
        }
    }

    @Test fun unreadableFilesDoNotHoldTheSetupBack() {
        SampleData.fill(test)
        onMain { data.preferences.openSetup(2) }
        reopen()
        File(File(root, "SchoolMaterials"), "library.json").writeText("broken")
        LaunchedApp(test, WidgetDestination.intent(targetContext, WidgetKind.schoolEvents)).use {
            step(2)
            waitUntil("the files cannot be read") { data.materials.state.value.failed && !data.materials.state.value.busy }
            step(2)
            tap("あとで設定")
            compose.await("events-year")
            assertFalse(data.preferences.setupOpen)
        }
    }

    @Test fun invalidSavedStepStartsSafelyOnTheFirstPage() {
        onMain {
            data.preferences.setupPresented.value = true
            data.preferences.openSetup(Int.MAX_VALUE)
        }
        reopen()
        launch()
        compose.await(hasText("1 / 6"))
        compose.onNodeWithText(tr("データを取得")).assertIsDisplayed()
        tap("次へ")
        step(1)
    }

    @Test fun savedDataAloneDoesNotInviteSetup() {
        SampleData.fill(test, documents = false)
        onMain { data.preferences.setupPresented.clear() }
        reopen()
        launch()
        compose.await("home")
        setupDecided()
        compose.onNodeWithText(tr("あとで設定")).assertDoesNotExist()
        assertTrue(data.preferences.setupPresented.value)
        staysClosed()
    }

    private fun expiredSetup() {
        SampleData.fill(test, documents = false)
        onMain { data.links.setColor("teal", "sample-2") }
        val expired = SchoolDataPeriod(SampleData.today.minusMonths(6))
        onMain { data.preferences.openSetup(2, expired) }
        File(root, "school-data-period.json").writeText(
            Json.encodeToString(SchoolDataPeriod.serializer(), expired),
        )
        reopen()
        replies.offline = true
        launch()
        compose.await(shows(tr("保存データを削除しました")))
        compose.onNodeWithText(tr("あとで設定")).assertDoesNotExist()
        assertFalse(data.preferences.setupOpen)
    }

    @Test fun laterAfterRetentionDiscardsSetup() {
        expiredSetup()
        tap("あとで")
        staysClosed()
    }

    @Test fun setupAfterRetentionStartsAtTheBeginning() {
        expiredSetup()
        tap("設定する")
        step(0)
        assertTrue(data.state.value.readyForCurrentPeriod)
        assertNull(data.links.state.value.current)
        assertNull(data.syllabus.current)
        assertNull(data.syllabusDepartment.state.value.current)
        assertTrue(data.database.school.keys("links/").isEmpty())
        assertTrue(data.database.school.keys("syllabus/").isEmpty())
        assertEquals("teal", data.links.preferences.value.preferences.colorOverrides["sample-2"])
        assertEquals(SampleData.favoriteLinks.toSet(), data.links.preferences.value.preferences.favoriteIDs)
        assertEquals(setOf("sample-hidden"), data.links.preferences.value.preferences.hiddenIDs)
        reopen()
        launch()
        step(0)
    }
}
