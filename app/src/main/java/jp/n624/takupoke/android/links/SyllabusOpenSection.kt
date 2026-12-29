package jp.n624.takupoke.android.links

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.net.URI
import java.time.LocalDate
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.PickerRow
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.LinkOpeningMode
import jp.n624.takupoke.core.links.SyllabusLinkPolicy
import jp.n624.takupoke.core.syllabus.SyllabusDestination
import jp.n624.takupoke.core.syllabus.SyllabusLookup
import kotlinx.coroutines.launch

/**
 * Opens the syllabus page of a lesson, from the distributed syllabus data and the department chosen in
 * Settings; falls back to the subject list when no subject matches.
 */
@Composable
fun SyllabusOpenSection(subject: String, className: String, date: LocalDate, modifier: Modifier = Modifier) {
    val data = LocalApplicationData.current
    val syllabus by data.syllabus.state.collectAsStateWithLifecycle()
    val departmentID by data.preferences.syllabusDepartmentID.flow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    LaunchedEffect(data) { data.syllabus.refresh() }
    val context = LocalContext.current
    var candidates by remember { mutableStateOf<List<SyllabusDestination.Candidate>?>(null) }
    var openFailed by remember { mutableStateOf(false) }

    val destination = remember(subject, className, date, departmentID, syllabus.current) {
        SyllabusLookup.destination(subject, className, departmentID, date.schoolYear, syllabus.current?.data)
    }

    fun open(url: URI) {
        val mode = LinkOpeningMode.of(data.preferences.linkOpeningMode.value)
        openFailed = !SyllabusLookup.allowed(url) || !LinkOpener.open(context, url, mode.destination(url))
    }

    @Composable
    fun OpenButton(title: String, action: () -> Unit) = ButtonRow(title, Modifier.testTag("syllabus-open"), onClick = action)

    val footer = if (destination is SyllabusDestination.SubjectList) {
        tr("この授業に当てはまる科目が見つからないため、学科の科目一覧を開きます。")
    } else {
        null
    }
    Section(tr("シラバス"), modifier, footer) {
        when (destination) {
            SyllabusDestination.NeedsDepartment -> ListRow(Modifier.testTag("syllabus-needs-department")) {
                Note(tr("設定の「時間割・学習」で「シラバスの学科」を選ぶと、この授業のシラバスを開けます。"))
            }
            is SyllabusDestination.Subject -> OpenButton(tr("シラバスを開く")) { open(destination.url) }
            is SyllabusDestination.Candidates -> OpenButton(tr("シラバスを開く")) { candidates = destination.candidates }
            is SyllabusDestination.NeedsData -> {
                ListRow(Modifier.testTag("syllabus-needs-data")) {
                    val warning = data.syllabus.storedReadWarning
                    if (warning != null) InlineWarning(warning)
                    else Note(tr("シラバスの科目データが未取得です。取得すると、この授業のシラバスを開けます。"))
                }
                if (syllabus.failed && data.syllabus.storedReadWarning == null) {
                    syllabus.message?.let { ListRow { InlineWarning(it) } }
                }
                if (syllabus.busy) LoadingRow(tr("取得中⋯"))
                ButtonRow(tr("シラバスの科目データを取得"), enabled = !syllabus.busy) {
                    scope.launch { data.syllabus.refresh(force = true) }
                }
                OpenButton(tr("科目一覧を開く")) { open(destination.url) }
            }
            is SyllabusDestination.SubjectList -> OpenButton(tr("科目一覧を開く")) { open(destination.url) }
        }
    }

    candidates?.let { list ->
        CandidateDialog(list, dismiss = { candidates = null }) {
            candidates = null
            open(it.url)
        }
    }
    if (openFailed) OpenFailedDialog(tr("シラバスを開けませんでした"), message = null) { openFailed = false }
}

@Composable
private fun Note(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun CandidateDialog(
    candidates: List<SyllabusDestination.Candidate>, dismiss: () -> Unit, choose: (SyllabusDestination.Candidate) -> Unit,
) = AlertDialog(
    onDismissRequest = dismiss,
    confirmButton = { TextButton(onClick = dismiss) { Text(tr("キャンセル")) } },
    title = { Text(tr("開く科目を選択")) },
    text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            candidates.forEach { candidate -> ButtonRow(candidate.label) { choose(candidate) } }
        }
    },
)

/** The 「シラバスの学科」 row of Settings. Changing it needs no download. */
@Composable
fun SyllabusDepartmentPicker(modifier: Modifier = Modifier) {
    val preference = LocalApplicationData.current.preferences.syllabusDepartmentID
    val selected by preference.flow.collectAsStateWithLifecycle()
    // The names come from the school and are not translated.
    PickerRow(
        tr("シラバスの学科"),
        options = listOf("") + SyllabusLinkPolicy.departments.map { it.id },
        selected = selected,
        label = { id -> SyllabusLinkPolicy.departments.firstOrNull { it.id == id }?.name ?: tr("学科を選択しない") },
        modifier = modifier.testTag("syllabus-department"),
    ) { preference.value = it }
}
