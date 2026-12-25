package jp.n624.takupoke.android.shots

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import jp.n624.takupoke.android.testing.LaunchedApp
import jp.n624.takupoke.android.testing.SampleData
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.await
import jp.n624.takupoke.android.testing.fill
import jp.n624.takupoke.android.testing.onMain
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

    @Test fun links() = scene("links") {
        compose.tap("tab-links")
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

    private fun openTimetable() {
        compose.tap("tab-timetable")
        compose.await("timetable-week-grid")
    }

    private fun openSettings() {
        compose.tap("tab-settings")
        compose.await("countdown-settings")
    }

    private fun scene(name: String, filled: Boolean = true, pictures: () -> Unit) {
        screenshots.begin(name)
        val test = TestData(SampleData.network()).also { open += it }
        if (filled) SampleData.fill(test) else onMain { test.data.preferences.setupPresented.value = true }
        open += LaunchedApp(test)
        pictures()
    }
}
