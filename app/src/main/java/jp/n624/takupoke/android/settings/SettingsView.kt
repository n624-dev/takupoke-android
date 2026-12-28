package jp.n624.takupoke.android.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import jp.n624.takupoke.android.account.AccountDataSettingsView
import jp.n624.takupoke.android.events.SchoolEventsSettingsView
import jp.n624.takupoke.android.recovery.PDFRecoverySettingSection
import jp.n624.takupoke.android.recovery.usePDFRecovery
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.android.shell.Navigator
import jp.n624.takupoke.android.shell.PickerRow
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.android.timetable.TimetablePrimaryClassSelection
import jp.n624.takupoke.core.common.MainColor
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.LinkOpeningMode
import jp.n624.takupoke.core.links.SyllabusLinkPolicy
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.timetable.TimetableSchedule

/** The screens of other areas that the settings and the setup open. */
class SettingsDestinations(
    /** The row that sums up the state of the data; the argument opens [status]. */
    val statusSummary: @Composable (open: () -> Unit) -> Unit,
    val status: @Composable () -> Unit,
    val materials: @Composable (setupMode: Boolean) -> Unit,
    val countdown: @Composable () -> Unit,
    val personalEvents: @Composable () -> Unit,
    val notifications: @Composable () -> Unit,
    /** `ScheduleNotifications.enableFromSetup`. */
    val enableNotificationsFromSetup: suspend () -> Unit,
)

@Composable
fun SettingsView(destinations: SettingsDestinations) {
    val navigator = LocalNavigator.current
    val data = LocalApplicationData.current
    FormScreen(tr("設定")) {
        Section(tr("ステータス")) {
            destinations.statusSummary { navigator.push("settings/status", destinations.status) }
        }
        Section(tr("データ")) {
            NavigationRow(tr("時間割ファイル")) { navigator.push("settings/materials") { destinations.materials(false) } }
            NavigationRow(tr("学校行事"), Modifier.testTag("settings-school-events")) {
                navigator.push("events") { SchoolEventsSettingsView(data.schoolEvents) }
            }
            NavigationRow(tr("リンク・名称・授業時刻"), value = distributedDataState()) {
                navigator.push("account/data") { AccountDataSettingsView() }
            }
        }
        LearningSection(destinations)
        AppSection(destinations)
        PDFRecoverySettingSection(data.preferences.usePDFRecovery)
        Section(tr("サポート")) {
            ButtonRow(tr("初期設定")) {
                val setup = Navigator()
                val close = {
                    setup.popToRoot()
                    // Selecting the tab again or opening a widget leaves the setup too.
                    if (!navigator.released) data.preferences.setupStep.clear()
                }
                navigator.push("settings/setup", close) { SetupView(destinations, setup, finish = navigator::pop) }
                // After the push: a double tap closes only the duplicate.
                data.preferences.setupStep.value = 0
            }
            NavigationRow(tr("使い方")) { navigator.push("settings/help") { UsageHelpView() } }
            NavigationRow(tr("このアプリについて")) { navigator.push("settings/about") { AboutView() } }
        }
    }
}

@Composable
private fun LearningSection(destinations: SettingsDestinations) {
    val navigator = LocalNavigator.current
    val preferences = LocalApplicationData.current.preferences
    val classes by preferences.timetableSelectedClasses.flow.collectAsState()
    val department by preferences.syllabusDepartmentID.flow.collectAsState()
    val departments = SyllabusLinkPolicy.departments
    Section(tr("時間割・学習")) {
        NavigationRow(
            tr("クラス"),
            value = if (classes.isEmpty()) tr("未選択") else TimetableDisplayText.classNames(classes.split("|")),
        ) { navigator.push("settings/classes") { ClassSelection(setupMode = false) } }
        NavigationRow(tr("カウントダウン"), Modifier.testTag("countdown-settings")) {
            navigator.push("settings/countdown", destinations.countdown)
        }
        NavigationRow(tr("個人予定"), Modifier.testTag("personal-events-settings")) {
            navigator.push("settings/personal-events", destinations.personalEvents)
        }
        PickerRow(
            tr("シラバスの学科"),
            listOf("") + departments.map { it.id },
            department,
            label = { id -> departments.firstOrNull { it.id == id }?.name ?: tr("学科を選択しない") },
            modifier = Modifier.testTag("syllabus-department"),
        ) { preferences.syllabusDepartmentID.value = it }
    }
}

@Composable
private fun AppSection(destinations: SettingsDestinations) {
    val navigator = LocalNavigator.current
    val preferences = LocalApplicationData.current.preferences
    val color by preferences.mainColor.flow.collectAsState()
    val opening by preferences.linkOpeningMode.flow.collectAsState()
    Section(tr("アプリ設定")) {
        NavigationRow(tr("通知")) { navigator.push("settings/notifications", destinations.notifications) }
        PickerRow(tr("メインカラー"), MainColor.entries.toList(), MainColor.of(color), label = { it.title }) {
            if (it == MainColor.systemDefault) preferences.mainColor.clear() else preferences.mainColor.value = it.rawValue
        }
        PickerRow(
            tr("リンクの開き方"),
            LinkOpeningMode.entries.toList(),
            LinkOpeningMode.of(opening),
            label = { if (it == LinkOpeningMode.external) tr("デフォルトのブラウザ") else tr("アプリ内で開く") },
        ) { preferences.linkOpeningMode.value = it.rawValue }
    }
}

@Composable
internal fun ClassSelection(setupMode: Boolean) {
    val selection = LocalApplicationData.current.preferences.timetableSelectedClasses
    val value by selection.flow.collectAsState()
    TimetablePrimaryClassSelection(TimetableSchedule.selectableClasses, value, { selection.value = it }, setupMode)
}

/** An update counts only for data that was already received. */
@Composable
private fun distributedDataState(): String? {
    val data = LocalApplicationData.current
    val mappings by data.mappings.state.collectAsState()
    val links by data.links.state.collectAsState()
    val times by data.times.state.collectAsState()
    val syllabus by data.syllabus.state.collectAsState()
    val all = listOf(mappings, links, times, syllabus)
    return when {
        all.any { it.current != null && it.updateAvailable } -> tr("更新あり")
        all.any { it.failed } -> tr("要確認")
        else -> null
    }
}
