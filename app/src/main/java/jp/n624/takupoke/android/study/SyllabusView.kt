package jp.n624.takupoke.android.study

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.math.BigDecimal
import jp.n624.takupoke.android.links.SearchField
import jp.n624.takupoke.android.links.listHeader
import jp.n624.takupoke.android.links.listNote
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.ScreenScaffold
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.LinkSearch
import jp.n624.takupoke.core.syllabus.SyllabusDepartmentData
import jp.n624.takupoke.core.syllabus.SyllabusEntry
import jp.n624.takupoke.core.syllabus.SyllabusLibrary
import jp.n624.takupoke.core.syllabus.SyllabusScope
import jp.n624.takupoke.core.syllabus.advancedCourseGrade
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The syllabus to show for [scope], or null without data. */
@Composable
internal fun syllabusLibrary(scope: SyllabusScope): SyllabusLibrary? {
    val model = LocalApplicationData.current.syllabusDepartment
    val state by model.state.collectAsStateWithLifecycle()
    return remember(model, state, scope) { model.library(scope) }
}

internal object SyllabusText {
    /** In this department the grades 1 and 2 are the years of the advanced course. */
    private const val advancedDepartment = "38"

    fun grade(grade: Int, departmentID: String): String =
        if (departmentID == advancedDepartment) advancedCourseGrade(grade) else tr("%lld年", grade)

    fun grades(entry: SyllabusEntry): String =
        entry.subject.grades.joinToString(tr("・")) { grade(it, entry.departmentId) }

    fun teachers(subject: SyllabusDepartmentData.Subject): String =
        subject.teachers.filter { it.isNotBlank() }.joinToString(tr("、"))

    fun credits(subject: SyllabusDepartmentData.Subject): String =
        tr("%@単位", BigDecimal.valueOf(subject.credits).stripTrailingZeros().toPlainString())

    /** The parts that are not empty. */
    fun joined(vararg parts: String): String = parts.filter { it.isNotBlank() }.joinToString(tr("・"))
}

private class CompletedSearch(val query: String, val library: SyllabusLibrary, val entries: List<SyllabusEntry>)

/** The subjects of the user's department and grade. Another grade is shown until the page is closed. */
@Composable
fun SyllabusView() {
    val data = LocalApplicationData.current
    val scope by data.syllabusScope.collectAsStateWithLifecycle()
    val library = syllabusLibrary(scope)
    LaunchedEffect(data) { data.syllabusDepartment.refresh() }
    var query by rememberSaveable { mutableStateOf("") }
    val normalized = remember(query) { LinkSearch.normalize(query) }
    var completed by remember { mutableStateOf<CompletedSearch?>(null) }
    LaunchedEffect(normalized, library) {
        completed = if (normalized.isEmpty() || library == null) null
        else CompletedSearch(normalized, library, withContext(Dispatchers.Default) { library.search(query) })
    }
    // A choice made for another class is forgotten.
    var chosenGrade by rememberSaveable(scope.departmentID, scope.gradeInDepartment) { mutableStateOf<Int?>(null) }

    ScreenScaffold(tr("シラバス"), Modifier.testTag("syllabus-page")) { padding ->
        if (library == null) return@ScreenScaffold
        Column(Modifier.fillMaxSize().padding(padding)) {
            SearchField(query, tr("科目を検索"), Modifier.testTag("syllabus-search")) { query = it }
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                if (normalized.isEmpty()) {
                    val grade = listOf(chosenGrade, scope.gradeInDepartment).firstOrNull { it != null && it in library.grades }
                    gradeSubjects(library, grade, scope) { chosenGrade = it }
                    return@LazyColumn
                }
                val found = completed?.takeIf { it.query == normalized && it.library === library }?.entries
                when {
                    found == null -> item { LoadingRow(tr("検索中⋯")) }
                    found.isEmpty() -> listNote(tr("見つかりませんでした。"))
                    else -> items(found, key = { it.id }) { SyllabusSubjectRow(it, ofAllGrades = true) }
                }
            }
        }
    }
}

/** [grade] is null when the department has no subject of the user's grade: the user chooses one. */
private fun LazyListScope.gradeSubjects(library: SyllabusLibrary, grade: Int?, scope: SyllabusScope, choose: (Int) -> Unit) {
    if (library.grades.any { it != scope.gradeInDepartment }) {
        item(key = "grades") { GradeChips(library.grades, grade, scope.departmentID.orEmpty(), choose) }
    }
    if (grade == null) return
    library.entries(grade).groupBy { it.subject.category.trim() }.forEach { (category, entries) ->
        if (category.isNotEmpty()) listHeader(category)
        items(entries, key = { it.id }, contentType = { "subject" }) { SyllabusSubjectRow(it, ofAllGrades = false) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GradeChips(grades: List<Int>, selected: Int?, departmentID: String, choose: (Int) -> Unit) = FlowRow(
    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
) {
    grades.forEach { grade ->
        FilterChip(
            selected = grade == selected,
            onClick = { choose(grade) },
            label = { Text(SyllabusText.grade(grade, departmentID)) },
            modifier = Modifier.testTag("syllabus-grade-$grade"),
        )
    }
}

/** One subject of a list. Rows from [ofAllGrades] name their grades. */
@Composable
internal fun SyllabusSubjectRow(entry: SyllabusEntry, ofAllGrades: Boolean) {
    val navigator = LocalNavigator.current
    val subject = entry.subject
    val teachers = SyllabusText.teachers(subject)
    val details = if (ofAllGrades) SyllabusText.joined(SyllabusText.grades(entry), subject.requirement, teachers)
    else SyllabusText.joined(subject.requirement, SyllabusText.credits(subject), teachers)
    Row(
        Modifier.fillMaxWidth().testTag("syllabus-subject-${subject.subjectCode}")
            .clickable(role = Role.Button) { navigator.openSubject(entry) }
            .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(subject.name)
            if (details.isNotEmpty()) {
                Text(details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (ofAllGrades) AlteredNote(subject, "name", "grades", "requirement", "teachers")
            else AlteredNote(subject, "name", "category", "requirement", "credits", "teachers")
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
    }
}
