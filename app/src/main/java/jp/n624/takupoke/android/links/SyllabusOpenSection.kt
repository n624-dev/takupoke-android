package jp.n624.takupoke.android.links

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.net.URI
import java.time.LocalDate
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.android.shell.PickerRow
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.android.study.openSubject
import jp.n624.takupoke.android.study.syllabusLibrary
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.LinkOpeningMode
import jp.n624.takupoke.core.links.SyllabusLinkPolicy
import jp.n624.takupoke.core.syllabus.SyllabusLessonMatch
import jp.n624.takupoke.core.syllabus.SyllabusLookup
import jp.n624.takupoke.core.syllabus.match

/** Leads from a lesson to its subject in the syllabus. Without syllabus data it shows nothing. */
@Composable
fun SyllabusOpenSection(subject: String, className: String, date: LocalDate, modifier: Modifier = Modifier) {
    val data = LocalApplicationData.current
    val navigator = LocalNavigator.current
    LaunchedEffect(data) { data.syllabusDepartment.refresh() }
    val current by data.syllabusScope.collectAsStateWithLifecycle()
    val library = syllabusLibrary(remember(className, date, current) { data.syllabusScope(className, date) }) ?: return
    val match = remember(subject, className, library) { SyllabusLookup.match(subject, className, library) }
    val context = LocalContext.current
    var candidates by remember(match) { mutableStateOf<List<SyllabusLessonMatch.Candidate>?>(null) }
    var openFailed by remember { mutableStateOf(false) }

    fun open(url: URI) {
        val mode = LinkOpeningMode.of(data.preferences.linkOpeningMode.value)
        openFailed = !SyllabusLookup.allowed(url) || !LinkOpener.open(context, url, mode.destination(url))
    }

    val footer = if (match is SyllabusLessonMatch.SubjectList) {
        tr("この授業に当てはまる科目が見つからないため、学科の科目一覧を開きます。")
    } else {
        null
    }
    Section(tr("シラバス"), modifier, footer) {
        val tag = Modifier.testTag("syllabus-open")
        when (match) {
            is SyllabusLessonMatch.Subject -> NavigationRow(tr("シラバスを開く"), tag) { navigator.openSubject(match.entry) }
            is SyllabusLessonMatch.Candidates -> NavigationRow(tr("シラバスを開く"), tag) { candidates = match.candidates }
            is SyllabusLessonMatch.SubjectList -> ButtonRow(tr("科目一覧を開く"), tag) { open(match.url) }
        }
    }

    candidates?.let { list ->
        CandidateDialog(list, dismiss = { candidates = null }) {
            candidates = null
            navigator.openSubject(it.entry)
        }
    }
    if (openFailed) OpenFailedDialog(tr("シラバスを開けませんでした"), message = null) { openFailed = false }
}

@Composable
private fun CandidateDialog(
    candidates: List<SyllabusLessonMatch.Candidate>, dismiss: () -> Unit, choose: (SyllabusLessonMatch.Candidate) -> Unit,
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
