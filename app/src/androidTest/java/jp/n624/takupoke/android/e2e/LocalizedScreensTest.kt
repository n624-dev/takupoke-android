package jp.n624.takupoke.android.e2e

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.AssetManager
import android.content.res.Configuration
import android.os.Bundle
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import java.io.FileNotFoundException
import java.util.Locale
import jp.n624.takupoke.android.materials.MaterialDocumentPickerHost
import jp.n624.takupoke.android.recovery.usePDFRecovery
import jp.n624.takupoke.android.settings.OpenSourceLicense
import jp.n624.takupoke.android.shell.*
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.l10n.*
import jp.n624.takupoke.core.links.SyllabusLinkPolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class LocalizedScreensTest {
    @get:Rule val compose = createComposeRule()
    private val language = L10n.language
    private val region = JapaneseDateDisplay.region
    private val pattern = JapaneseDateDisplay.englishPattern
    private var test = TestData(SampleData.network())
    private val attached = mutableStateOf(true)
    private val window = mutableStateOf<DpSize?>(null)
    private val unavailable = mutableStateOf(false)
    private val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)

    @After fun close() {
        test.close()
        L10n.language = language
        JapaneseDateDisplay.region = region
        JapaneseDateDisplay.englishPattern = pattern
    }

    private fun language(locale: Locale) {
        val config = Configuration(targetContext.resources.configuration).apply { setLocale(locale) }
        applyAppLanguage(targetContext.createConfigurationContext(config))
        assertEquals(locale.language, L10n.language.tag)
    }

    private fun open(locale: Locale, documents: Boolean = false) {
        language(locale)
        SampleData.fill(test, documents)
        compose.setContent {
            if (attached.value) {
                val data = test.data
                val navigation = remember { AppNavigation() }
                val context = LocalContext.current
                val blocked = remember(context) {
                    object : ContextWrapper(context) {
                        override fun getAssets(): AssetManager = throw FileNotFoundException()
                        override fun startActivity(intent: Intent) = throw ActivityNotFoundException()
                        override fun startActivity(intent: Intent, options: Bundle?) = throw ActivityNotFoundException()
                    }
                }
                val content: @Composable () -> Unit = {
                    AppContent(data) {
                        MaterialDocumentPickerHost(selected = data::selectDocument) {
                            CompositionLocalProvider(LocalContext provides if (unavailable.value) blocked else context) {
                                ContentView(navigation)
                            }
                        }
                    }
                }
                val size = window.value
                if (size == null) content() else ScreenSize(size) {
                    content()
                }
            }
        }
        compose.await("tab-home")
    }

    private fun relaunch(locale: Locale) {
        attached.value = false
        compose.waitForIdle()
        test = test.relaunched()
        language(locale)
        onMain { test.data.enterForeground() }
        attached.value = true
        compose.await("tab-home")
        tab("settings")
    }

    private fun tab(id: String) = compose.onNodeWithTag("tab-$id").performClick().assertIsSelected()
    private fun back() = compose.onNodeWithContentDescription(tr("戻る")).performClick()
    private fun select(key: String) = compose.onNode(hasText(tr(key)) and hasClickAction() and !isToggleable() and !isSelectable())
        .performScrollTo().performClick()
    private fun title(key: String) = compose.onNode(hasText(tr(key)) and heading, true).assertIsDisplayed()
    private fun option(value: String) = compose.onNode(hasText(value) and hasAnyAncestor(isPopup())).performScrollTo().performClick()

    @Test fun largeDisplayKeepsAllRoutesAndOriginalLessonNamesInBothOrientations() {
        window.value = DpSize(820.dp, 1180.dp)
        open(Locale.US, documents = true)
        for (size in listOf(DpSize(820.dp, 1180.dp), DpSize(1180.dp, 820.dp))) {
            window.value = size
            tab("home")
            title("たくポケ")
            val home = compose.onNodeWithTag("home").fetchSemanticsNode()
            assertEquals(size.width > size.height, home.size.width > home.size.height)
            compose.onNodeWithText("架空の提出日").performScrollTo().assertIsDisplayed()
            tab("study")
            title("学習")
            compose.openLinks()
            title("リンク")
            compose.onAllNodesWithText("架空リンク2").onFirst().assertExists()
            compose.onNodeWithContentDescription("Hidden Links").performClick()
            title("非表示のリンク")
            compose.onNodeWithText("架空の非表示リンク").assertExists()
            back()
            title("リンク")
            back()
            title("学習")
            tab("timetable")
            title("時間割")
            val day = SampleData.monday
            compose.scrollList("timetable-list", hasTestTag("timetable-week-grid"))
            val lesson = compose.onNodeWithTag("timetable-card-$day-1")
            lesson.assert(hasContentDescription("Subject, 架空科目A", substring = true)).performClick()
            compose.onNode(hasText("Subject") and hasText("架空科目A")).assertExists()
            compose.onNodeWithTag("timetable-detail-close").performClick()
            compose.scrollList("timetable-list", hasTestTag("timetable-week-calendar"))
            compose.onNodeWithTag("timetable-week-calendar").performClick()
            compose.onNodeWithText("Select Week").assertExists()
            compose.onNodeWithTag("timetable-week-picker-confirm").assertIsEnabled()
            compose.onNodeWithText("Cancel").performClick()
            compose.scrollList("timetable-list", hasTestTag("change-class-selection"))
            compose.onNodeWithTag("change-class-selection").assert(hasText("Target Classes")).performClick()
            title("変更一覧のクラス")
            compose.onNodeWithTag("change-class-apply").assertTextEquals("Apply")
            back()
            tab("settings")
            title("設定")
            compose.onNode(hasText("Class") and hasText("2-CN")).assertExists()
        }
    }

    @Test fun appearanceRecoveryAndClassSurviveLanguageChanges() {
        open(Locale.US)
        tab("settings")
        select("クラス")
        compose.onNodeWithTag("class-primary").performClick()
        option("4-IT")
        back()
        val department = SyllabusLinkPolicy.departments.first()
        select("シラバスの学科")
        option(department.name)
        val toggle = compose.onNode(hasText(tr("PDFの復旧を使用する")) and isToggleable())
        toggle.performScrollTo().assertIsOff().performClick().assertIsOn().performClick().assertIsOff().performClick().assertIsOn()
        assertTrue(test.data.preferences.usePDFRecovery.value)
        select("メインカラー")
        for (choice in listOf("Default", "Blue", "Green", "Yellow", "Orange", "Red", "Pink", "Purple")) {
            compose.onNode(hasText(choice) and hasAnyAncestor(isPopup())).assertExists()
        }
        option("Green")
        select("リンクの開き方")
        option("Default Browser")
        relaunch(Locale.JAPAN)
        title("設定")
        compose.onNodeWithText("Settings").assertDoesNotExist()
        for ((key, value) in listOf("クラス" to "4-IT", "シラバスの学科" to department.name,
            "メインカラー" to "緑", "リンクの開き方" to "デフォルトのブラウザ")) {
            compose.onNode(hasText(key) and hasText(value)).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText("PDFの復旧を使用する").performScrollTo().assertIsOn().performClick().assertIsOff()
        assertEquals("4_IT", test.data.preferences.timetableSelectedClasses.value)
        assertEquals("green", test.data.preferences.mainColor.value)
        assertEquals("external", test.data.preferences.linkOpeningMode.value)
        select("シラバスの学科")
        option("学科を選択しない")
        select("メインカラー")
        option("デフォルト")
        assertNull(test.data.preferences.mainColor.value)
        select("メインカラー")
        option("青")
        relaunch(Locale.US)
        compose.onNode(hasText("Main Color") and hasText("Blue")).assertExists()
        compose.onNodeWithText("No Department Selected").assertExists()
        assertEquals("blue", test.data.preferences.mainColor.value)
        assertFalse(test.data.preferences.usePDFRecovery.value)
    }

    @Test fun englishDataDetailsRetainEachFileAndEvent() {
        open(Locale.US, documents = true)
        tab("settings")
        select("利用中のデータ")
        title("ステータス")
        compose.onNodeWithTag("status-data-summary").assertExists()
        back()
        select("時間割ファイル")
        for ((id, label) in mapOf("timetable" to "Regular Timetable", "changes" to "Timetable Changes",
            "exam" to "Exam Timetable", "examReturn" to "Exam Return Timetable")) {
            compose.onNodeWithTag("material-row-$id").performScrollTo().assertContentDescriptionEquals("View $label Details").performClick()
            compose.onNode(hasText(label) and heading, true).assertIsDisplayed()
            for (part in listOf("state", "file", "actions", "analysis")) {
                compose.onNodeWithTag("detail-list").performScrollToNode(hasTestTag("material-$part-section"))
                compose.onNodeWithTag("material-$part-section").assertIsDisplayed()
            }
            back()
        }
        back()
        compose.onNodeWithTag("settings-school-events").performScrollTo().performClick()
        compose.onNodeWithTag("events-fetch").assertIsEnabled()
        compose.onNodeWithContentDescription("View School Events Details for ${SampleData.today.schoolYear}").performScrollTo().performClick()
        compose.onNodeWithTag("events-result").performScrollToNode(shows("架空学校行事"))
        compose.onNode(shows("架空学校行事")).assertIsDisplayed()
        back()
        back()
        select("リンク・シラバス・授業時刻")
        for (key in listOf("リンク一覧", "シラバス", "授業時刻")) {
            select(key)
            title(key)
            // The syllabus also names the download of the department in use.
            compose.onAllNodesWithText("Last Download").assertCountEquals(if (key == "授業時刻") 1 else 2)
            compose.onAllNodesWithText("Count").assertCountEquals(if (key == "リンク一覧") 2 else 1)
            back()
        }
        back()
        compose.onNodeWithTag("countdown-settings").performScrollTo().performClick()
        compose.onNodeWithTag("countdown-automatic").performClick()
        title("countdown.automatic.navigationTitle")
        compose.onNodeWithText(tr("自動表示を有効にする")).assertIsOff()
        back()
        compose.onNodeWithTag("countdown-add").performClick()
        compose.onNodeWithText("Enter Manually").performClick()
        title("カウントダウンを設定")
        compose.onNodeWithTag("countdown-name").assertExists()
        compose.onNodeWithTag("countdown-save").assertIsNotEnabled()
    }

    @Test fun englishSupportSetupAndLicensesOpenTheirOwnScreens() {
        open(Locale.US)
        tab("settings")
        select("通知")
        compose.onNodeWithText("Timetable Changes").assertIsOff()
        compose.onNodeWithText("Exams and Exam Returns").assertIsOff()
        back()
        select("初期設定")
        for (step in 1..6) {
            compose.onNodeWithText("$step / 6").assertIsDisplayed()
            when (step) {
                1 -> title("データを取得")
                2 -> title("OneDriveの準備")
                3 -> compose.onNodeWithTag("material-row-changes").assertIsEnabled()
                4 -> {
                    val primary = compose.onNodeWithTag("class-primary")
                    primary.assert(hasAnyDescendant(hasText("2-CN")))
                    val selection = test.data.preferences.timetableSelectedClasses
                    compose.runOnIdle { selection.value = "9_ZZ" }
                    primary.assert(hasAnyDescendant(hasText("9-ZZ (Saved, Absent from Current Document)")))
                    compose.runOnIdle { selection.value = SampleData.mainClass }
                    primary.assert(hasAnyDescendant(hasText("2-CN")))
                }
                5 -> title("通知")
                6 -> compose.onNodeWithTag("events-year").assertExists()
            }
            compose.onNodeWithText(if (step < 6) "Next" else "Set Up Later").performClick()
        }
        select("使い方")
        for (key in listOf("はじめに", "時間割を見る", "リンクを使う", "更新と通知", "困ったとき")) {
            select(key)
            title(key)
            back()
        }
        back()
        select("このアプリについて")
        for (key in listOf("利用規約", "プライバシーポリシー")) {
            select(key)
            title(key)
            compose.onNodeWithText("Unable to load the document.").assertDoesNotExist()
            back()
        }
        select("オープンソースライセンス")
        for (license in OpenSourceLicense.entries) {
            select(license.title)
            compose.onNodeWithText("Copyright", substring = true).assertExists()
            back()
        }
    }

    @Test fun missingHandlerDocumentAndLicenseHaveDistinctMessages() {
        open(Locale.JAPAN)
        unavailable.value = true
        compose.openLinks()
        compose.onAllNodesWithText("架空リンク2").onFirst().performClick()
        compose.onNodeWithText("リンクを開けませんでした").assertIsDisplayed()
        compose.onNodeWithText("対応するアプリが入っているか確認してください。").assertIsDisplayed()
        compose.onNodeWithText("閉じる").performClick()
        tab("settings")
        select("このアプリについて")
        select("利用規約")
        compose.onNodeWithText("文書を読み込めませんでした。").assertIsDisplayed()
        back()
        select("オープンソースライセンス")
        select("AndroidX")
        compose.onNodeWithText("ライセンス情報を読み取れません。").assertIsDisplayed()
        compose.onNodeWithText("文書を読み込めませんでした。").assertDoesNotExist()
    }
}
