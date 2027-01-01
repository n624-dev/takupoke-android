package jp.n624.takupoke.android.study

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import jp.n624.takupoke.android.links.LinkOpener
import jp.n624.takupoke.android.links.OpenFailedDialog
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.android.shell.Navigator
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.LinkOpeningMode
import jp.n624.takupoke.core.syllabus.SyllabusDepartmentData
import jp.n624.takupoke.core.syllabus.SyllabusEntry
import jp.n624.takupoke.core.syllabus.SyllabusLookup

internal fun Navigator.openSubject(entry: SyllabusEntry) = push("syllabus/subject") { SyllabusSubjectView(entry) }

/** One subject as written in the syllabus: the same page from the list, the search and a lesson. */
@Composable
fun SyllabusSubjectView(entry: SyllabusEntry) = FormScreen(tr("科目詳細"), Modifier.testTag("syllabus-detail")) {
    val subject = entry.subject
    val navigator = LocalNavigator.current
    SelectableText {
        Section {
            ListRow {
                Text(subject.name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                AlteredNote(subject, "name")
            }
            Field(tr("科目番号"), subject.subjectCode, subject, "subjectCode")
            Field(tr("単位"), SyllabusText.joined(subject.creditType, SyllabusText.credits(subject)), subject, "creditType", "credits")
            Field(tr("必修・選択"), subject.requirement, subject, "requirement")
            Field(tr("学年"), SyllabusText.grades(entry), subject, "grades")
            Field(tr("開設期"), subject.term, subject, "term")
            Field(tr("週時間数"), subject.weeklyHours, subject, "weeklyHours")
            Field(tr("授業形態"), subject.classFormat, subject, "classFormat")
            Field(tr("担当教員"), SyllabusText.teachers(subject), subject, "teachers")
        }
        TextSection(tr("概要"), subject.overview, subject, "overview")
        TextSection(tr("教科書"), subject.textbook, subject, "textbook")
    }
    val hasPlan = subject.plan.isNotEmpty() || subject.isAltered("plan")
    val hasEvaluation = subject.evaluation.isShown || subject.goals.isNotBlank() || subject.rubric.isShown ||
        subject.isAltered("evaluation", "goals", "rubric")
    val hasMethod = subject.method.isNotBlank() || subject.notes.isNotBlank() || subject.isAltered("method", "notes")
    if (hasPlan || hasEvaluation || hasMethod) {
        Section {
            if (hasPlan) {
                NavigationRow(tr("授業計画"), Modifier.testTag("syllabus-plan")) {
                    navigator.push("syllabus/plan") { PlanView(subject) }
                }
            }
            if (hasEvaluation) {
                NavigationRow(tr("評価"), Modifier.testTag("syllabus-evaluation")) {
                    navigator.push("syllabus/evaluation") { EvaluationView(subject) }
                }
            }
            if (hasMethod) {
                NavigationRow(tr("進め方・注意点"), Modifier.testTag("syllabus-method")) {
                    navigator.push("syllabus/method") { MethodView(subject) }
                }
            }
        }
    }
    SiteSection(entry)
}

@Composable
private fun SiteSection(entry: SyllabusEntry) {
    val context = LocalContext.current
    val setting = LocalApplicationData.current.preferences.linkOpeningMode
    var openFailed by remember { mutableStateOf(false) }
    Section(footer = JapaneseDateDisplay.schoolYear(entry.openingYear)) {
        ButtonRow(tr("高専Webシラバスで開く"), Modifier.testTag("syllabus-site")) {
            val url = entry.url?.takeIf(SyllabusLookup::allowed)
            openFailed = url == null || !LinkOpener.open(context, url, LinkOpeningMode.of(setting.value).destination(url))
        }
    }
    if (openFailed) OpenFailedDialog(tr("シラバスを開けませんでした"), message = null) { openFailed = false }
}

@Composable
private fun PlanView(subject: SyllabusDepartmentData.Subject) = FormScreen(tr("授業計画")) {
    SelectableText {
        weeksByQuarter(subject.plan).forEach { rows ->
            Section(SyllabusText.joined(rows.first().term, rows.first().quarter).ifEmpty { null }) {
                rows.forEachIndexed { index, row ->
                    if (index > 0) RowDivider()
                    PlanRow(row)
                }
            }
        }
        AlteredNote(subject, "plan", modifier = Modifier.padding(horizontal = 16.dp))
    }
}

/** The rows in page order, divided where the term or the quarter changes. */
private fun weeksByQuarter(plan: List<SyllabusDepartmentData.PlanRow>): List<List<SyllabusDepartmentData.PlanRow>> {
    val groups = mutableListOf<MutableList<SyllabusDepartmentData.PlanRow>>()
    for (row in plan) {
        val last = groups.lastOrNull()?.last()
        if (last != null && last.term == row.term && last.quarter == row.quarter) groups.last() += row
        else groups += mutableListOf(row)
    }
    return groups
}

@Composable
private fun PlanRow(row: SyllabusDepartmentData.PlanRow) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall
    val texts = @Composable {
        if (row.content.isNotBlank()) Text(row.content)
        if (row.goal.isNotBlank()) {
            Text(tr("目標"), style = small, color = quiet)
            Text(row.goal, style = MaterialTheme.typography.bodyMedium)
        }
    }
    val modifier = Modifier.semantics(mergeDescendants = true) {}
    // The largest texts leave no room for a column of weeks.
    if (row.week.isBlank() || LocalDensity.current.fontScale >= 1.5f) {
        ListRow(modifier) {
            if (row.week.isNotBlank()) Text(row.week, color = quiet)
            texts()
        }
    } else {
        ListRow(modifier) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(row.week, Modifier.widthIn(min = 44.dp), color = quiet)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) { texts() }
            }
        }
    }
}

