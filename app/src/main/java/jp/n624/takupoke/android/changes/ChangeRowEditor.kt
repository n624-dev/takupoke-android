package jp.n624.takupoke.android.changes

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.ToggleRow
import jp.n624.takupoke.core.changes.ChangeEdits
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.changes.ChangeRowEdit
import jp.n624.takupoke.core.changes.displayCell
import jp.n624.takupoke.core.changes.displayDate
import jp.n624.takupoke.core.changes.normalizedDate
import jp.n624.takupoke.core.changes.values
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr

private fun isDate(header: String) = ChangeNormalizer.text(header) == ChangeNormalizer.dateHeader

/** Replaces one field. A new date fills in its weekday unless the printed weekday was chosen. */
internal fun ChangeRowEdit.entering(value: String, column: Int, header: String): ChangeRowEdit {
    val entered = copy(values = values + (column to value))
    return when {
        ChangeNormalizer.isWeekdayHeader(header) -> entered.chooseDateDerivedWeekday(false)
        isDate(header) && keepPrintedWeekday != true -> entered.copy(deriveWeekday = true)
        else -> entered
    }
}

@Composable
internal fun ChangeRowEditor(draft: ChangeEditorDraft, row: Int, onBack: () -> Unit) {
    val table = draft.view.table
    val edit = draft.edit(row)
    DetailPage(tr("%lld行目", row), onBack, listTag = "change-editor-form-$row") {
        if (row in draft.view.conflicts) {
            section(tr("同じ内容の行の確認")) {
                val original = table.original(row)
                draft.view.previous.filter { it.original == original }.forEach { PriorEdit(draft, row, it) }
                ActionRow(tr("この行の入力を使う")) { draft.resolveConflict(row) }
            }
        }
        val problems = draft.issues[row].orEmpty()
        if (problems.isNotEmpty()) {
            section(tr("確認する項目")) {
                problems.forEach { problem -> ListRow { InlineWarning(problemLabel(table.headers, problem)) } }
            }
        }
        sectionHeader(tr("元の記載と訂正"))
        items(table.headers.size, key = { "field-$it" }) { column -> CellEditor(draft, row, column) }
        section {
            if (table.headers.any(ChangeNormalizer::isWeekdayHeader)) {
                ToggleRow(tr("曜日を日付から補完"), edit.deriveWeekday, Modifier.testTag("change-derive-weekday")) { derive ->
                    draft.update(row) { it.chooseDateDerivedWeekday(derive) }
                }
            }
            ToggleRow(tr("この行を除外"), edit.excluded, Modifier.testTag("change-exclude-row")) { excluded ->
                draft.update(row) { it.copy(excluded = excluded) }
            }
            ActionRow(tr("この行を元のファイルの値に戻す")) { draft.resetRow(row) }
        }
    }
}

@Composable
private fun CellEditor(draft: ChangeEditorDraft, row: Int, column: Int) {
    val table = draft.view.table
    val edit = draft.edit(row)
    val header = table.headers[column]
    val original = table.rows[row - 1].getOrElse(column) { "" }
    Column {
        ListRow {
            Text(header, style = MaterialTheme.typography.titleSmall)
            val shown = if (original.isEmpty()) {
                tr("元のファイルは空欄")
            } else {
                tr("元のファイル　%@", table.displayCell(row, column, year = draft.year, dateFallback = tr("月日を確認")))
            }
            Text(shown, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val values = table.values(row, edit, draft.year)
        val modifier = Modifier.testTag("change-editor-field-$column")
        val enter: (String) -> Unit = { value -> draft.update(row) { it.entering(value, column, header) } }
        if (isDate(header)) {
            val english = JapaneseDateDisplay.isEnglish(JapaneseDateDisplay.locale)
            val shown = if (english) table.normalizedDate(values, row, edit, draft.year) else table.displayDate(values, row, edit, draft.year)
            EditableMonthDay(shown.orEmpty(), modifier, enter)
        } else {
            FieldRow(tr("修正値"), values[column], modifier, onChange = enter)
        }
        if (table.cellIssues[row]?.get(column) != null && column !in edit.values) {
            ActionRow(tr("この値で確定")) { draft.update(row) { it.copy(values = it.values + (column to original)) } }
        }
    }
}

/** A correction saved for the same original row before the file was updated. */
@Composable
private fun PriorEdit(draft: ChangeEditorDraft, row: Int, entry: ChangeEdits.Entry) {
    val usable = draft.view.table.priorEdit(entry, row, draft.year)
    PriorEditFields(entry)
    ActionRow(tr("以前の%lld行目の修正を使う", entry.row), enabled = usable != null) {
        if (usable != null) {
            draft.update(row) { usable }
            draft.resolveConflict(row)
        }
    }
    if (usable == null) {
        ListRow { InlineWarning(tr("以前の修正を適用する列を確認できません。現在の項目に修正値を入力してください。")) }
    }
}

@Composable
internal fun PriorEditFields(entry: ChangeEdits.Entry) {
    if (entry.edit.excluded) BodyText(tr("除外"))
    if (entry.edit.deriveWeekday) BodyText(tr("曜日を日付から補完"))
    entry.edit.values.keys.sorted().forEach { column ->
        LabeledContent(
            entry.valueLabels?.get(column) ?: tr("列%lld", column + 1),
            entry.displayValue(column, edited = true, dateFallback = tr("月日を確認"), displayLocale = JapaneseDateDisplay.locale),
        )
    }
}

@Composable
internal fun FieldRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    numeric: Boolean = false,
    enabled: Boolean = true,
    onChange: (String) -> Unit,
) {
    ListRow {
        OutlinedTextField(
            value, onChange, modifier.fillMaxWidth(),
            enabled = enabled,
            label = { Text(label) },
            keyboardOptions = if (numeric) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
        )
    }
}

/** Shows a readable date, but leaves the typed text alone while it is being entered. */
@Composable
private fun EditableMonthDay(value: String, modifier: Modifier, onChange: (String) -> Unit) {
    var typed by remember { mutableStateOf<String?>(null) }
    FieldRow(tr("月日を入力"), typed ?: value, modifier.onFocusChanged { typed = if (it.isFocused) typed ?: value else null }) {
        typed = it
        onChange(it)
    }
}
