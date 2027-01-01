package jp.n624.takupoke.android.account

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import jp.n624.takupoke.android.links.LinksPreferencesWarning
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.ScreenScaffold
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.android.status.StatusIcon
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.LinkAccess
import jp.n624.takupoke.core.links.SyllabusLinkPolicy
import jp.n624.takupoke.core.mapping.DistributedDataState
import jp.n624.takupoke.core.status.StatusPresentation
import kotlinx.coroutines.launch

/** [title] with the symbol of [status]; TalkBack reads the state's name. */
@Composable
fun AcquisitionStatusRow(title: String, status: StatusPresentation, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val action = if (onClick == null) Modifier.semantics(mergeDescendants = true) {}
    else Modifier.clickable(role = Role.Button, onClick = onClick)
    Row(
        modifier.fillMaxWidth().then(action).heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f))
        StatusIcon(status, contentDescription = status.title)
        if (onClick != null) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
    }
}

@Composable
private fun StateSection(title: String, state: DistributedDataState<*>, reload: () -> Unit, refresh: (() -> Unit)? = null) {
    Section(tr("状態")) {
        AcquisitionStatusRow(title, state.acquisitionStatus)
        state.revisionConfirmation?.lastSuccess?.checkedAt?.let {
            LabeledContent(tr("最終確認成功"), JapaneseDateDisplay.dateTime(it))
        }
        state.message?.let { message ->
            ListRow {
                if (state.failed) InlineWarning(message)
                else Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (!state.ready) ButtonRow(tr("保存情報を再読み込み"), onClick = reload)
        else if (refresh != null) ButtonRow(tr("更新を確認"), enabled = !state.busy, onClick = refresh)
    }
}

@Composable
private fun DownloadSection(acquiredAt: Instant, count: Int) = Section(tr("取得情報")) {
    LabeledContent(tr("最終取得"), JapaneseDateDisplay.dateTime(acquiredAt))
    LabeledContent(tr("件数"), tr("%lld件", count))
}

@Composable
fun LinksDataDetailView() {
    val model = LocalApplicationData.current.links
    val state by model.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    LaunchedEffect(model) { model.refresh() }
    FormScreen(tr("リンク一覧")) {
        LinksPreferencesWarning(model)
        Section(tr("状態")) {
            AcquisitionStatusRow(tr("リンク一覧"), state.acquisitionStatus)
            if (state.ready) ButtonRow(tr("更新を確認"), enabled = !state.busy) {
                scope.launch { model.refresh(force = true) }
            } else ButtonRow(tr("保存情報を再読み込み")) { model.loadIfNeeded() }
        }
        model.feeds.forEach { (access, feed) ->
            val list by feed.state.collectAsStateWithLifecycle()
            Section(if (access == LinkAccess.public) tr("公開リンク") else tr("学内限定のリンク")) {
                list.current?.let { saved ->
                    LabeledContent(tr("件数"), tr("%lld件", saved.payload.categories.sumOf { it.buttons.size }))
                    LabeledContent(tr("最終取得"), JapaneseDateDisplay.dateTime(saved.checkedAt))
                }
                list.revisionConfirmation?.lastSuccess?.checkedAt?.let {
                    LabeledContent(tr("最終確認成功"), JapaneseDateDisplay.dateTime(it))
                }
                list.message?.let { message ->
                    ListRow {
                        if (list.failed) InlineWarning(message)
                        else Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
fun TimetableTimesDetailView() {
    val model = LocalApplicationData.current.times
    val state by model.state.collectAsStateWithLifecycle()
    LaunchedEffect(model) { model.loadIfNeeded() }
    val days = state.current?.data?.days.orEmpty()
    // Up to 400 days: only the visible ones are laid out.
    ScreenScaffold(tr("授業時刻")) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                Modifier.widthIn(max = 720.dp).fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                item { StateSection(tr("授業時刻"), state, model::loadIfNeeded) }
                state.current?.let { saved ->
                    item { DownloadSection(saved.fetchedAt, days.sumOf { it.periods.size }) }
                }
                items(days, key = { it.date }) { day ->
                    Section(JapaneseDateDisplay.full(iso8601 = day.date)) {
                        day.periods.forEach {
                            LabeledContent(tr("%lld限", it.period), JapaneseDateDisplay.timeRange(it.start, it.end))
                        }
                    }
                }
            }
        }
    }
}

/** The subjects of the public syllabus site, per department and opening year. */
@Composable
fun SyllabusDetailView() {
    val data = LocalApplicationData.current
    val model = data.syllabus
    val state by model.state.collectAsStateWithLifecycle()
    val syllabusScope by data.syllabusScope.collectAsStateWithLifecycle()
    FormScreen(tr("シラバス")) {
        val scope = rememberCoroutineScope()
        LaunchedEffect(data) {
            launch { model.refresh() }
            launch { data.syllabusDepartment.refresh() }
        }
        StateSection(tr("シラバス"), state, model::loadIfNeeded) {
            scope.launch { model.refresh(force = true) }
            scope.launch { data.syllabusDepartment.refresh(force = true) }
        }
        if (syllabusScope.departmentID != null) DepartmentSection()
        state.current?.let { saved ->
            val departments = saved.data.departments
            DownloadSection(saved.fetchedAt, departments.sumOf { it.subjects.size })
            Section(tr("学科")) {
                departments.forEach { department ->
                    val name = SyllabusLinkPolicy.departments.firstOrNull { it.id == department.departmentId }?.name
                    LabeledContent(name ?: department.departmentId, tr("%lld件", department.subjects.size))
                }
            }
        }
    }
}

/** What the Study tab shows, for the department in use. */
@Composable
private fun DepartmentSection() {
    val state by LocalApplicationData.current.syllabusDepartment.state.collectAsStateWithLifecycle()
    Section(tr("シラバスの内容")) {
        AcquisitionStatusRow(tr("シラバスの内容"), state.acquisitionStatus)
        state.revisionConfirmation?.lastSuccess?.checkedAt?.let {
            LabeledContent(tr("最終確認成功"), JapaneseDateDisplay.dateTime(it))
        }
        state.current?.let { LabeledContent(tr("最終取得"), JapaneseDateDisplay.dateTime(it.fetchedAt)) }
        if (state.failed) state.message?.let { message -> ListRow { InlineWarning(message) } }
    }
}