@Composable
private fun EvaluationView(subject: SyllabusDepartmentData.Subject) = FormScreen(tr("評価")) {
    SelectableText {
        TableSection(tr("割合"), subject.evaluation, subject, "evaluation")
        TextSection(tr("到達目標"), subject.goals, subject, "goals")
        TableSection(tr("ルーブリック"), subject.rubric, subject, "rubric", valuesBelow = true)
    }
}

@Composable
private fun MethodView(subject: SyllabusDepartmentData.Subject) = FormScreen(tr("進め方・注意点")) {
    SelectableText {
        TextSection(tr("進め方"), subject.method, subject, "method")
        TextSection(tr("注意点"), subject.notes, subject, "notes")
    }
}

@Composable
private fun SelectableText(content: @Composable ColumnScope.() -> Unit) = SelectionContainer {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(20.dp), content = content)
}

@Composable
private fun RowDivider() = HorizontalDivider(Modifier.padding(horizontal = 16.dp))

/** Under every text that differs from the public syllabus. [fields] are the names of what is shown above it. */
@Composable
internal fun AlteredNote(subject: SyllabusDepartmentData.Subject, vararg fields: String, modifier: Modifier = Modifier) {
    val altered = fields.firstOrNull { it in subject.alteredFields } ?: return
    Text(
        tr("原文から一部を変更しています。「高専Webシラバスで開く」から原文を読めます。"),
        modifier.testTag("syllabus-altered-$altered"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Whether one of [fields] differs from the public syllabus. Such a field is named even when nothing of it is left. */
private fun SyllabusDepartmentData.Subject.isAltered(vararg fields: String) = fields.any { it in alteredFields }

/** With an empty [value], only the title and the note. */
@Composable
private fun Field(title: String, value: String, subject: SyllabusDepartmentData.Subject, vararg fields: String) {
    if (value.isBlank() && !subject.isAltered(*fields)) return
    ListRow {
        if (value.isBlank()) Text(title, color = MaterialTheme.colorScheme.onSurfaceVariant) else TitledValue(title, value)
        AlteredNote(subject, *fields)
    }
}

@Composable
private fun TextSection(title: String, text: String, subject: SyllabusDepartmentData.Subject, field: String) {
    if (text.isBlank() && !subject.isAltered(field)) return
    Section(title) {
        ListRow {
            if (text.isNotBlank()) Text(text)
            AlteredNote(subject, field)
        }
    }
}

/** A row with only a name says nothing. */
private val SyllabusDepartmentData.Row.isShown get() = values.any { it.isNotBlank() }
private val SyllabusDepartmentData.Table.isShown get() = rows.any { it.isShown }

/**
 * Every row of the table with its columns below each other, so nothing scrolls sideways.
 * With [valuesBelow] every value stands below its column name, for columns of sentences.
 */
@Composable
private fun TableSection(
    title: String, table: SyllabusDepartmentData.Table, subject: SyllabusDepartmentData.Subject, field: String, valuesBelow: Boolean = false,
) {
    if (!table.isShown && !subject.isAltered(field)) return
    Section(title) {
        table.rows.filter { it.isShown }.forEachIndexed { index, row ->
            if (index > 0) RowDivider()
            ListRow {
                if (row.name.isNotBlank()) {
                    Text(row.name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                }
                row.values.forEachIndexed { column, value ->
                    if (value.isNotBlank()) TitledValue(table.columns.getOrElse(column) { "" }, value, valuesBelow)
                }
            }
        }
        AlteredNote(subject, field, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
    }
}

/** A short value stands beside its title, any other below it. With [alwaysBelow] every value stands below. */
@Composable
private fun TitledValue(title: String, value: String, alwaysBelow: Boolean = false) {
    if (title.isBlank()) return Text(value)
    val singleLine = '\n' !in title && '\n' !in value
    Layout(
        content = {
            Text(title, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value)
        },
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
    ) { (first, second), constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val needed = first.maxIntrinsicWidth(Constraints.Infinity) + 16.dp.roundToPx() + second.maxIntrinsicWidth(Constraints.Infinity)
        val beside = !alwaysBelow && singleLine && needed <= constraints.maxWidth
        val name = first.measure(loose)
        val text = second.measure(loose)
        layout(constraints.maxWidth, if (beside) maxOf(name.height, text.height) else name.height + text.height) {
            name.placeRelative(0, 0)
            if (beside) text.placeRelative(constraints.maxWidth - text.width, 0) else text.placeRelative(0, name.height)
        }
    }
}
