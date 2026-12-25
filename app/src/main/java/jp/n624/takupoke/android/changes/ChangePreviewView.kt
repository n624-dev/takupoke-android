package jp.n624.takupoke.android.changes

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.PickerRow
import jp.n624.takupoke.core.changes.ChangeEditTable
import jp.n624.takupoke.core.changes.ChangeIssueGroup
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.changes.ChangeResolution
import jp.n624.takupoke.core.changes.ChangeReviewGroup
import jp.n624.takupoke.core.changes.ChangeRowEdit
import jp.n624.takupoke.core.changes.ChangeUnresolvedTargets
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.changes.normalizedDate
import jp.n624.takupoke.core.changes.resolution
import jp.n624.takupoke.core.changes.summary
import jp.n624.takupoke.core.changes.values
import jp.n624.takupoke.core.changes.weekdayComparison
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.ChangePresentation
import jp.n624.takupoke.core.materials.FileOperationOutcome
import jp.n624.takupoke.core.special.TimetableDisplayText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The timetable changes the unsaved corrections would give, without the rows that still need a decision. */
@Composable
internal fun ChangePreviewView(
    table: ChangeEditTable,
    edits: Map<Int, ChangeRowEdit>,
    pending: Set<Int>,
    year: Int,
    names: (ScheduleChange) -> ChangePresentation,
    onBack: () -> Unit,
) {
    val outcome by produceState<Result<ChangeResolution>?>(null, table, edits, pending, year) {
        val resolved = withContext(Dispatchers.Default) {
            val draft = edits + pending.associateWith { (edits[it] ?: ChangeRowEdit()).copy(excluded = true) }
            try {
                Result.success(table.resolution(edits = draft, defaultYear = year, check = { ensureActive() }))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Result.failure(error)
            }
        }
        withContext(Dispatchers.Main.immediate) { value = resolved }
    }
    var selectedClass by rememberSaveable { mutableStateOf("") }
    val records = outcome?.getOrNull()?.records.orEmpty()
    val unresolved = outcome?.getOrNull()?.unresolved.orEmpty()
    val classes = (records.map { it.displayClassName } + ChangeUnresolvedTargets.selectableClasses(unresolved)).distinct().sorted()
    val visible = ScheduleChange.distinctSourceRows(records.filter { selectedClass.isEmpty() || it.displayClassName == selectedClass })
    DetailPage(tr("時間割のプレビュー"), onBack) {
        section {
            if (pending.isNotEmpty()) SecondaryText(tr("確認中の%lld行を省いたプレビューです。", pending.size))
            if (outcome == null) LoadingRow(tr("資料を確認中⋯"))
            outcome?.exceptionOrNull()?.let { error ->
                ListRow { InlineWarning(FileOperationOutcome.message(error), Modifier.testTag("change-preview-error")) }
            }
            val shown = unresolved.filter { selectedClass.isEmpty() || it.scope.includes(selectedClass) }
            if (shown.isNotEmpty()) ListRow { ChangePendingWarning(shown, "change-preview-pending-targets") }
            PickerRow(
                tr("クラス"),
                listOf("") + classes,
                selectedClass,
                label = { if (it.isEmpty()) tr("すべて") else TimetableDisplayText.className(it) },
                modifier = Modifier.testTag("change-preview-class"),
            ) { selectedClass = it }
        }
        items(visible.size) { index -> SectionBlock { ChangeRecordFields(visible[index], names(visible[index])) } }
    }
}

