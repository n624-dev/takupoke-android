package jp.n624.takupoke.android.e2e

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.Instant
import java.util.UUID
import jp.n624.takupoke.android.changes.ChangeEditorHolder
import jp.n624.takupoke.android.shell.Navigator
import jp.n624.takupoke.android.testing.LaunchedApp
import jp.n624.takupoke.android.testing.SampleData
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.TestFile
import jp.n624.takupoke.android.testing.answeringFileChooser
import jp.n624.takupoke.android.testing.await
import jp.n624.takupoke.android.testing.fill
import jp.n624.takupoke.android.testing.onMain
import jp.n624.takupoke.android.testing.scrollList
import jp.n624.takupoke.android.testing.shows
import jp.n624.takupoke.android.testing.tap
import jp.n624.takupoke.android.testing.targetContext
import jp.n624.takupoke.android.testing.waitUntil
import jp.n624.takupoke.android.widget.WidgetDestination
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.MainColor
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.notifications.ScheduleNotifications
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.widget.WidgetKind
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Whole flows through the real activity, with made-up data and no network. Expected texts come from
 * `tr` at the time of the check, so they follow the language of the device.
 */
class AppFlowTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val open = mutableListOf<AutoCloseable>()

    @After fun closeAll() {
        open.asReversed().forEach { it.close() }
        open.clear()
    }

    private fun testData() = TestData(SampleData.network()).also { open += it }
    private fun launch(test: TestData, destination: WidgetKind? = null) =
        LaunchedApp(test, destination?.let { WidgetDestination.intent(targetContext, it) }).also { open += it }

    @Test fun linkNamedStatusAppearsInTheListAndSearch() {
        val test = testData()
        SampleData.fill(test, documents = false)
        launch(test)
        compose.tap("tab-links")
        compose.await(shows("架空リンク1"))
        compose.onNode(hasSetTextAction()).performTextInput("sample1")
        compose.await(shows(tr("検索結果")))
        compose.await(shows("架空リンク1"))
    }

    @Test fun punctuationKeepsTheListAndEqualSearchHitsKeepTheirCategoriesAndOrder() {
        val test = testData()
        SampleData.fill(test, documents = false)
        onMain { listOf("sample-2", "sample-3", "sample-5").forEach(test.data.links::hide) }
        launch(test)
        compose.tap("tab-links")
        compose.await(hasText("架空リンク1"))
        val field = compose.onNode(hasSetTextAction())
        field.performTextReplacement("!")
        compose.onNodeWithText(tr("検索結果")).assertDoesNotExist()
        compose.onNodeWithText("架空の学習").assertIsDisplayed()
        compose.onNodeWithText("架空リンク1").assertIsDisplayed()
        field.performTextReplacement("sample")
        compose.await(hasText(tr("検索結果")))
        val first = hasText("架空リンク1") and hasText("架空の学習")
        val second = hasText("架空リンク4") and hasText("架空の生活")
        compose.await(first, unmerged = false)
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(second)
        val a = compose.onNode(first).assertIsDisplayed().fetchSemanticsNode().positionInRoot
        val b = compose.onNode(second).assertIsDisplayed().fetchSemanticsNode().positionInRoot
        assertTrue(a.y < b.y || (a.y == b.y && a.x < b.x))
    }

    @Test fun emptyLinksOfferAcquisitionAndExplainHiddenLinks() {
        val test = testData()
        onMain { test.data.preferences.setupPresented.value = true }
        launch(test)
        compose.tap("tab-links")
        compose.await(hasText(tr("一覧はまだ取得されていません。")))
        compose.onNodeWithText("設定の「リンク・名称・授業時刻」から学校アカウントで取得してください。").assertDoesNotExist()
        compose.tap(hasText(tr("リンク一覧を取得")))
        compose.await(hasText(tr("学校アカウントで取得")))
        compose.tap(hasContentDescription(tr("戻る")))
        compose.tap(hasContentDescription(tr("非表示のリンク")))
        compose.onNodeWithText(tr("非表示のリンクはありません。")).assertIsDisplayed()
        compose.onNodeWithText(tr("再表示")).assertDoesNotExist()
    }

    @Test fun favouritesOnHomeAndInTheListShareEditingActions() {
        val test = testData()
        SampleData.fill(test, documents = false)
        val links = test.data.links
        val id = "sample-5"
        val label = "架空リンク5"
        fun preferences() = links.preferences.value.preferences
        onMain {
            links.toggleFavorite(id)
            listOf("status", "sample-2", "sample-3", "sample-4").forEach(links::hide)
        }
        launch(test)
        compose.tap("tab-links")
        compose.await(hasText(label))
        fun menu(favorite: Boolean) {
            compose.onNodeWithText(label).performScrollTo().performTouchInput { longClick() }
            visible(if (favorite) "お気に入りを解除" else "お気に入りに追加")
            visible("デフォルトのブラウザで開く")
            visible("非表示")
            visible("色を変更")
        }
        menu(false)
        compose.tap(hasText(tr("お気に入りに追加")))
        assertEquals(SampleData.favoriteLinks.toSet(), preferences().favoriteIDs)
        menu(true)
        compose.tap(hasText(tr("色を変更")))
        compose.tap(hasText(tr("スカイ")))
        assertEquals(mapOf(id to "sky"), preferences().colorOverrides)
        compose.tap("tab-home")
        menu(true)
        compose.tap(hasText(tr("色を変更")))
        compose.tap(hasText(tr("既定色に戻す")))
        assertEquals(emptyMap<String, String>(), preferences().colorOverrides)
        menu(true)
        compose.tap(hasText(tr("お気に入りを解除")))
        assertEquals(SampleData.favoriteLinks.toSet() - id, preferences().favoriteIDs)
        compose.onNodeWithText(label).assertDoesNotExist()
        compose.tap("tab-links")
        menu(false)
        compose.tap(hasText(tr("非表示")))
        compose.await(hasText(tr("表示できるリンクがありません。")))
        assertTrue(id in preferences().hiddenIDs)
        onMain { (preferences().hiddenIDs - id).forEach(links::restore) }
        compose.tap(hasContentDescription(tr("非表示のリンク")))
        compose.onNodeWithText(label).assertIsDisplayed()
        compose.tap(hasText(tr("再表示")))
        assertEquals(emptySet<String>(), preferences().hiddenIDs)
        compose.tap(hasContentDescription(tr("戻る")))
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(label))
        compose.onNodeWithText(label).assertIsDisplayed()
    }

    @Test fun publicEventsCanBeDownloadedWhileThePeriodMarkerIsUnreadable() {
        val test = testData()
        val data = test.data
        check(File(test.context.noBackupFilesDir, "school-data-period.json").mkdir())
        onMain { data.enterForeground() }
        waitUntil("private data stays closed") { data.state.value.retentionFailure }
        val events = data.schoolEvents
        onMain { events.loadIfNeeded() }
        waitUntil("public events open") { events.ready }
        val year = SampleData.today.schoolYear
        val request = onMain {
            events.setNetworkReachable(true)
            checkNotNull(events.fetch(year))
        }
        runBlocking { request.join() }
        assertEquals(year, events.saved[year]?.payload?.schoolYear)
        assertNull(data.state.value.loadedPeriod)
        onMain {
            data.enterBackground()
            assertNull(events.fetch(year))
        }
    }

    private fun visible(text: String) = compose.onNodeWithText(tr(text)).performScrollTo().assertIsDisplayed()

    private fun checkMaterialChoices() {
        for (source in Source.entries) {
            val tag = "material-row-${source.rawValue}"
            compose.await(hasTestTag(tag) and isEnabled())
            compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().assertIsEnabled()
                .assert(hasContentDescription(tr("%@のファイルを選ぶ", source.title)))
            compose.onNodeWithText(source.title, useUnmergedTree = true).assertIsDisplayed()
        }
        compose.onNodeWithText(tr("未解析")).assertDoesNotExist()
    }

    @Test fun offlineSetupVisitsEveryPageAndReturnsToSkip() {
        val test = testData()
        launch(test)
        compose.await(hasText(tr("データを取得")), seconds = 15)
        compose.onNodeWithText(tr("データを取得")).assertIsDisplayed()
        compose.onNodeWithText("たくポケへようこそ").assertDoesNotExist()
        compose.tap(hasText(tr("次へ")))
        compose.await("material-row-timetable")
        checkMaterialChoices()
        visible("学校行事を取得")
        compose.tap(hasText(tr("次へ")))
        visible("留学生向けの授業も表示")
        compose.tap(hasText(tr("次へ")))
        compose.onNodeWithText(tr("通知")).assertIsDisplayed()
        compose.onNodeWithText(tr("通知をオンにする")).assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText(tr("あとで設定")).assertIsDisplayed()
        for (step in 3 downTo 1) {
            compose.tap(hasText(tr("戻る")))
            compose.onNodeWithText("$step / 4").assertIsDisplayed()
        }
        compose.onNodeWithText(tr("データを取得")).assertIsDisplayed()
        compose.tap(hasText(tr("あとで設定")))
        compose.await("home")
        compose.onNodeWithTag("tab-home").assertIsSelected()
        compose.onNodeWithText(tr("たくポケ")).assertIsDisplayed()
        visible("今日の予定")
        visible("時間割を見る")
        compose.onNodeWithText("週間時間割を見る").assertDoesNotExist()
        compose.onNodeWithText("設定からクラスと時間割ファイルを選択してください。").assertDoesNotExist()
        compose.tap("tab-links")
        compose.await(hasText(tr("リンクを検索")))
        compose.tap("tab-timetable")
        compose.await("timetable-layer-changes")
        compose.onNodeWithTag("timetable-layer-changes").assertIsSelected()
        compose.tap("tab-settings")
        compose.tap(hasText(tr("時間割ファイル")))
        compose.await("material-row-timetable")
        checkMaterialChoices()
        compose.onAllNodes(hasText(tr("未選択")), useUnmergedTree = true).assertCountEquals(4)
    }

    @Test fun setupAfterNotificationChoiceOffersStart() {
        val test = testData()
        onMain { test.data.preferences.notificationsSetupCompleted.value = true }
        launch(test)
        repeat(3) { compose.tap(hasText(tr("次へ"))) }
        compose.onNodeWithText(tr("はじめる")).assertIsDisplayed().performClick()
        compose.await("home")
    }

    @Test fun classControlsAreOnTheirOwnSettingsPage() {
        val test = testData()
        onMain { test.data.preferences.setupPresented.value = true }
        launch(test)
        compose.tap("tab-settings")
        compose.onNodeWithTag("class-international").assertDoesNotExist()
        compose.onNodeWithText(tr("留学生向けの授業も表示")).assertDoesNotExist()
        compose.tap(hasText(tr("クラス")) and hasText(tr("未選択")))
        visible("クラスを選択")
        visible("追加クラス（1年生のみ・任意）")
        visible("追加なし")
        visible("留学生向けの授業も表示")
        compose.onNodeWithText("留学生向け授業を表示").assertDoesNotExist()
        compose.tap(hasText(tr("クラスを選択")))
        compose.tap(hasText("1-1"))
        assertEquals("1_1", test.data.preferences.timetableSelectedClasses.value)
    }

    @Test fun settingsRemoveTheColorOverrideAndChangeLinkOpening() {
        val test = testData()
        val preferences = test.data.preferences
        onMain {
            preferences.setupPresented.value = true
            preferences.mainColor.value = MainColor.blue.rawValue
        }
        launch(test)
        compose.tap("tab-settings")
        visible("メインカラー")
        compose.tap(hasText(tr("青")))
        compose.tap(hasText(tr("デフォルト")))
        assertNull(preferences.mainColor.value)
        assertFalse(preferences.mainColor.isSet)
        visible("デフォルト").performClick()
        compose.tap(hasText(tr("紫")))
        assertEquals(MainColor.purple.rawValue, preferences.mainColor.value)
        visible("リンクの開き方")
        compose.tap(hasText(tr("アプリ内で開く")))
        compose.tap(hasText(tr("デフォルトのブラウザ")))
        assertEquals("external", preferences.linkOpeningMode.value)
        visible("デフォルトのブラウザ")
        compose.onNodeWithText("リンクをアプリ内で開く").assertDoesNotExist()
    }

    @Test fun eachHelpTopicOpensItsOwnPageAndReturnsToTheList() {
        val test = testData()
        onMain { test.data.preferences.setupPresented.value = true }
        launch(test)
        compose.tap("tab-settings")
        compose.tap(hasText(tr("使い方")))
        val topics = listOf(
            "はじめに" to "1. OneDriveを準備する",
            "時間割を見る" to "今日の予定",
            "リンクを使う" to "リンクを開く",
            "更新と通知" to "ファイルと学校行事",
            "困ったとき" to "ファイルが更新されない",
        )
        for ((topic, heading) in topics) {
            visible(topic).performClick()
            visible(heading)
            compose.onNodeWithText(tr(topic)).assertIsDisplayed()
            compose.onNodeWithText(tr(if (topic == "更新と通知") "困ったとき" else "更新と通知")).assertDoesNotExist()
            compose.tap(hasContentDescription(tr("戻る")))
            visible("更新と通知")
        }
    }

    @Test fun firstLaunchOffersTheSetupOnce() {
        val test = testData()
        launch(test)
        compose.tap(shows(tr("あとで設定")))
        compose.await("home")
        waitUntil("the offer is remembered") { test.data.preferences.setupPresented.value }
    }

    @Test fun chosenDocumentsAppearOnHomeAndInTheTimetable() {
        val test = testData()
        SampleData.fill(test, documents = false)
        launch(test)
        compose.tap("tab-settings")
        compose.tap(shows(tr("時間割ファイル")))
        choose("timetable", TestFile("timetable.pdf", SampleData.timetablePdf())) {
            test.data.materials.state.value.record(MaterialKind.timetable) != null
        }
        choose("changes", TestFile("changes.xlsx", SampleData.changesXlsx())) {
            test.data.materials.state.value.record(MaterialKind.changes) != null
        }
        choose("exam", TestFile("exam.pdf", SampleData.examPdf())) {
            SpecialScheduleKind.exam in test.data.specialSchedules.state.value.records
        }
        choose("examReturn", TestFile("return.pdf", SampleData.returnPdf())) {
            SpecialScheduleKind.examReturn in test.data.specialSchedules.state.value.records
        }

        compose.tap("tab-home")
        compose.await("home-lesson-row")
        compose.await(shows("架空"))
        compose.tap("tab-timetable")
        compose.await("timetable-week-grid")
        compose.await(hasTestTag("timetable-card-${SampleData.monday.iso8601}-1"))
    }

    private fun choose(row: String, file: TestFile, read: () -> Boolean) {
        val opened = answeringFileChooser(file) {
            compose.tap("material-row-$row")
            waitUntil("$row is read", seconds = 30) {
                read() && !test().materials.state.value.busy && !test().specialSchedules.state.value.busy
            }
        }
        assertEquals(1, opened)
    }

    private fun test() = open.filterIsInstance<TestData>().first().data

    @Test fun aBrokenFileKeepsTheLastResultAndShowsTheFailure() {
        val test = testData()
        SampleData.fill(test)
        val materials = test.data.materials
        val before = materials.state.value.record(MaterialKind.timetable)?.digest
        TestFile("timetable.pdf", "架空の壊れたファイル".encodeToByteArray())
        onMain { materials.refresh(MaterialKind.timetable) }
        waitUntil("the failure is reported", seconds = 30) { materials.state.value.let { !it.busy && it.failed } }
        assertEquals(before, materials.state.value.record(MaterialKind.timetable)?.digest)
        val message = checkNotNull(materials.state.value.message)

        launch(test)
        compose.tap("tab-timetable")
        compose.await(hasTestTag("timetable-card-${SampleData.monday.iso8601}-1"))
        compose.tap("tab-settings")
        compose.tap(shows(tr("時間割ファイル")))
        compose.await(shows(message))
    }

    @Test fun theChangeListOpensTheDetailOfALesson() {
        val test = testData()
        SampleData.fill(test)
        launch(test)
        compose.tap("tab-timetable")
        compose.await("timetable-week-grid")
        // All days, because the made-up changes are in the middle of the week.
        compose.scrollList("timetable-list", hasTestTag("change-range-all"))
        compose.tap("change-range-all")
        compose.scrollList("timetable-list", hasTestTag("change-list-row"))
        compose.tap("change-list-row")
        compose.await("timetable-detail")
        compose.tap("timetable-detail-close")
        compose.scrollList("timetable-list", hasTestTag("timetable-week-grid"))
        compose.tap("timetable-card-${SampleData.monday.iso8601}-1")
        compose.await("timetable-detail")
        compose.await(shows(SampleData.subject(1)))
    }

    @Test fun aNewHalfYearDeletesSchoolDataAndKeepsSettings() {
        val first = testData()
        SampleData.fill(first)
        val color = MainColor.entries.last().rawValue
        onMain { first.data.preferences.mainColor.value = color }
        // As if the saved data came from the half year before.
        File(first.context.noBackupFilesDir, "school-data-period.json").writeText(
            Json.encodeToString(SchoolDataPeriod.serializer(), SchoolDataPeriod(SampleData.today.minusMonths(6))),
        )
        open.remove(first)
        val second = first.relaunched().also { open += it }
        launch(second)

        compose.await(shows(tr("保存データを削除しました")))
        compose.tap(shows(tr("あとで")))
        val data = second.data
        waitUntil("the documents are read again") {
            data.materials.state.value.ready && data.specialSchedules.state.value.ready
        }
        assertNull(data.materials.state.value.record(MaterialKind.timetable))
        assertNull(data.materials.state.value.record(MaterialKind.changes))
        assertEquals(0, data.specialSchedules.state.value.records.size)
        assertEquals(color, data.preferences.mainColor.value)
        assertEquals(SampleData.mainClass, data.preferences.timetableSelectedClasses.value)
        // Public events are not school data.
        waitUntil("the events stay") { SampleData.today.schoolYear in data.schoolEvents.state.value.saved }
    }

    @Test fun aHalfYearSwitchClearsOpenAndBackgroundScreensInTheSameActivity() {
        val test = testData()
        SampleData.fill(test)
        launch(test)
        compose.tap("tab-timetable")
        compose.await("timetable-week-calendar")
        val previous = compose.onAllNodes(hasTestTag("timetable-week-previous")).fetchSemanticsNodes().isNotEmpty()
        compose.tap(if (previous) "timetable-week-previous" else "timetable-week-next")
        compose.tap("timetable-class-selection")
        compose.await("class-primary")
        compose.tap("tab-settings")
        compose.tap(shows(tr("時間割ファイル")))
        compose.tap("material-row-timetable")
        val lesson = shows(SampleData.subject(1))
        compose.scrollList("detail-list", lesson)
        compose.tap(lesson)
        compose.await(shows(tr("授業詳細")))

        File(test.context.noBackupFilesDir, "school-data-period.json").writeText(
            Json.encodeToString(SchoolDataPeriod.serializer(), SchoolDataPeriod(SampleData.today.minusMonths(6))),
        )
        onMain { test.data.enterForeground() }
        compose.await(shows(tr("保存データを削除しました")))
        compose.tap(shows(tr("あとで")))
        compose.await("countdown-settings")
        compose.onNode(shows(tr("授業詳細"))).assertDoesNotExist()
        compose.tap("tab-timetable")
        compose.await("timetable-class-selection")
        compose.scrollList("timetable-list", hasTestTag("timetable-week-grid"))
        compose.onNodeWithTag("timetable-day-${SampleData.monday.iso8601}").assertExists()
    }

    @Test fun anEventsWidgetTapDuringTheSwitchAfterAnOrdinaryLaunch() {
        val test = testData()
        SampleData.fill(test, documents = false)
        val app = launch(test)
        compose.await("home")
        waitUntil("the activity verifies the first period") { test.data.state.value.foregroundPeriodVerified }
        File(test.context.noBackupFilesDir, "school-data-period.json").writeText(
            Json.encodeToString(SchoolDataPeriod.serializer(), SchoolDataPeriod(SampleData.today.minusMonths(6))),
        )
        val intent = WidgetDestination.intent(targetContext, WidgetKind.schoolEvents)
        lateinit var restoreLaunchIntent: () -> Unit
        app.scenario.onActivity { activity ->
            val original = activity.intent
            restoreLaunchIntent = { activity.setIntent(original) }
            test.data.enterBackground()
            test.data.enterForeground()
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, intent)
        }
        try {
            compose.await(shows(tr("保存データを削除しました")))
            compose.tap(shows(tr("あとで")))
            compose.await("events-year")
            compose.onNodeWithTag("tab-settings").assertIsSelected()
            compose.tap("tab-home")
        } finally {
            // ActivityScenario identifies the activity by its launch intent on recreation and close.
            onMain(restoreLaunchIntent)
        }
        app.scenario.recreate()
        compose.await("home")
        compose.onNodeWithTag("tab-home").assertIsSelected()
    }

    @Test fun anEventsWidgetTapDuringTheHalfYearSwitchOpensAfterTheNotice() {
        val test = testData()
        SampleData.fill(test, documents = false)
        // The scenario follows the activity by its intent, so the later tap must have the same one.
        val app = launch(test, WidgetKind.schoolEvents)
        compose.await("events-year")
        compose.tap("tab-home")
        compose.await("home")
        waitUntil("the activity verifies the first period") { test.data.state.value.foregroundPeriodVerified }
        File(test.context.noBackupFilesDir, "school-data-period.json").writeText(
            Json.encodeToString(SchoolDataPeriod.serializer(), SchoolDataPeriod(SampleData.today.minusMonths(6))),
        )
        val intent = WidgetDestination.intent(targetContext, WidgetKind.schoolEvents)
        app.scenario.onActivity { activity ->
            test.data.enterBackground()
            test.data.enterForeground()
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, intent)
        }
        compose.await(shows(tr("保存データを削除しました")))
        compose.tap(shows(tr("あとで")))
        compose.await("events-year")
        compose.onNodeWithTag("tab-settings").assertIsSelected()
        compose.tap("tab-home")
        app.scenario.recreate()
        compose.await("home")
        compose.onNodeWithTag("tab-home").assertIsSelected()
    }

    @Test fun widgetsAndNotificationsOpenTheirScreens() {
        val test = testData()
        SampleData.fill(test)
        launch(test, WidgetKind.weekTimetable).also {
            compose.await("timetable-week-grid")
            compose.onNodeWithTag("tab-timetable").assertIsSelected()
            it.close()
            open.remove(it)
        }
        launch(test, WidgetKind.schoolEvents)
        compose.await("events-year")
        compose.onNodeWithTag("tab-settings").assertIsSelected()

        val target = test.data.countdown.state.value.cards.first { it.id != UUID(0, 0) }.noticeTarget
        onMain { test.data.notifications.openedCountdown.value = ScheduleNotifications.CountdownDestination(target) }
        compose.await(shows(tr("予定の詳細")))
        compose.onNodeWithTag("tab-home").assertIsSelected()
    }

    @Test fun recreationKeepsTheOpenScreen() {
        val test = testData()
        SampleData.fill(test)
        val app = launch(test)
        compose.tap("tab-settings")
        compose.tap("countdown-settings")
        compose.await("countdown-add")
        app.scenario.recreate()
        compose.await("countdown-add")
        compose.onNodeWithTag("tab-settings").assertIsSelected()
    }

    @Test fun cancellingTheBackgroundPeriodReadKeepsTheEditorDraft() {
        val test = testData()
        SampleData.fill(test, documents = false)
        launch(test)
        compose.tap("tab-settings")
        compose.tap("countdown-settings")
        compose.tap("countdown-list-card")
        compose.tap(shows(tr("編集")))
        compose.onNodeWithTag("countdown-name").performTextReplacement("架空の下書き")
        interruptBackgroundRead(test)
        compose.await("countdown-name")
        compose.onNode(shows("架空の下書き")).assertExists()
    }

    private fun interruptedWorkbookDraft(): TestData {
        val test = testData()
        SampleData.fill(test)
        val app = launch(test)
        compose.tap("tab-settings")
        compose.tap(shows(tr("時間割ファイル")))
        compose.tap("material-row-changes")
        compose.await("detail-list")
        compose.scrollList("detail-list", hasTestTag("change-open-editor"))
        compose.tap(hasTestTag("change-open-editor") and isEnabled())
        compose.await("change-apply")
        val preview = checkNotNull(test.data.materials.state.value.changePreview)
        val all = shows(tr("すべての行"))
        compose.onNode(hasTestTag("detail-list") and hasAnyAncestor(isDialog())).performScrollToNode(all)
        compose.tap(all)
        compose.tap("change-editor-row-2")
        compose.await("change-editor-form-2")
        compose.scrollList("change-editor-form-2", hasTestTag("change-editor-field-0"))
        lateinit var holder: ChangeEditorHolder
        app.scenario.onActivity { holder = ViewModelProvider(it)[ChangeEditorHolder::class.java] }
        val editor = checkNotNull(preview.editor)
        val draft = onMain { holder.draft(preview, editor) }
        compose.onNodeWithTag("change-editor-field-0").performTextReplacement("3")

        // Check the backing edit even while the lazy list has no field on screen.
        interruptBackgroundRead(test) {
            assertSame(preview, test.data.materials.state.value.changePreview)
            assertEquals("3", draft.edit(2).values[0])
        }
        assertSame(preview, test.data.materials.state.value.changePreview)
        // The finished check can add rows above the field and push it out of the lazy list.
        compose.scrollList("change-editor-form-2", hasTestTag("change-editor-field-0"))
        fun assertDraft() {
            val field = hasTestTag("change-editor-field-0")
            compose.onAllNodes(field).assertCountEquals(1)
            assertEquals("3", compose.onNode(field).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        }
        assertDraft()
        compose.await(hasTestTag("change-editor-field-0") and shows("3"))
        assertDraft()
        return test
    }

    @Test fun workbookDraftSurvivesAnInterruptedCheckUntilThePeriodChanges() {
        val test = interruptedWorkbookDraft()
        File(test.context.noBackupFilesDir, "school-data-period.json").writeText(
            Json.encodeToString(SchoolDataPeriod.serializer(), SchoolDataPeriod(SampleData.today.minusMonths(6))),
        )
        onMain { test.data.enterForeground() }
        compose.await(shows(tr("保存データを削除しました")))
        assertNull(test.data.materials.state.value.changePreview)
        compose.onNodeWithTag("change-editor-field-0").assertDoesNotExist()
    }

    @Test fun workbookDraftSurvivesAnInterruptedCheckUntilRetentionFails() {
        val test = interruptedWorkbookDraft()
        val marker = File(test.context.noBackupFilesDir, "school-data-period.json")
        check(marker.delete() && marker.mkdir())
        onMain { test.data.enterForeground() }
        waitUntil("retention closes the workbook") {
            test.data.state.value.retentionFailure && test.data.materials.state.value.changePreview == null
        }
        assertNull(test.data.state.value.loadedPeriod)
        assertNull(test.data.materials.state.value.record(MaterialKind.changes))
        compose.onNodeWithTag("change-editor-field-0").assertDoesNotExist()
    }

    private fun interruptBackgroundRead(test: TestData, checkDraft: () -> Unit = {}) {
        val data = test.data
        // Text set by a test skips the keyboard. Until it is drawn, a connecting keyboard can send the old text back.
        compose.waitForIdle()
        val check = onMain {
            checkDraft()
            data.enterBackground()
            checkDraft()
            // Main cannot resume the dispatched period read before this foreground activation cancels it.
            val job = data.scope.launch { data.refreshInBackground() }
            checkDraft()
            data.enterForeground()
            checkDraft()
            job
        }
        waitUntil("foreground data reopens after cancellation") {
            checkDraft()
            check.isCompleted && data.state.value.let { it.foregroundPeriodVerified && it.readyForCurrentPeriod }
        }
    }

    @Test fun automaticEditorKeepsItsOriginalAcrossTabsAndRotation() {
        val test = testData()
        SampleData.fill(test, documents = false)
        val model = test.data.countdown
        val original = model.state.value.library
        runBlocking { check(model.save(original.automatic.copy(enabled = true), original)) }
        val app = launch(test)
        compose.tap("countdown-all")
        compose.tap("countdown-automatic")
        compose.tap(shows(tr("ホームに表示")))
        compose.tap("tab-settings")
        compose.tap("countdown-settings")
        compose.tap("countdown-automatic")
        compose.tap(shows(tr("自動表示を有効にする")))
        compose.tap("countdown-save")
        compose.await("countdown-automatic")
        app.scenario.recreate()
        compose.tap("tab-home")
        compose.tap("countdown-save")
        compose.await(shows(tr("編集中に試験の自動表示の設定が変更されたため、保存できませんでした。設定を開き直してください。")))
        compose.onNodeWithTag("countdown-save").assertExists()
        assertEquals(original.automatic, model.state.value.library.automatic)
    }

    @Test fun countdownEventPickerUsesTheSameYearsAsTheEventsField() {
        val test = testData()
        SampleData.fill(test, documents = false)
        launch(test)
        compose.tap("tab-settings")
        compose.tap("countdown-settings")
        compose.tap("countdown-add")
        compose.tap(shows(tr("学校行事を選ぶ")))
        val field = compose.onAllNodes(hasSetTextAction())[1]
        field.performTextReplacement("9997")
        val selected = shows(JapaneseDateDisplay.schoolYear(9997))
        compose.await(selected)
        for (text in listOf("+9998", "９９９８", "99 98", "09998", "9999", " ")) {
            field.performTextReplacement(text)
            compose.onNode(selected).assertExists()
        }
        field.performTextReplacement(" 9998 ")
        compose.await(shows(JapaneseDateDisplay.schoolYear(9998)))
    }

    @Test fun failedEventYearOnlyWarnsOnTheMatchingCountdownScreen() {
        val test = testData()
        SampleData.fill(test, documents = false)
        launch(test)
        compose.tap("tab-settings")
        compose.tap("countdown-settings")
        compose.tap("countdown-add")
        compose.tap(shows(tr("学校行事を選ぶ")))
        compose.onAllNodes(hasSetTextAction())[1].performTextReplacement("9997")
        compose.tap(shows(tr("この年度の学校行事を取得")))
        val events = test.data.schoolEvents
        waitUntil("the unserved year fails") { events.failed && !events.busy }
        val warning = shows(checkNotNull(events.message))
        compose.await(warning)
        compose.onAllNodes(hasSetTextAction())[1].performTextReplacement("9998")
        compose.onNode(warning).assertDoesNotExist()
        compose.tap("tab-home")
        compose.tap("countdown-home-card")
        compose.await(shows(tr("予定の詳細")))
        compose.onNode(warning).assertDoesNotExist()
    }

    @Test fun unfinishedReminderStillBlocksSavingAfterTabSwitchAndRotation() {
        val test = testData()
        SampleData.fill(test, documents = false)
        val app = launch(test)
        compose.tap("tab-settings")
        compose.tap("countdown-settings")
        compose.tap("countdown-list-card")
        compose.tap(shows(tr("編集")))
        compose.tap(shows(tr("通知を予約")))
        compose.onNodeWithTag("countdown-reminder-days-0").performTextReplacement("")
        compose.onNodeWithTag("countdown-save").assertIsNotEnabled()
        compose.tap("tab-home")
        compose.tap("tab-settings")
        compose.onNodeWithTag("countdown-save").assertIsNotEnabled()
        app.scenario.recreate()
        compose.await("countdown-save")
        compose.onNodeWithTag("countdown-save").assertIsNotEnabled()
    }

    @Test fun sharedPermissionGrantRefreshesCountdownWithoutResumingTheActivity() {
        val test = testData()
        SampleData.fill(test, documents = false)
        val data = test.data
        val center = data.notificationCenter
        val original = data.countdown.state.value.library.registrations.first()
        val enabled = original.copy(preferences = original.preferences.copy(notifications = true))
        onMain { data.enterBackground() }
        runBlocking { check(data.countdown.save(enabled, original)) }
        try {
            val expected = data.countdown.state.value.notificationStatuses
            // Clear future reservations without changing the device's actual channel settings.
            runBlocking { data.countdown.update(Instant.now().plusSeconds(7 * 86400L)) }
            onMain { center.finishPermissionRequest(false) }
            assertEquals(SchoolDate.today().plusDays(7), data.countdown.state.value.day)
            onMain { center.finishPermissionRequest(true) }
            waitUntil("the grant refreshes the countdown") { data.countdown.state.value.day == SchoolDate.today() }
            assertEquals(expected, data.countdown.state.value.notificationStatuses)
        } finally {
            runBlocking { data.countdown.save(original, enabled) }
        }
    }

    @Test fun delayedCompletionCanOnlyCloseItsOwnEditorAndPicker() {
        val navigator = Navigator()
        navigator.push("picker") {}
        val picker = navigator.top
        navigator.push("edit") {}
        val first = navigator.top
        navigator.pop()
        navigator.popIfCurrent(first?.id, picker?.id)
        assertEquals(picker, navigator.top)
        navigator.push("edit") {}
        val second = navigator.top
        navigator.popIfCurrent(first?.id, picker?.id)
        assertEquals(second, navigator.top)
        navigator.popIfCurrent(second?.id, first?.id)
        assertEquals(picker, navigator.top)
        navigator.push("edit") {}
        navigator.popIfCurrent(navigator.top?.id, picker?.id)
        assertNull(navigator.top)
    }

    @Test fun englishShowsNoJapaneseInterfaceTextOnTheTabs() {
        // Before filling, so that saved messages are English too.
        L10n.language = AppLanguage.ENGLISH
        val test = testData()
        SampleData.fill(test)
        launch(test)
        L10n.language = AppLanguage.ENGLISH
        val left = sortedSetOf<String>()
        for ((tab, ready) in listOf("links" to null, "timetable" to "timetable-week-grid", "settings" to "countdown-settings", "home" to "home")) {
            compose.tap("tab-$tab")
            if (ready != null) compose.await(ready)
            compose.waitForIdle()
            left += japaneseTexts().map { "$tab: $it" }
        }
        assertEquals("", left.joinToString("\n"))
    }

    /** Texts with Japanese characters, without those that hold made-up school data. */
    private fun japaneseTexts(): List<String> {
        val japanese = Regex("[\\u3041-\\u3096\\u30a1-\\u30fa\\u4e00-\\u9fff]")
        val data = setOf("変更", "休講", "補講")
        return compose.onAllNodes(SemanticsMatcher("any node") { true }, useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
                    listOfNotNull(node.config.getOrNull(SemanticsProperties.StateDescription))
            }
            .filter { japanese.containsMatchIn(it) && "架空" !in it && "月曜日授業" !in it && it !in data }
    }
}
