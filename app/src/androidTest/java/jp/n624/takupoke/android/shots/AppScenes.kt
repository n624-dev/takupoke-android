package jp.n624.takupoke.android.shots

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.espresso.Espresso
import jp.n624.takupoke.android.testing.LaunchedApp
import jp.n624.takupoke.android.testing.SampleData
import jp.n624.takupoke.android.testing.SampleSyllabus
import jp.n624.takupoke.android.testing.SampleSyllabus.removeSyllabusDepartments
import jp.n624.takupoke.android.testing.ScriptedNetwork
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.await
import jp.n624.takupoke.android.testing.fill
import jp.n624.takupoke.android.testing.onMain
import jp.n624.takupoke.android.testing.openLinks
import jp.n624.takupoke.android.testing.scrollList
import jp.n624.takupoke.android.testing.shows
import jp.n624.takupoke.android.testing.tap
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.l10n.tr
import org.junit.After
import org.junit.Rule
import org.junit.Test

/** The real app with made-up data. */
class AppScenes {
    @get:Rule val compose = createEmptyComposeRule()
    private val screenshots by lazy { Screenshots(compose) }
    private val open = mutableListOf<AutoCloseable>()

    @After fun closeAll() {
        open.asReversed().forEach { it.close() }
        open.clear()
    }

    @Test fun home() = scene("home") {
        compose.await("home-lesson-row")
        screenshots.takeAll("home")
    }

    @Test fun timetable() = scene("timetable") {
        openTimetable()
        screenshots.takeAll("timetable")
    }

    @Test fun lessonDetail() = scene("lesson-detail") {
        openTimetable()
        compose.tap("timetable-card-${SampleData.monday.iso8601}-1")
        compose.await("timetable-detail")
        screenshots.takeAll("lesson-detail", pages = 2)
    }

    @Test fun changeList() = scene("change-list") {
        openTimetable()
        compose.scrollList("timetable-list", hasTestTag("change-list-row"))
        compose.await("change-list-row")
        screenshots.takeAll("change-list", pages = 2)
    }

    @Test fun study() = scene("study") {
        openStudy("study-syllabus")
        screenshots.takeAll("study")
        compose.onNodeWithTag("study-search").performTextInput("リンク")
        compose.await("syllabus-subject-${SampleSyllabus.thirdYear}")
        compose.await(shows("架空リンク1"))
        Espresso.closeSoftKeyboard()
        screenshots.takeAll("study-search", pages = 2)
    }

    @Test fun studyWithoutClass() = scene("study-class", filled = false) {
        openStudy("study-class")
        screenshots.takeAll("study-class")
    }

    @Test fun studyWithHomeroomOnly() = scene("study-homeroom", filled = false, classes = "1_1") {
        openStudy("study-class")
        screenshots.takeAll("study-homeroom")
    }

    @Test fun studyWithoutSyllabus() =
        scene("study-links-only", network = SampleData.network().apply { removeSyllabusDepartments() }) {
            openStudy("study-links")
            screenshots.takeAll("study-links-only")
        }

    @Test fun syllabus() = scene("syllabus") {
        val subject = "syllabus-subject-${SampleSyllabus.full}"
        openStudy("study-syllabus")
        compose.tap("study-syllabus")
        compose.await(subject)
        screenshots.takeAll("syllabus", pages = 2)
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag(subject))
        compose.tap(subject)
        compose.await("syllabus-detail")
        screenshots.takeAll("syllabus-subject", pages = 2)
        for ((page, title) in listOf("plan" to "授業計画", "evaluation" to "評価", "method" to "進め方・注意点")) {
            compose.tap("syllabus-$page")
            compose.await(hasText(tr(title)) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            screenshots.takeAll("syllabus-$page", pages = 2)
            compose.tap(hasContentDescription(tr("戻る")))
            compose.await("syllabus-detail")
        }
    }

    @Test fun links() = scene("links") {
        compose.openLinks()
        compose.await(shows("架空リンク"))
        screenshots.takeAll("links")
    }

    @Test fun settings() = scene("settings") {
        openSettings()
        screenshots.takeAll("settings")
    }

    @Test fun materials() = scene("materials") {
        openSettings()
        compose.tap(shows(tr("時間割ファイル")))
        compose.await("material-row-timetable")
        screenshots.takeAll("materials")
    }

    @Test fun changeEditor() = scene("change-editor") {
        openSettings()
        compose.tap(shows(tr("時間割ファイル")))
        compose.tap("material-row-changes")
        compose.await("detail-list")
        compose.scrollList("detail-list", hasTestTag("change-open-editor"))
        compose.tap("change-open-editor")
        compose.await("change-layout-settings")
        screenshots.takeAll("change-editor", pages = 3)
    }

    @Test fun events() = scene("events") {
        openSettings()
        compose.tap("settings-school-events")
        compose.await("events-year")
        screenshots.take("events-settings")
        compose.tap(shows(tr("詳細を見る")))
        compose.await("events-result")
        screenshots.takeAll("events-list", pages = 2)
    }

    @Test fun countdown() = scene("countdown") {
        openSettings()
        compose.tap("countdown-settings")
        compose.await("countdown-list-card")
        screenshots.takeAll("countdown-list", pages = 2)
        compose.tap("countdown-list-card")
        compose.tap(shows(tr("編集")))
        screenshots.takeAll("countdown-edit", pages = 3)
    }

    @Test fun notifications() = scene("notifications") {
        openSettings()
        compose.tap(shows(tr("通知")))
        screenshots.takeAll("notifications")
    }

    @Test fun status() = scene("status") {
        openSettings()
        compose.tap(shows(tr("利用中のデータ")))
        compose.await("status-check")
        screenshots.takeAll("status")
    }

    @Test fun emptyHome() = scene("empty-home", filled = false) {
        compose.await("home")
        screenshots.takeAll("empty-home", pages = 2)
    }

    @Test fun emptyTimetable() = scene("empty-timetable", filled = false) {
        compose.tap("tab-timetable")
        compose.await("timetable-list")
        screenshots.takeAll("empty-timetable", pages = 2)
    }

    private fun openStudy(ready: String) {
        compose.tap("tab-study")
        compose.await(ready)
    }

    private fun openTimetable() {
        compose.tap("tab-timetable")
        compose.await("timetable-week-grid")
    }

    private fun openSettings() {
        compose.tap("tab-settings")
        compose.await("countdown-settings")
    }

    private fun scene(
        name: String, filled: Boolean = true, classes: String = "", network: ScriptedNetwork = SampleData.network(),
        pictures: () -> Unit,
    ) {
        screenshots.begin(name)
        val test = TestData(network).also { open += it }
        if (filled) SampleData.fill(test) else onMain {
            test.data.preferences.setupPresented.value = true
            test.data.preferences.timetableSelectedClasses.value = classes
        }
        open += LaunchedApp(test)
        pictures()
    }
}