/** One decision for several rows that have the same problem or the same saved correction. */
@Composable
internal fun ChangeGroupEditor(
    draft: ChangeEditorDraft,
    group: ChangeIssueGroup,
    title: String,
    onBack: () -> Unit,
    openRow: (Int) -> Unit,
) {
    val table = draft.view.table
    val active = draft.activeRows(group)
    var selected by rememberSaveable(stateSaver = rowSetSaver) { mutableStateOf(emptySet<Int>()) }
    var replacement by rememberSaveable { mutableStateOf("") }
    val targets = selected intersect active
    val finish = { action: ChangeIssueGroup.Action ->
        draft.apply(group, action, targets)
        onBack()
    }
    DetailPage(title, onBack) {
        section {
            BodyText(ChangeReviewGroup.rangeLabel(group.rows))
            if (group.carryover?.offersPriorExclusion == true) BodyText(tr("以前は除外されていました。"))
            val allSelected = active.isNotEmpty() && selected.containsAll(active)
            SelectionRow(tr("すべて選択（%lld行）", active.size), allSelected, active.isNotEmpty(), "change-select-all") {
                selected = if (allSelected) emptySet() else active
            }
            if (group.saved != null) {
                ActionRow(tr("選んだ行のこの修正を解除"), Modifier.testTag("change-undo-selected"), enabled = targets.isNotEmpty()) {
                    finish(ChangeIssueGroup.Action.Undo)
                }
            }
            if (group.code == ChangeParseError.Code.weekdayMismatch) {
                val dated = targets.all { row ->
                    val edit = draft.edit(row)
                    table.normalizedDate(table.values(row, edit, draft.year), row, edit, draft.year) != null
                }
                ActionRow(tr("選んだ行の曜日を補完"), Modifier.testTag("change-derive-selected"), enabled = targets.isNotEmpty() && dated) {
                    finish(ChangeIssueGroup.Action.Weekday)
                }
            }
            val header = table.headers.getOrNull(group.column)
            if (group.code != ChangeParseError.Code.weekdayOnly && header != null) {
                FieldRow(tr("%@の修正値", header), replacement, Modifier.testTag("change-group-value")) { replacement = it }
                ActionRow(
                    tr("選んだ行に入力"),
                    Modifier.testTag("change-enter-selected"),
                    enabled = targets.isNotEmpty() && replacement.isNotBlank(),
                ) { finish(ChangeIssueGroup.Action.Value(replacement)) }
            }
            val carryover = group.carryover
            if (carryover != null) {
                ActionRow(
                    tr(if (carryover.offersPriorExclusion) "選んだ行に以前の除外を適用" else "選んだ行を今回除外"),
                    Modifier.testTag("change-confirm-carryover-exclusion"),
                    enabled = targets.isNotEmpty(),
                ) { finish(ChangeIssueGroup.Action.Exclude) }
            } else if (group.saved != ChangeIssueGroup.Saved.Excluded) {
                ActionRow(tr("選んだ行を除外"), Modifier.testTag("change-exclude-selected"), enabled = targets.isNotEmpty()) {
                    finish(ChangeIssueGroup.Action.Exclude)
                }
            }
        }
        sectionHeader(tr("対象の行"))
        items(group.rows.size, key = { group.rows[it] }) { index ->
            val row = group.rows[index]
            Column {
                SelectionRow(tr("%lld行目を選択", row), row in selected, row in active, "change-select-row-$row") {
                    selected = if (row in selected) selected - row else selected + row
                }
                GroupRowLink(draft, group, row, openRow)
            }
        }
    }
}

@Composable
private fun GroupRowLink(draft: ChangeEditorDraft, group: ChangeIssueGroup, row: Int, openRow: (Int) -> Unit) {
    val table = draft.view.table
    val edit = draft.edit(row)
    NavigationRow(Modifier.testTag("change-editor-row-$row"), onClick = { openRow(row) }) {
        Text(tr("%lld行目を編集", row))
        val count = draft.issues[row]?.size ?: 0
        if (count > 0) Text(tr("要確認%lld項目", count), style = MaterialTheme.typography.bodyMedium)
        if (group.code == ChangeParseError.Code.weekdayMismatch) table.weekdayComparison(row, edit, draft.year)?.let { Text(it) }
        Text(
            table.summary(row, edit, draft.year),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SelectionRow(title: String, selected: Boolean, enabled: Boolean, tag: String, onClick: () -> Unit) {
    Row(
        Modifier.testTag(tag).fillMaxWidth()
            .toggleable(selected, enabled = enabled, role = Role.Checkbox) { onClick() }
            .heightIn(min = 48.dp).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f))
        Checkbox(selected, null, enabled = enabled)
    }
}
