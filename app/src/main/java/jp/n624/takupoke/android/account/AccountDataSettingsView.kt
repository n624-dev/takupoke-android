package jp.n624.takupoke.android.account

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import jp.n624.takupoke.android.links.LinksPreferencesWarning
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.android.shell.ToggleRow
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.AccountDataSelection

/** Fetches the selected data sets with one sign-in. [setupMode] adds the explanation of the first start. */
@Composable
fun AccountDataSettingsView(setupMode: Boolean = false) {
    val data = LocalApplicationData.current
    val navigator = LocalNavigator.current
    val links by data.links.state.collectAsStateWithLifecycle()
    val mappings by data.mappings.state.collectAsStateWithLifecycle()
    val times by data.times.state.collectAsStateWithLifecycle()
    val syllabus by data.syllabus.state.collectAsStateWithLifecycle()
    val accountBusy by data.account.busy.collectAsStateWithLifecycle()
    var selected by rememberSaveable { mutableIntStateOf(AccountDataSelection.all.rawValue) }

    val states = listOf(links, mappings, times, syllabus)
    val selection = AccountDataSelection(selected)
    val busy = accountBusy || states.any { it.busy }

    LaunchedEffect(data) {
        listOf(data.links, data.mappings, data.times, data.syllabus).forEach { it.loadIfNeeded() }
    }

    FormScreen(if (setupMode) tr("データを取得") else tr("accountData.navigationTitle")) {
        if (setupMode) {
            Section(tr("学校アカウントで取得する")) {
                ListRow { Text(tr("リンク一覧・名称データ・授業時刻・シラバスをまとめて取得します。")) }
            }
        }
        Section {
            listOf(
                tr("リンク一覧") to AccountDataSelection.links,
                tr("名称データ") to AccountDataSelection.mappings,
                tr("授業時刻") to AccountDataSelection.times,
                tr("シラバス") to AccountDataSelection.syllabus,
            ).forEach { (title, item) ->
                ToggleRow(title, item in selection, enabled = !busy) { on ->
                    val current = AccountDataSelection(selected)
                    selected = (if (on) current + item else current - item).rawValue
                }
            }
            ListRow {
                Text(
                    if (selection.permitsSchoolNetwork) {
                        tr("リンク一覧・シラバスだけ取得します。学内ネットワークではMicrosoft認証を省略できます。")
                    } else {
                        tr("名称データ・授業時刻には学校アカウントでの認証が必要です。選択したデータを1回の認証で取得します。")
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (busy) {
                LoadingRow(
                    if (accountBusy) tr("取得中⋯") else tr("更新情報を確認中⋯"),
                    cancel = if (accountBusy) data.account::cancel else null,
                )
            }
            ButtonRow(
                if (states.any { it.current == null }) tr("学校アカウントで取得") else tr("更新を確認"),
                enabled = !busy && !selection.isEmpty,
            ) { data.account.refresh(data.mappings, data.links, data.times, data.syllabus, selection) }
        }
        Section(tr("データ")) {
            AcquisitionStatusRow(tr("リンク一覧"), links.acquisitionStatus) {
                navigator.push("account/links") { LinksDataDetailView() }
            }
            AcquisitionStatusRow(tr("名称データ"), mappings.acquisitionStatus) {
                navigator.push("account/mappings") { MappingSettingsView() }
            }
            AcquisitionStatusRow(tr("授業時刻"), times.acquisitionStatus) {
                navigator.push("account/times") { TimetableTimesDetailView() }
            }
            AcquisitionStatusRow(tr("シラバス"), syllabus.acquisitionStatus) {
                navigator.push("account/syllabus") { SyllabusDetailView() }
            }
        }
        LinksPreferencesWarning(data.links)
        val errors = states.filter { it.failed }.mapNotNull { it.message }
        if (errors.isNotEmpty()) {
            Section(tr("取得・確認のエラー")) { errors.forEach { ListRow { InlineWarning(it) } } }
        }
    }
}
