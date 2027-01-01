package jp.n624.takupoke.android.e2e

import android.accessibilityservice.AccessibilityServiceInfo
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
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
import androidx.compose.ui.test.performSemanticsAction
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
import jp.n624.takupoke.android.testing.ScriptedNetwork
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.TestFile
import jp.n624.takupoke.android.testing.answeringFileChooser
import jp.n624.takupoke.android.testing.await
import jp.n624.takupoke.android.testing.fill
import jp.n624.takupoke.android.testing.onMain
import jp.n624.takupoke.android.testing.openLinks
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
import jp.n624.takupoke.core.countdown.CountdownReminder
import jp.n624.takupoke.core.notifications.ScheduleNotifications
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.widget.WidgetKind
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
        compose.openLinks()
        compose.await(shows("架空リンク1"))
        compose.onNode(hasSetTextAction()).performTextInput("sample1")
        compose.await(shows(tr("検索結果")))
        compose.await(shows("架空リンク1"))
    }

    @Test fun favoriteMenuReflectsTheSavedChoiceAfterRelaunch() {
        val test = testData()
        SampleData.fill(test, documents = false)
        val link = hasText("架空リンク2")
        fun toggle(expected: Boolean, action: String) {
            compose.openLinks()
            val star = hasContentDescription(tr("お気に入り"))
            val row = link and if (expected) star else !star
            compose.await(row, unmerged = false)
            compose.onNode(row).assertIsEnabled().assertIsDisplayed().performSemanticsAction(SemanticsActions.OnLongClick)
            compose.tap(hasText(tr(action)))
            compose.await(link and if (expected) !star else star, unmerged = false)
            compose.onNode(link).assertIsEnabled().assertIsDisplayed()
        }
        LaunchedApp(test).use {
            toggle(true, "お気に入りを解除")
            assertEquals(setOf("sample-5"), test.data.links.preferences.value.preferences.favoriteIDs)
        }
        open.remove(test)
        val restored = test.relaunched().also { open += it }
        launch(restored)
        toggle(false, "お気に入りに追加")
        val saved = restored.data.links.preferences.value.preferences
        assertEquals(SampleData.favoriteLinks.toSet(), saved.favoriteIDs)
        assertEquals(setOf("sample-hidden"), saved.hiddenIDs)
    }

    @Test fun punctuationKeepsTheListAndEqualSearchHitsKeepTheirCategoriesAndOrder() {
        val test = testData()
        SampleData.fill(test, documents = false)
        onMain { listOf("sample-2", "sample-3", "sample-5").forEach(test.data.links::hide) }
        launch(test)
        compose.openLinks()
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
        val replies = test.network as ScriptedNetwork
        replies.offline = true
        onMain { test.data.preferences.setupPresented.value = true }
        launch(test)
        compose.openLinks()
        compose.await(hasText(tr("一覧を取得できませんでした。通信状態を確認して再試行してください。")))
        compose.onNodeWithText("設定の「リンク・名称・授業時刻」から学校アカウントで取得してください。").assertDoesNotExist()
        replies.offline = false
        compose.tap(hasText(tr("再試行")) and isEnabled())
        compose.await(hasText("架空リンク1"))
        compose.onNodeWithText(tr("学校アカウントで取得")).assertDoesNotExist()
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
        compose.openLinks()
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
        compose.openLinks()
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
        compose.onNodeWithText(tr("OneDriveの準備")).assertIsDisplayed()
        compose.await(hasText(tr("ファイル一覧のリンクを取得できませんでした。")))
        compose.onNodeWithText(tr("学校のファイル一覧を開く")).assertDoesNotExist()
        compose.onNodeWithText(tr("再試行")).assertIsEnabled()
        compose.tap(hasText(tr("次へ")))
        compose.await("material-row-timetable")
        checkMaterialChoices()
        compose.onNodeWithText(tr("学校行事を取得")).assertDoesNotExist()
        compose.tap(hasText(tr("次へ")))
        visible("留学生向けの授業も表示")
        compose.tap(hasText(tr("次へ")))
        compose.onNodeWithText(tr("通知")).assertIsDisplayed()
        compose.onNodeWithText(tr("通知をオンにする")).assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText(tr("あとで設定")).assertIsDisplayed()
        compose.tap(hasText(tr("次へ")))
        compose.onNodeWithText("6 / 6").assertIsDisplayed()
        compose.onNodeWithTag("events-year").assertExists()
        compose.onNodeWithTag("events-fetch").performScrollTo().assertIsDisplayed().assert(hasText(tr("学校行事を取得")))
        compose.onNodeWithText(tr("はじめる")).assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText(tr("次へ")).assertDoesNotExist()
        assertFalse(test.data.preferences.notificationsSetupCompleted.value)
        for (step in 5 downTo 1) {
            compose.tap(hasText(tr("戻る")))
            compose.onNodeWithText("$step / 6").assertIsDisplayed()
            when (step) {
                5 -> compose.onNodeWithText(tr("通知をオンにする")).assertIsEnabled()
                4 -> compose.onNodeWithTag("class-primary").assertIsDisplayed()
                3 -> compose.onNodeWithTag("material-row-timetable").assertExists()
                2 -> compose.onNodeWithText(tr("OneDriveの準備")).assertIsDisplayed()
            }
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
        compose.openLinks()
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
        repeat(4) { compose.tap(hasText(tr("次へ"))) }
        compose.onNodeWithText(tr("時間割変更")).assertIsOff()
        compose.onNodeWithText(tr("試験・返却")).assertIsOff()
        compose.onNodeWithText(tr("通知をオンにする")).assertDoesNotExist()
        compose.tap(hasText(tr("次へ")))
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
            "はじめに" to "1. データを取得する",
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

    @Test fun cancellingTheSystemChooserKeepsBothSetupAndSettingsUnselected() {
        val test = testData()
        SampleData.fill(test, documents = false)
        launch(test)
        fun cancel(source: String, title: String) {
            val choose = hasContentDescription(tr("%@のファイルを選ぶ", tr(title)))
            val row = hasTestTag("material-row-$source") and choose
            compose.await(row and isEnabled(), unmerged = false)
            assertEquals(1, answeringFileChooser(null) { compose.tap(row) })
            compose.onNode(row).assertIsEnabled()
            compose.onNode(hasContentDescription(tr("%@の詳細を見る", tr(title)))).assertDoesNotExist()
            assertNull(test.data.materials.state.value.record(MaterialKind.timetable))
            assertNull(test.data.materials.state.value.record(MaterialKind.changes))
        }
        compose.tap("tab-settings")
        compose.tap(hasText(tr("時間割ファイル")))
        cancel("timetable", "通常時間割")
        compose.tap(hasContentDescription(tr("戻る")))
        compose.tap(hasText(tr("初期設定")))
        compose.tap(hasText(tr("次へ")))
        compose.tap(hasText(tr("次へ")))
        cancel("changes", "時間割変更")
        compose.onNode(hasText("3 / 6")).assertExists()
    }

    @Test fun artElectiveAppearsOnlyForTheFirstYearDuringSetup() {
        val test = testData()
        launch(test)
        compose.await(hasText(tr("データを取得")))
        compose.tap(hasText(tr("次へ")))
        compose.onNodeWithText(tr("OneDriveの準備")).assertIsDisplayed()
        compose.tap(hasText(tr("次へ")))
        compose.await("material-row-timetable")
        compose.tap(hasText(tr("次へ")))
        compose.await("class-primary")
        val row = compose.onNodeWithTag("art-elective")
        row.assertDoesNotExist()
        val selection = test.data.preferences.timetableSelectedClasses
        onMain { selection.value = "AI_1" }
        row.assertDoesNotExist()
        onMain { selection.value = "1_IT" }
        row.performScrollTo().assertIsDisplayed()
        val toggle = compose.onNodeWithTag("class-international").fetchSemanticsNode()
        assertTrue(row.fetchSemanticsNode().positionInRoot.y >= toggle.positionInRoot.y + toggle.size.height)
        visible("選ぶと、ほかの選択科目だけの授業・試験・返却・変更を表示しません。未選択ではすべて表示します。")
        compose.tap("art-elective")
        compose.tap(hasText(tr("書道")))
        assertEquals("書道", test.data.preferences.timetableArtElective.value)
        onMain { selection.value = "2_IT" }
        row.assertDoesNotExist()
        onMain { selection.value = "1_1" }
        compose.await(hasText(tr("芸術の選択科目")) and hasText(tr("書道")), unmerged = false)
    }

    @Test fun artElectiveSurvivesTheSchoolDataPeriodSwitch() {
        val first = testData()
        SampleData.fill(first)
        onMain { first.data.preferences.timetableArtElective.value = "音楽" }
        File(first.context.noBackupFilesDir, "school-data-period.json").writeText(
            Json.encodeToString(SchoolDataPeriod.serializer(), SchoolDataPeriod(SampleData.today.minusMonths(6))),
        )
        open.remove(first)
        val restored = first.relaunched().also { open += it }
        launch(restored)
        compose.await(shows(tr("保存データを削除しました")))
        assertEquals("音楽", restored.data.preferences.timetableArtElective.value)
    }

    @Test fun artElectiveCanBeChosenAndClearedAcrossRelaunch() {
        val test = testData()
        SampleData.fill(test, documents = false)
        onMain { test.data.preferences.timetableSelectedClasses.value = "1_IT" }
        fun openClass(choice: String) {
            compose.tap("tab-settings")
            compose.tap(hasText(tr("クラス")) and hasText("1-IT"))
            compose.await(hasText(tr("芸術の選択科目")) and hasText(tr(choice)), unmerged = false)
        }
        LaunchedApp(test).use {
            openClass("未選択")
            compose.tap("art-elective")
            compose.await(hasText(tr("音楽")))
            compose.await(hasText(tr("書道")))
            compose.tap(hasText(tr("美術")))
            compose.await(hasText(tr("芸術の選択科目")) and hasText(tr("美術")), unmerged = false)
            assertEquals("美術", test.data.preferences.timetableArtElective.value)
        }
        open.remove(test)
        val restored = test.relaunched().also { open += it }
        launch(restored)
        openClass("美術")
        compose.tap("art-elective")
        compose.tap(hasText(tr("未選択")))
        compose.await(hasText(tr("芸術の選択科目")) and hasText(tr("未選択")), unmerged = false)
        assertEquals("", restored.data.preferences.timetableArtElective.value)
    }

    @Test fun settingsClassIsSharedWithTheTimetableAndSurvivesRelaunch() {
        val test = testData()
        SampleData.fill(test, documents = false)
        LaunchedApp(test).use {
            compose.tap("tab-settings")
            compose.tap(hasText(tr("クラス")))
            compose.tap(hasText(tr("クラス")) and androidx.compose.ui.test.hasClickAction())
            compose.onNode(hasText("4-IT")).performScrollTo().performClick()
            compose.onNodeWithTag("class-international").assertIsEnabled()
            compose.tap(hasContentDescription(tr("戻る")))
            compose.tap("tab-timetable")
            compose.await(hasTestTag("timetable-class-selection") and hasText("4-IT"), unmerged = false)
            assertEquals("4_IT", test.data.preferences.timetableSelectedClasses.value)
        }
        open.remove(test)
        val restored = test.relaunched().also { open += it }
        launch(restored)
        compose.tap("tab-settings")
        compose.await(hasText(tr("クラス")) and hasText("4-IT"), unmerged = false)
        assertEquals("4_IT", restored.data.preferences.timetableSelectedClasses.value)
    }

    @Test fun countdownNotificationShowsTheCurrentTargetOrTheRemainingListAfterDeletion() {
        val test = testData()
        SampleData.fill(test, documents = false)
        val data = test.data
        val target = data.countdown.state.value.cards.single { it.title == "架空の提出日" }
        val notice = ScheduleNotifications.CountdownDestination(target.noticeTarget)
        launch(test)
        compose.tap("tab-settings")
        onMain { data.notifications.openedCountdown.value = notice }
        compose.await(hasText(tr("予定の詳細")))
        compose.onNodeWithTag("tab-home").assertIsSelected()
        compose.onNode(hasText("架空の提出日")).assertExists()
        compose.onNodeWithTag("countdown-list-card").assertDoesNotExist()
        compose.tap(hasContentDescription(tr("戻る")))
        runBlocking { check(data.countdown.delete(target.id)) }
        compose.tap("tab-settings")
        onMain { data.notifications.openedCountdown.value = notice }
        compose.await(hasText(tr("通知の対象は変更または削除されています。現在の予定を表示しています。")))
        compose.onNodeWithTag("tab-home").assertIsSelected()
        compose.onNode(hasText("架空の提出日")).assertDoesNotExist()
        compose.onNode(hasText("架空の発表週間") and hasTestTag("countdown-list-card")).assertExists()
        compose.onNodeWithTag("countdown-delete").assertDoesNotExist()
    }

    @Test fun notificationSwitchFollowsTheSystemPermission() {
        val test = testData()
        onMain { test.data.preferences.setupPresented.value = true }
        launch(test)
        compose.tap("tab-settings")
        compose.tap(hasText(tr("通知")))
        val changes = compose.onNode(hasText(tr("時間割変更")))
        val exams = compose.onNode(hasText(tr("試験・返却")))
        changes.assertIsOff()
        exams.assertIsOff()
        val center = test.data.notificationCenter
        if (Build.VERSION.SDK_INT < 33) {
            changes.performClick()
            compose.waitUntil(10_000) { test.data.notifications.changesEnabled.value }
            changes.assertIsOn()
            exams.assertIsOff()
            changes.performClick()
            compose.waitUntil(10_000) { !test.data.notifications.changesEnabled.value }
            changes.assertIsOff()
            assertEquals(false, test.data.notifications.changesEnabled.value)
            return
        }
        assertEquals(false, center.allowed())
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val info = checkNotNull(automation.serviceInfo)
        val flags = info.flags
        try {
            info.flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            automation.serviceInfo = info
            var deny: AccessibilityNodeInfo? = null
            changes.performClick()
            compose.waitUntil(10_000) {
                val root = automation.rootInActiveWindow ?: return@waitUntil false
                // The resources keep this package also where the controller itself has another name.
                deny = listOf(root.packageName, "com.android.permissioncontroller").distinct()
                    .flatMap { root.findAccessibilityNodeInfosByViewId("$it:id/permission_deny_button") }.firstOrNull()
                // The dialog is reported before it is drawn.
                deny?.let { it.isVisibleToUser && it.isEnabled && it.isClickable } == true
            }
            val button = checkNotNull(deny)
            assertTrue(button.isVisibleToUser && button.isEnabled && button.isClickable)
            assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        } finally {
            info.flags = flags
            automation.serviceInfo = info
        }
        compose.await(hasText(tr("端末で通知が許可されていません。")))
        changes.assertIsOff().assertIsEnabled()
        exams.assertIsOff().assertIsEnabled()
        compose.onNode(hasText(tr("端末の通知設定を開く"))).performScrollTo().assertIsEnabled()
        assertEquals(false, center.allowed())
        assertEquals(false, test.data.notifications.changesEnabled.value)
        assertEquals(false, test.data.notifications.specialsEnabled.value)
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

    private fun confirm(title: String, action: String) {
        compose.await(hasText(tr(title)) and hasAnyAncestor(isDialog()))
        val button = hasText(tr(action)) and hasAnyAncestor(isDialog())
        compose.onNode(button).assertIsEnabled()
        compose.tap(button)
    }

    /** Fail only the selected write in the isolated test database. */
    private fun rejectingCountdownWrites(test: TestData, block: () -> Unit) {
        val path = File(test.context.noBackupFilesDir, "personal.sqlite")
        SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
            database.execSQL(
                "CREATE TRIGGER reject_countdown BEFORE INSERT ON document WHEN NEW.key = 'countdown/library' " +
                    "BEGIN SELECT RAISE(ABORT, 'fictional storage failure'); END",
            )
            try {
                block()
            } finally {
                database.execSQL("DROP TRIGGER reject_countdown")
            }
        }
    }

    @Test fun failedCountdownDeletionKeepsTheDetailAndRetryRemovesOnlyTheSelectedEvent() {
        val test = testData()
        SampleData.fill(test, documents = false)
        val before = test.data.countdown.state.value.library
        val saved = test.data.database.personal.read("countdown/library")
        val target = hasTestTag("countdown-home-card") and hasText("架空の提出日")
        val other = hasTestTag("countdown-home-card") and hasText("架空の発表週間")
        fun delete() {
            compose.tap("countdown-delete")
            confirm("この予定を削除しますか？", "削除")
        }
        LaunchedApp(test).use {
            compose.tap(target)
            rejectingCountdownWrites(test) {
                delete()
                compose.await(hasText(tr("予定を削除できませんでした。前の設定を保持しています。")))
                compose.onNodeWithTag("countdown-delete").assertIsEnabled()
                assertEquals(before, test.data.countdown.state.value.library)
                assertArrayEquals(saved, test.data.database.personal.read("countdown/library"))
            }
            delete()
            compose.await(other, unmerged = false)
            compose.onNode(target).assertDoesNotExist()
            compose.onNodeWithTag("countdown-delete").assertDoesNotExist()
        }
        open.remove(test)
        val restored = test.relaunched().also { open += it }
        launch(restored)
        compose.await(other, unmerged = false)
        compose.onNode(target).assertDoesNotExist()
        assertEquals(before.copy(registrations = before.registrations.drop(1)), restored.data.countdown.state.value.library)
    }

    @Test fun corruptCountdownRecoveryIsConfirmedAtomicAndAllowsNewRegistrations() {
        val test = testData()
        val original = "{broken".encodeToByteArray()
        val storage = test.data.database.personal
        storage.write("countdown/library", original)
        onMain { test.data.preferences.setupPresented.value = true }
        val reset = hasText(tr("元のファイルを保全して初期化"))
        fun unchanged() {
            assertArrayEquals(original, storage.read("countdown/library"))
            assertEquals(emptyList<String>(), storage.keys("countdown/recovery/"))
            compose.onNodeWithTag("countdown-add").assertIsNotEnabled()
            compose.onNodeWithTag("countdown-automatic").assertDoesNotExist()
        }
        LaunchedApp(test).use {
            compose.tap("tab-settings")
            compose.tap("countdown-settings")
            val warning = hasText(tr("保存したカウントダウンを読み込めません。端末内の登録は保持しています。"))
            compose.await(warning)
            unchanged()
            compose.tap(hasText(tr("読み込みを再試行")))
            compose.onNode(warning).assertExists()
            unchanged()
            compose.tap(hasText(tr("予約済み通知を取り消す")))
            confirm("予約済み通知を取り消しますか？", "通知を取り消す")
            compose.await(hasText(tr("予約済みのカウントダウン通知を取り消しました。元のファイルは保持しています。")))
            unchanged()
            compose.tap(reset)
            compose.tap(hasText(tr("キャンセル")) and hasAnyAncestor(isDialog()))
            unchanged()
            rejectingCountdownWrites(test) {
                compose.tap(reset)
                confirm("カウントダウンを初期化しますか？", "初期化")
                compose.await(hasText(tr("初期化できませんでした。元のファイルを保持しています。")))
                unchanged()
            }
            compose.tap(reset)
            confirm("カウントダウンを初期化しますか？", "初期化")
            compose.await("countdown-automatic")
            compose.onNode(reset).assertDoesNotExist()
            compose.onNodeWithTag("countdown-add").assertIsEnabled()
            assertArrayEquals(original, storage.read(storage.keys("countdown/recovery/").single()))
            compose.tap("countdown-add")
            compose.tap(hasText(tr("自分で入力")))
            compose.onNodeWithTag("countdown-save").assertIsNotEnabled()
            compose.onNodeWithTag("countdown-name").performTextReplacement("架空の新規予定")
            compose.tap("countdown-save")
            compose.await(hasTestTag("countdown-list-card") and hasText("架空の新規予定"), unmerged = false)
        }
        open.remove(test)
        val restored = test.relaunched().also { open += it }
        launch(restored)
        compose.await(hasTestTag("countdown-home-card") and hasText("架空の新規予定"), unmerged = false)
        val personal = restored.data.database.personal
        assertArrayEquals(original, personal.read(personal.keys("countdown/recovery/").single()))
        assertEquals(listOf("架空の新規予定"), restored.data.countdown.state.value.cards.map { it.title })
    }

    @Test fun bothReminderEditorsRejectDuplicatesAndPersistBoundaryDays() {
        val test = testData()
        SampleData.fill(test, documents = false)
        val model = test.data.countdown
        val original = model.state.value.library
        val automatic = original.automatic
        val personal = original.registrations.first()
        runBlocking {
            check(model.save(automatic.copy(enabled = true, preferences = automatic.preferences.copy(notifications = true)), original))
            check(model.save(personal.copy(preferences = personal.preferences.copy(notifications = true)), personal))
        }
        val before = model.state.value.library
        val save = compose.onNodeWithTag("countdown-save")
        val first = compose.onNodeWithTag("countdown-reminder-days-0")
        fun checkDay(value: String) {
            compose.await("countdown-reminder-days-0")
            first.performScrollTo().assertIsDisplayed().assertIsEnabled()
            assertEquals(value, first.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        }
        fun enter(value: String) {
            first.performTextReplacement(value)
            checkDay(value)
        }
        LaunchedApp(test).use {
            compose.tap("tab-settings")
            compose.tap("countdown-settings")
            compose.tap("countdown-automatic")
            checkDay("7")
            enter("1")
            save.assertIsNotEnabled()
            compose.onNode(hasText(tr("通知の日数・時刻を確認し、同じ条件は一つにしてください。"))).performScrollTo().assertIsDisplayed()
            for (invalid in listOf("", "365001")) {
                enter(invalid)
                save.assertIsNotEnabled()
                assertEquals(before, model.state.value.library)
            }
            enter("365000")
            save.assertIsEnabled().performClick()
            compose.tap("countdown-automatic")
            checkDay("365000")
            compose.tap(hasContentDescription(tr("戻る")))
            compose.tap(hasTestTag("countdown-list-card") and hasText("架空の提出日"))
            compose.tap(shows(tr("編集")))
            checkDay("7")
            enter("")
            save.assertIsNotEnabled()
            enter("0")
            save.assertIsEnabled().performClick()
            compose.tap(shows(tr("編集")))
            checkDay("0")
            enter("2")
            compose.tap("countdown-delete-reminder-0")
            checkDay("1")
            compose.onNodeWithTag("countdown-reminder-days-1").assertDoesNotExist()
            save.assertIsEnabled().performClick()
            compose.await(hasText(tr("予定の詳細")))
        }
        open.remove(test)
        val restored = test.relaunched().also { open += it }
        launch(restored)
        compose.tap("tab-settings")
        compose.tap("countdown-settings")
        compose.await("countdown-automatic")
        val after = restored.data.countdown.state.value.library
        val remaining = CountdownReminder(1, 20, 0)
        assertEquals(listOf(CountdownReminder(365000, 20, 0), remaining), after.automatic.preferences.reminders)
        assertEquals(before.registrations.map {
            if (it.id == personal.id) it.copy(preferences = it.preferences.copy(reminders = listOf(remaining))) else it
        }, after.registrations)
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
        for ((tab, ready) in listOf("study" to "study-syllabus", "links" to null, "timetable" to "timetable-week-grid", "settings" to "countdown-settings", "home" to "home")) {
            if (tab == "links") compose.openLinks() else compose.tap("tab-$tab")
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
