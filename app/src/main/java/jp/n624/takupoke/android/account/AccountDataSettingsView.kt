package jp.n624.takupoke.android.account

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import jp.n624.takupoke.core.l10n.tr
import kotlinx.coroutines.launch

@Composable
fun AccountDataSettingsView(setupMode: Boolean = false) {
    val data = LocalApplicationData.current
    val navigator = LocalNavigator.current
    val links by data.links.state.collectAsStateWithLifecycle()
    val times by data.times.state.collectAsStateWithLifecycle()
    val syllabus by data.syllabus.state.collectAsStateWithLifecycle()
    val department by data.syllabusDepartment.state.collectAsStateWithLifecycle()
    val accountBusy by data.account.busy.collectAsStateWithLifecycle()
    LaunchedEffect(data) {
        data.times.loadIfNeeded()
        launch { data.links.refresh() }
        launch { data.syllabus.refresh() }
        launch { data.syllabusDepartment.refresh() }
    }

    FormScreen(if (setupMode) tr("データを取得") else tr("accountData.navigationTitle")) {
        Section(tr("自動で取得するデータ"), footer = tr("学内限定のデータは、学内ネットワークに接続しているときに取得します。")) {
            AcquisitionStatusRow(tr("リンク一覧"), links.acquisitionStatus) {
                navigator.push("account/links") { LinksDataDetailView() }
            }
            // One row stands for both kinds of syllabus data.
            val shown = if (!syllabus.failed && department.failed) department else syllabus
            AcquisitionStatusRow(tr("シラバス"), shown.acquisitionStatus) {
                navigator.push("account/syllabus") { SyllabusDetailView() }
            }
        }
        Section(tr("学校アカウントで取得するデータ"), footer = tr("授業時刻の取得には、学校アカウントでの認証が必要です。")) {
            AcquisitionStatusRow(tr("授業時刻"), times.acquisitionStatus) {
                navigator.push("account/times") { TimetableTimesDetailView() }
            }
            if (accountBusy || times.busy) {
                LoadingRow(
                    if (accountBusy) tr("取得中⋯") else tr("更新情報を確認中⋯"),
                    cancel = if (accountBusy) data.account::cancel else null,
                )
            }
            ButtonRow(
                if (times.current == null) tr("学校アカウントで取得") else tr("更新を確認"),
                enabled = !accountBusy && !times.busy,
            ) { data.account.refresh(data.times) }
        }
        LinksPreferencesWarning(data.links)
        val errors = listOf(links, times, syllabus, department).filter { it.failed }.mapNotNull { it.message }.distinct()
        if (errors.isNotEmpty()) {
            Section(tr("取得・確認のエラー")) { errors.forEach { ListRow { InlineWarning(it) } } }
        }
    }
}
