package jp.n624.takupoke.android.e2e

import android.content.res.Configuration
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DarkMode
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import java.util.Locale
import jp.n624.takupoke.android.materials.LocalMaterialDocumentPicker
import jp.n624.takupoke.android.settings.LegalDocument
import jp.n624.takupoke.android.settings.OpenSourceLicense
import jp.n624.takupoke.android.shell.AppNavigation
import jp.n624.takupoke.android.shell.ContentView
import jp.n624.takupoke.android.shell.applyAppLanguage
import jp.n624.takupoke.android.testing.AppContent
import jp.n624.takupoke.android.testing.SampleData
import jp.n624.takupoke.android.testing.SampleData.addStatus
import jp.n624.takupoke.android.testing.ScreenSize
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.await
import jp.n624.takupoke.android.testing.fill
import jp.n624.takupoke.android.testing.targetContext
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.SyllabusLinkPolicy
import jp.n624.takupoke.core.status.MonitoredService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SettingsRoutesTest {
    @get:Rule val compose = createComposeRule()
    private val replies = SampleData.network()
    private val test = TestData(replies)
    private val language = L10n.language
    private val region = JapaneseDateDisplay.region
    private val pattern = JapaneseDateDisplay.englishPattern

    @After fun close() {
        test.close()
        L10n.language = language
        JapaneseDateDisplay.region = region
        JapaneseDateDisplay.englishPattern = pattern
    }

    private fun open(locale: Locale, documents: Boolean = false) {
        val configuration = Configuration(targetContext.resources.configuration).apply { setLocale(locale) }
        applyAppLanguage(targetContext.createConfigurationContext(configuration))
        SampleData.fill(test, documents)
        val navigation = AppNavigation()
        compose.setContent {
            AppContent(test.data) {
                CompositionLocalProvider(LocalMaterialDocumentPicker provides {}) { ContentView(navigation) }
            }
        }
        val labels = if (locale.language == "en") listOf("Home", "Links", "Timetable", "Settings")
        else listOf("ホーム", "一覧", "時間割", "設定")
        listOf("home", "links", "timetable", "settings").zip(labels).forEach { (tab, label) ->
            compose.onNodeWithTag("tab-$tab").assertTextEquals(label).assertIsDisplayed()
        }
        if (locale == Locale.FRANCE) {
            val today = SampleData.today
            val weekday = "月火水木金土日"[today.dayOfWeek.value - 1]
            compose.onNode(hasText("${today.monthValue}月${today.dayOfMonth}日（$weekday）")).assertIsDisplayed()
            compose.onNode(hasText("Home")).assertDoesNotExist()
        }
        compose.onNodeWithTag("tab-settings").performClick().assertIsSelected()
    }

    private fun back() = compose.onNode(hasContentDescription(tr("戻る"))).performClick()
    private fun select(key: String) = compose.onNode(hasText(tr(key))).performScrollTo().assertIsDisplayed().performClick()
    private fun heading(key: String) {
        compose.onNode(hasText(tr(key)) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading), useUnmergedTree = true)
            .performScrollTo().assertIsDisplayed()
    }

    @Test fun unsupportedLanguageOpensJapaneseSettingsWithTheSavedClass() {
        open(Locale.FRANCE)
        assertEquals(AppLanguage.JAPANESE, L10n.language)
        select("クラス")
        compose.onNodeWithTag("class-primary").assertIsDisplayed()
        assertEquals("2_CN", test.data.preferences.timetableSelectedClasses.value)
    }

    @OptIn(ExperimentalTestApi::class)
    private fun tabs(locale: Locale, dark: Boolean, scale: Float) {
        val configuration = Configuration(targetContext.resources.configuration).apply { setLocale(locale) }
        applyAppLanguage(targetContext.createConfigurationContext(configuration))
        SampleData.fill(test, documents = false)
        val navigation = AppNavigation()
        val size = mutableStateOf(DpSize(390.dp, 844.dp))
        compose.setContent {
            ScreenSize(size.value) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.DarkMode(dark)) {
                    DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(scale)) {
                        AppContent(test.data) { ContentView(navigation) }
                    }
                }
            }
        }
        val ids = listOf("home", "links", "timetable", "settings")
        val english = locale.language == "en"
        val labels = if (english) listOf("Home", "Links", "Timetable", "Settings") else listOf("ホーム", "一覧", "時間割", "設定")
        for ((index, id) in ids.withIndex()) {
            size.value = DpSize(390.dp, 844.dp)
            compose.onNodeWithTag("tab-$id").performClick()
            for ((w, h) in listOf(390 to 844, 844 to 390, 820 to 1180, 1180 to 820)) {
                size.value = DpSize(w.dp, h.dp)
                val title = if (index > 0) labels[index] else if (english) "Takupoke" else "たくポケ"
                compose.onNode(hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading), useUnmergedTree = true)
                    .assertIsDisplayed()
                compose.onNodeWithTag("tab-$id").assertIsSelected()
                val bounds = ids.zip(labels).map { (tab, label) ->
                    compose.onNodeWithTag("tab-$tab").assertTextEquals(label).assertIsDisplayed().assertIsEnabled()
                        .fetchSemanticsNode().boundsInRoot
                }
                assertTrue(bounds.all { it.width > 0 && it.height > 0 })
                assertTrue(bounds.zipWithNext().all { (a, b) -> a.right <= b.left })
                assertEquals(SampleData.mainClass, test.data.preferences.timetableSelectedClasses.value)
            }
        }
    }

    @Test fun japaneseTabsStayReadableInPortraitAndLandscape() = tabs(Locale.JAPAN, dark = false, scale = 1f)

    @Test fun englishTabsStayReadableInDarkModeWithLargeText() = tabs(Locale.US, dark = true, scale = 1.3f)

    private fun classAndDepartment(locale: Locale) {
        open(locale)
        val english = locale.language == "en"
        val title = if (english) "Class" else "クラス"
        val row = compose.onNode(hasText(title) and hasText("2-CN")).performScrollTo().assertIsEnabled()
        row.performClick()
        compose.onNode(hasText(title) and hasClickAction()).performScrollTo().performClick()
        compose.onNode(hasText("3-IT")).performScrollTo().performClick()
        val international = if (english) "Also Show Lessons for International Students" else "留学生向けの授業も表示"
        compose.onNodeWithTag("class-international").performScrollTo().assertTextEquals(international).assertIsEnabled()
        back()
        compose.onNode(hasText(title) and hasText("3-IT")).performScrollTo().assertIsDisplayed()
        val department = if (english) "Syllabus Department" else "シラバスの学科"
        val none = if (english) "No Department Selected" else "学科を選択しない"
        compose.onNode(hasText(department) and hasText(none)).performScrollTo().assertIsEnabled().performClick()
        compose.onNode(hasText(none) and hasAnyAncestor(isPopup())).assertIsSelected()
        val first = SyllabusLinkPolicy.departments.first()
        compose.onNode(hasText(first.name)).performScrollTo().assertIsDisplayed().performClick()
        compose.onNode(hasText(department) and hasText(first.name)).assertIsDisplayed()
        assertEquals(first.id, test.data.preferences.syllabusDepartmentID.value)
        assertEquals("3_IT", test.data.preferences.timetableSelectedClasses.value)
    }

    @Test fun englishClassAndDepartmentKeepTheOriginalNames() = classAndDepartment(Locale.US)

    @Test fun japaneseClassAndDepartmentKeepTheOriginalNames() = classAndDepartment(Locale.JAPAN)

    @Test fun theWholeDataTitleIsVisibleInSettingsAndOnTheScreen() {
        open(Locale.JAPAN)
        val title = "リンク・シラバス・授業時刻"
        fun checkTitle() {
            val results = mutableListOf<TextLayoutResult>()
            compose.onNode(hasText(title), useUnmergedTree = true).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            assertEquals(title, results.single().layoutInput.text.text)
            assertTrue(!results.single().hasVisualOverflow)
        }
        compose.onNode(hasText(title)).performScrollTo()
        checkTitle()
        select(title)
        checkTitle()
    }

    @Test fun statusLinksToDataDetailsAndRetainsHistoryAfterAFailedRefresh() {
        open(Locale.JAPAN)
        select("利用中のデータ")
        compose.onNodeWithTag("status-data-summary").assertIsDisplayed()
        for ((id, title) in listOf("links" to "リンク一覧", "times" to "授業時刻", "syllabus" to "シラバス")) {
            compose.onNodeWithTag("status-$id").performScrollTo().assertIsEnabled().performClick()
            compose.onNode(hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading), useUnmergedTree = true)
                .assertIsDisplayed()
            back()
        }
        compose.onNodeWithTag("status-mappings").assertDoesNotExist()
        val features = mapOf(
            MonitoredService.api to listOf("events", "links", "timetable-times"),
            MonitoredService.authentication to listOf("database", "oidc"),
        )
        for ((service, ids) in features) {
            compose.onNodeWithTag("status-service-${service.id}").performScrollTo().performClick()
            compose.onNodeWithTag("status-monitor-current").assertIsDisplayed()
            compose.onNode(hasText("公開ステータスページ")).assertIsEnabled()
            for (id in features.values.flatten()) {
                val row = compose.onNodeWithTag("status-functional-$id")
                if (id in ids) row.assertExists() else row.assertDoesNotExist()
            }
            compose.waitUntil(10_000) {
                val state = test.data.serviceStatus.state.value
                !state.checking && service in state.cache.retained
            }
            val history = test.data.serviceStatus.state.value.cache.retained.getValue(service).value.history
            assertEquals((29L downTo 0L).map { SampleData.today.minusDays(it) }, history.map { it.date })
            assertEquals((29 downTo 0).map { if (it == 6) 360.0 else 0.0 }, history.map { it.downtime })
            history.forEach { compose.onNodeWithTag("status-monitor-day-${it.id}").assertExists() }
            compose.onNode(hasText("99.870%")).performScrollTo().assertIsDisplayed()
            if (service == MonitoredService.authentication) {
                replies.offline = true
                compose.onNode(hasContentDescription("稼働状況を更新")).assertIsEnabled().performClick()
                compose.waitUntil(10_000) { test.data.serviceStatus.state.value.cache.failed }
                compose.onNode(hasText("情報を更新できませんでした。現在の状況は未確認です。")).performScrollTo().assertIsDisplayed()
                compose.onNode(hasText("以下は前回取得した情報です。現在の状態とは異なる場合があります。")).performScrollTo().assertIsDisplayed()
                assertEquals(history, test.data.serviceStatus.state.value.cache.retained.getValue(service).value.history)
                history.forEach { compose.onNodeWithTag("status-monitor-day-${it.id}").assertExists() }
            }
            back()
        }
    }

    @Test fun activeAndResolvedIncidentsExpandIndependentlyAndOnlyForTheirService() {
        replies.addStatus(incidentService = MonitoredService.api.id)
        open(Locale.JAPAN)
        select("利用中のデータ")
        fun service(value: MonitoredService) {
            compose.onNodeWithTag("status-service-${value.id}").performScrollTo().performClick()
        }
        service(MonitoredService.api)
        compose.await("status-incident-active")
        val active = compose.onNodeWithTag("status-incident-active")
        val ended = compose.onNodeWithTag("status-incident-ended")
        fun expansion(id: String, state: String) {
            assertEquals(state, compose.onNodeWithTag("status-incident-$id").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        }
        expansion("active", "折りたたみ済み")
        expansion("ended", "折りたたみ済み")
        for (message in listOf("架空停止A", "架空停止B", "架空復旧B")) compose.onNode(hasText(message)).assertDoesNotExist()
        fun checkReport(id: String, title: String, status: String) {
            val report = hasAnyAncestor(hasTestTag("status-incident-$id"))
            for (text in listOf(title, status)) {
                compose.onNode(hasText(text) and report, useUnmergedTree = true).assertExists()
            }
        }
        checkReport("active", "架空障害A", "停止中")
        checkReport("ended", "架空障害B", "解決済み")
        active.performScrollTo().performClick()
        expansion("active", "展開済み")
        compose.onNode(hasText("架空停止A")).performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("架空停止B")).assertDoesNotExist()
        ended.performScrollTo().performClick()
        expansion("ended", "展開済み")
        val recovered = compose.onNode(hasText("架空復旧B"))
        val down = compose.onNode(hasText("架空停止B"))
        down.performScrollTo().assertIsDisplayed()
        assertTrue(recovered.fetchSemanticsNode().positionInRoot.y < down.fetchSemanticsNode().positionInRoot.y)
        active.performScrollTo().performClick()
        compose.onNode(hasText("架空停止A")).assertDoesNotExist()
        expansion("ended", "展開済み")
        back()
        service(MonitoredService.authentication)
        compose.await(hasText("取得した情報に、このサービスの障害報告はありません。"))
        active.assertDoesNotExist()
        ended.assertDoesNotExist()
    }

    @Test fun usageHelpIsOrganizedByTask() {
        open(Locale.JAPAN)
        select("使い方")
        val topics = mapOf(
            "はじめに" to listOf("1. OneDriveを準備する", "2. データを取得する", "3. 時間割ファイルを選ぶ", "4. 学校行事を取得する", "5. クラスを選ぶ"),
            "時間割を見る" to listOf("今日の予定", "週の時間割", "時間割変更", "個人予定"),
            "リンクを使う" to listOf("リンクを開く", "お気に入り・色・非表示"),
            "更新と通知" to listOf("ファイルと学校行事", "リンク・シラバス・授業時刻", "通知", "バックグラウンドの確認", "4月・10月の切り替え", "アプリの更新"),
            "困ったとき" to listOf("ファイルが更新されない", "解析に失敗する", "時間割変更の日付がおかしい", "ファイル選択が消えた", "通知が届かない"),
        )
        for ((topic, headings) in topics) {
            select(topic)
            compose.onNode(hasText(topic)).assertIsDisplayed()
            headings.forEach(::heading)
            back()
            compose.onNode(hasText("使い方")).assertIsDisplayed()
        }
    }

    @Test fun bundledDocumentsAndIndividualLicensesAreReadableOffline() {
        open(Locale.JAPAN)
        select("このアプリについて")
        heading("アプリ情報")
        heading("規約・プライバシー")
        for (document in LegalDocument.entries) {
            select(document.title)
            val text = targetContext.assets.open("${document.name}.txt").bufferedReader().use { it.readText() }
            val paragraphs = text.split("\n\n").map { it.trim().removePrefix("## ") }.filter { it.isNotBlank() }
            assertTrue(paragraphs.isNotEmpty())
            for ((paragraph, copies) in paragraphs.groupingBy { it }.eachCount()) {
                compose.onAllNodes(hasText(paragraph), useUnmergedTree = true)
                    .assertCountEquals(copies + if (paragraph == document.title) 1 else 0)
            }
            compose.onNode(hasText("文書を読み込めませんでした。")).assertDoesNotExist()
            back()
        }
        select("オープンソースライセンス")
        assertEquals(
            setOf("AndroidX", "Kotlin / kotlinx", "OkHttp", "Okio", "PdfBox-Android", "Bouncy Castle"),
            OpenSourceLicense.entries.map { it.title }.toSet(),
        )
        for (license in OpenSourceLicense.entries) {
            select(license.title)
            val text = targetContext.assets.open(license.asset).bufferedReader().use { it.readText() }
            assertTrue("Copyright" in text)
            compose.onNode(hasText(text)).assertExists()
            compose.onNode(hasText("ライセンス情報を読み取れません。")).assertDoesNotExist()
            back()
        }
    }

    private fun files() {
        val files = listOf(
            Triple("timetable", "通常時間割", "timetable.pdf"), Triple("changes", "時間割変更", "changes.xlsx"),
            Triple("exam", "試験時間割", "exam.pdf"), Triple("examReturn", "試験返却時間割", "return.pdf"),
        )
        for ((id, name, filename) in files) {
            val row = compose.onNodeWithTag("material-row-$id").performScrollTo().assertIsDisplayed()
            row.assertHasClickAction().assertIsEnabled().assertContentDescriptionEquals(tr("%@の詳細を見る", tr(name)))
            assertTrue(filename in row.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
            compose.onNode(hasContentDescription(tr("%@のファイルを選び直す", tr(name)))).assertDoesNotExist()
        }
    }

    private fun oneDriveInstructions(locale: Locale, vararg instructions: String) {
        open(locale)
        select("初期設定")
        compose.onNode(hasText(tr("次へ"))).performClick()
        select("OneDriveの準備")
        heading("1. OneDriveを準備する")
        val rows = instructions.map { compose.onNode(hasText(it)) }
        val positions = rows.map { it.fetchSemanticsNode().positionInRoot.y }
        assertTrue(positions.zipWithNext().all { (first, second) -> first < second })
        for (row in rows) row.performScrollTo().assertIsDisplayed()
        heading("2. データを取得する")
        back()
        compose.onNode(hasText("2 / 4")).assertIsDisplayed()
    }

    @Test fun oneDriveInstructionsFromSetupInJapanese() = oneDriveInstructions(
        Locale.JAPAN,
        "一覧タブの「デンパポータル ファイル一覧」を開き、学校アカウントでサインインします。",
        "「ドキュメント」の右にある「⋯」から「OneDrive へのショートカットの追加」を選びます。追加先は「ショートカット」と「マイ ファイル」のどちらでも構いません。",
        "OneDriveアプリを開き、学校アカウントでサインインします。",
        "追加したフォルダー内の対象ファイルの「⋯」から「オフラインで使用可能にする」を選びます。ダウンロードが完了するまで待ってください。",
    )

    @Test fun oneDriveInstructionsFromSetupInEnglish() = oneDriveInstructions(
        Locale.US,
        "On the Links tab, open “デンパポータル ファイル一覧” and sign in with your school account.",
        "Select “⋯” to the right of “Documents”, then choose “Add shortcut to OneDrive”. You can save it in either “Shortcuts” or “My files”.",
        "Open the OneDrive app and sign in with your school account.",
        "In the folder you added, tap “⋯” next to each file you need and select “Make available offline”. Wait for the downloads to finish.",
    )

    @Test fun setupCanBeSkippedAfterAllFourSteps() {
        open(Locale.US, documents = true)
        select("初期設定")
        compose.onNode(hasText("Download Data")).assertIsDisplayed()
        compose.onNode(hasText("Set Up Later")).assertIsEnabled()
        compose.onNode(hasText("Next")).performClick()
        compose.onAllNodes(hasText("Timetable Files")).assertCountEquals(2)
        files()
        select("学校行事を取得")
        compose.onNodeWithTag("events-year").assertExists()
        back()
        compose.onNode(hasText("Next")).performClick()
        compose.onNodeWithTag("class-primary").assertIsDisplayed()
        compose.onNode(hasText("3 / 4")).assertIsDisplayed()
        compose.onNode(hasText("Next")).performClick()
        compose.onNode(hasText("Notifications")).assertIsDisplayed()
        compose.onNode(hasText("Enable Notifications")).assertIsEnabled()
        compose.onNode(hasText("Set Up Later")).performClick()
        compose.onNodeWithTag("tab-settings").assertIsDisplayed()
        assertEquals(false, test.data.preferences.notificationsSetupCompleted.value)
    }

    @Test fun settingsShowCompactOverviewsAndKeepDetailsInTheirOwnScreens() {
        open(Locale.US, documents = true)
        listOf("ステータス", "データ", "時間割・学習", "アプリ設定", "サポート").forEach(::heading)
        compose.onNode(hasText(tr("初期設定"))).assertHasClickAction()
        select("リンク・シラバス・授業時刻")
        for (name in listOf("リンク一覧", "シラバス", "授業時刻")) {
            compose.onNode(hasText(tr(name)) and hasClickAction() and !isToggleable() and !hasTestTag("tab-links")).assertExists()
        }
        compose.onNode(hasText(tr("名称データ"))).assertDoesNotExist()
        compose.onAllNodes(isToggleable()).assertCountEquals(0)
        for (name in listOf("最終取得", "件数", "名称対応表")) compose.onNode(hasText(tr(name))).assertDoesNotExist()
        back()
        select("時間割ファイル")
        for (name in listOf("学校行事", "最終取得", "件数")) compose.onNode(hasText(tr(name))).assertDoesNotExist()
        files()
        compose.onNodeWithTag("file-refresh-menu").performClick()
        compose.onNode(hasText(tr("自動確認を一時停止"))).performClick()
        val message = hasText(tr("自動確認を一時停止しています。次にアプリを開き直すと再開します。"))
        compose.onNode(message).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("files-resume").performScrollTo().performClick()
        compose.onNodeWithTag("files-resume").assertDoesNotExist()
        compose.onNode(message).assertDoesNotExist()
        compose.onNodeWithTag("files-check-selected").assertIsEnabled()
    }
}
