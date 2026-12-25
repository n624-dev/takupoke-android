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
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.ScreenScaffold
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.android.status.StatusIcon
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.SyllabusLinkPolicy
import jp.n624.takupoke.core.mapping.DistributedDataModel
import jp.n624.takupoke.core.mapping.DistributedDataState
import jp.n624.takupoke.core.mapping.MappingModel
import jp.n624.takupoke.core.status.StatusPresentation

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
private fun StateSection(title: String, state: DistributedDataState<*>, model: DistributedDataModel<*>, checking: Boolean = false) {
    LaunchedEffect(model) { model.loadIfNeeded() }
    Section(tr("状態")) {
        AcquisitionStatusRow(title, state.acquisitionStatus)
        state.revisionConfirmation?.lastSuccess?.checkedAt?.let {
            LabeledContent(tr("最終確認成功"), JapaneseDateDisplay.dateTime(it))
        }
        if (checking) LoadingRow(tr("確認中⋯"))
        state.message?.let { message ->
            ListRow {
                if (state.failed) InlineWarning(message)
                else Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (!state.ready) ButtonRow(tr("保存情報を再読み込み")) { model.loadIfNeeded() }
    }
}

@Composable
private fun DownloadSection(acquiredAt: Instant, count: Int, version: String? = null) = Section(tr("取得情報")) {
    if (version != null) LabeledContent(tr("バージョン"), version)
    LabeledContent(tr("最終取得"), JapaneseDateDisplay.dateTime(acquiredAt))
    LabeledContent(tr("件数"), tr("%lld件", count))
}

@Composable
fun MappingSettingsView(model: MappingModel = LocalApplicationData.current.mappings) {
    val state by model.state.collectAsStateWithLifecycle()
    val accountBusy by LocalApplicationData.current.account.busy.collectAsStateWithLifecycle()
    FormScreen(tr("名称データ")) {
        StateSection(tr("名称データ"), state, model, checking = state.busy || accountBusy)
        state.current?.let { saved ->
            val rules = saved.rules
            val count = rules.subjects.size + rules.teachers.size + rules.rooms.size + rules.teacherContexts.size
            DownloadSection(saved.fetchedAt, count, saved.version)
        }
    }
}

@Composable
fun LinksDataDetailView() {
    val model = LocalApplicationData.current.links
    val state by model.state.collectAsStateWithLifecycle()
    FormScreen(tr("リンク一覧")) {
        LinksPreferencesWarning(model)
        StateSection(tr("リンク一覧"), state, model)
        state.current?.let { saved -> DownloadSection(saved.checkedAt, saved.payload.categories.sumOf { it.buttons.size }) }
    }
}

@Composable
fun TimetableTimesDetailView() {
    val model = LocalApplicationData.current.times
    val state by model.state.collectAsStateWithLifecycle()
    val days = state.current?.data?.days.orEmpty()
    // Up to 400 days: only the visible ones are laid out.
    ScreenScaffold(tr("授業時刻")) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                Modifier.widthIn(max = 720.dp).fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                item { StateSection(tr("授業時刻"), state, model) }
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
    val model = LocalApplicationData.current.syllabus
    val state by model.state.collectAsStateWithLifecycle()
    FormScreen(tr("シラバス")) {
        StateSection(tr("シラバス"), state, model)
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
