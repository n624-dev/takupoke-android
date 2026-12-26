package jp.n624.takupoke.android.changes

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import jp.n624.takupoke.android.shell.DisclosureGroup
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.PickerRow
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeIssueGroup
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.changes.ChangeReviewGroup
import jp.n624.takupoke.core.changes.ChangeRowEdit
import jp.n624.takupoke.core.changes.ChangeWorkbookReview
import jp.n624.takupoke.core.changes.ChangeWorkbookVerification
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.changes.displayCell
import jp.n624.takupoke.core.changes.summary
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.ChangePresentation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** What the editor needs to know about the running material operation. */
internal data class ChangeEditorStatus(
    val analysis: ChangeAnalysis? = null,
    val busy: Boolean = false,
    val cancellationRequested: Boolean = false,
    /** The last operation failed for the current file. */
    val failureMessage: String? = null,
    /** The file or year changed, so this review can no longer be saved. */
    val actionFailure: String? = null,
)

internal class ChangeEditorActions(
    val openSheet: (sheet: String, headerRow: Int?) -> Unit = { _, _ -> },
    /** Starts saving, or returns why it cannot start. */
    val save: (ChangeWorkbookReview, Map<Int, ChangeRowEdit>) -> String? = { _, _ -> null },
    val cancelOperation: () -> Unit = {},
    val dismiss: () -> Unit = {},
)

/** Review and personal correction of the change workbook. Corrections reach the timetable only through 「反映する」. */
@Composable
internal fun ChangeWorkbookEditorView(
    draft: ChangeEditorDraft,
    status: ChangeEditorStatus,
    actions: ChangeEditorActions,
    names: (ScheduleChange) -> ChangePresentation,
) {
    val busy by rememberUpdatedState(status.busy)
    val close = { if (!busy && !draft.saving) actions.dismiss() }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface { EditorPages(draft, status, actions, close, names) }
    }
}

@Composable
private fun EditorPages(
    draft: ChangeEditorDraft,
    status: ChangeEditorStatus,
    actions: ChangeEditorActions,
    close: () -> Unit,
    names: (ScheduleChange) -> ChangePresentation,
) {
    val input = draft.input
    val snapshot = draft.view
    LaunchedEffect(draft, input) {
        if (draft.isVerified) return@LaunchedEffect
        // Let a sequence of keystrokes finish before rescanning the workbook.
        if (draft.path.lastOrNull() is EditorPage.Row) delay(300)
        val result = withContext(Dispatchers.Default) {
            ChangeWorkbookVerification.evaluate(snapshot, input.edits, draft.year) { ensureActive() }
        }
        // Not every caller of a composition resumes on the main thread; the draft is drawn there.
        withContext(Dispatchers.Main.immediate) { draft.accept(result, input) }
    }

    val states = rememberSaveableStateHolder()
    fun key(depth: Int) = "${draft.documentID}-$depth"
    val pop: () -> Unit = {
        if (!draft.saving && draft.path.isNotEmpty()) {
            states.removeState(key(draft.path.size))
            draft.path.removeAt(draft.path.lastIndex)
        }
    }
    BackHandler(enabled = draft.path.isNotEmpty()) { pop() }
    val open: (EditorPage) -> Unit = { if (!draft.saving) draft.path.add(it) }

    states.SaveableStateProvider(key(draft.path.size)) {
        when (val page = draft.path.lastOrNull()) {
            null -> EditorRoot(draft, status, actions, close, open)
            EditorPage.Edited -> DetailPage(tr("修正済み"), pop) {
                items(draft.savedGroups) { group -> GroupLink(draft, group, "change-saved-", open) }
            }
            EditorPage.All -> DetailPage(tr("すべての行"), pop) {
                val rows = draft.view.table.rowIDs
                items(rows.size, key = { rows[it] }) { RowLink(draft, rows[it], open) }
            }
            EditorPage.Preview -> ChangePreviewView(
                table = draft.view.table,
                edits = draft.edits,
                pending = draft.issues.filterValues { problems -> problems.any { it.code != ChangeParseError.Code.unknownAll } }.keys +
                    draft.view.conflicts,
                year = draft.year,
                names = names,
                onBack = pop,
            )
            is EditorPage.Row -> ChangeRowEditor(draft, page.row, pop)
            is EditorPage.Group -> ChangeGroupEditor(draft, page.group, groupTitle(draft, page.group), pop) { open(EditorPage.Row(it)) }
        }
    }
}

@Composable
private fun EditorRoot(
    draft: ChangeEditorDraft,
    status: ChangeEditorStatus,
    actions: ChangeEditorActions,
    close: () -> Unit,
    open: (EditorPage) -> Unit,
) {
    val view = draft.view
    val pending = draft.pending
    val saving = draft.saving
    DetailPage(
        title = tr("内容を確認・修正"),
        onBack = close,
        navigationIcon = { TextButton(close, enabled = !status.busy && !saving) { Text(tr("閉じる")) } },
        actions = {
            Button(
                { if (draft.canApply) draft.confirming = true },
                Modifier.padding(end = 8.dp).testTag("change-apply"),
                enabled = draft.canApply && !status.busy && status.actionFailure == null,
            ) { Text(tr("反映する")) }
        },
    ) {
        if (saving) {
            section { EditorProgress(status, actions) }
            return@DetailPage
        }
        section {
            status.analysis?.let { BodyText(savedResultText(it)) }
            BodyText(tr("修正は「反映する」を押すまで時間割に反映されません。"))
            if (pending.isNotEmpty()) {
                Text(
                    tr("あと%lld行の確認が必要です。", pending.size),
                    rowModifier.testTag("change-pending-row-count"),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
        }
        section {
            (draft.saveError ?: draft.result?.error ?: status.failureMessage ?: status.actionFailure)?.let { message ->
                ListRow { InlineWarning(message, Modifier.testTag("change-review-operation-warning")) }
            }
            if (status.busy) EditorProgress(status, actions)
            if (view.requiresLayoutConfirmation) BodyText(tr("対象シートと見出しを確認してください。"))
            LayoutSettings(draft, status.busy, actions)
        }
        if (pending.isNotEmpty()) {
            sectionHeader(tr("確認が必要な行（%lld行）", pending.size))
            val groups = draft.groups
            items(groups.size) { GroupLink(draft, groups[it], "change-group-", open) }
            val grouped = groups.filter { it.carryover != null }.flatMap { it.rows }.toSet()
            val conflicts = (view.conflicts - grouped).sorted()
            items(conflicts.size) { RowLink(draft, conflicts[it], open) }
        }
        draft.suggestions?.let { group ->
            section(tr("日付から補完できる項目")) {
                NavigationRow(tr("空欄の曜日（%lld行）", group.rows.size), Modifier.testTag("change-suggestions")) { open(EditorPage.Group(group)) }
            }
        }
        section {
            if (draft.editedRows.isNotEmpty()) {
                NavigationRow(tr("修正済み（%lld行）", draft.editedRows.size), Modifier.testTag("change-edited-rows")) { open(EditorPage.Edited) }
            }
            NavigationRow(tr("すべての行")) { open(EditorPage.All) }
            NavigationRow(tr("時間割のプレビュー"), enabled = !view.requiresLayoutConfirmation) { open(EditorPage.Preview) }
        }
        if (view.previous.isNotEmpty()) {
            sectionHeader(tr("更新前の個人修正"))
            items(view.previous.size) { index ->
                val entry = view.previous[index]
                DisclosureGroup(tr("以前の%lld行目", entry.row)) {
                    val original = entry.original.values.indices.filter { entry.original.values[it].isNotEmpty() }
                        .joinToString(" ・ ") { entry.displayValue(it, edited = false, dateFallback = tr("月日を確認")) }
                    BodyText(original)
                    PriorEditFields(entry)
                    ActionRow(tr("この履歴を削除"), destructive = true) { draft.removePrevious(index) }
                }
            }
        }
    }
    if (draft.confirming) ApplyConfirmation(draft, actions)
}

@Composable
private fun EditorProgress(status: ChangeEditorStatus, actions: ChangeEditorActions) {
    LoadingRow(
        tr(if (status.cancellationRequested) "中止して処理の終了を待っています⋯" else "資料を確認中⋯"),
        cancel = actions.cancelOperation.takeUnless { status.cancellationRequested },
    )
}

private fun savedResultText(analysis: ChangeAnalysis): String = when {
    !analysis.isPartial -> tr("前回の正常結果を表示中です。")
    analysis.records.isEmpty() -> tr("対象クラスを確認中です。")
    else -> tr("確認できた範囲は反映済みです。")
}

@Composable
private fun ApplyConfirmation(draft: ChangeEditorDraft, actions: ChangeEditorActions) {
    val skipped = draft.edits.filterValues { it.excluded }.keys.toList()
    val pendingRows = draft.result?.pendingTargetRows ?: 0
    val message = when {
        pendingRows > 0 -> tr("確認できた範囲を時間割に反映します。%lld行に対象クラスの確認が残ります。", pendingRows)
        draft.result?.recordCount == 0 -> tr("すべての行を除外し、時間割変更を0件として反映します。")
        skipped.isEmpty() -> tr("確認した内容で時間割を更新します。")
        else -> tr("除外する行：%@", ChangeReviewGroup.rangeLabel(skipped))
    }
    AlertDialog(
        onDismissRequest = { draft.confirming = false },
        title = { Text(tr("個人修正を反映しますか？")) },
        text = { Text(message) },
        confirmButton = {
            TextButton({
                draft.confirming = false
                if (draft.canApply && draft.path.isEmpty()) {
                    draft.saving = true
                    draft.saveError = actions.save(draft.reviewToSave, draft.edits)
                    if (draft.saveError != null) draft.saving = false
                }
            }, Modifier.testTag("change-apply-confirm")) { Text(tr("反映する")) }
        },
        dismissButton = { TextButton({ draft.confirming = false }) { Text(tr("キャンセル")) } },
    )
}

@Composable
private fun LayoutSettings(draft: ChangeEditorDraft, busy: Boolean, actions: ChangeEditorActions) {
    val view = draft.view
    ControlledDisclosureGroup(
        tr("シート・見出しの設定"),
        expanded = view.requiresLayoutConfirmation || draft.layoutOpened,
        onExpandedChange = { if (!draft.saving) draft.layoutOpened = it },
        modifier = Modifier.testTag("change-layout-settings"),
    ) {
        if (view.sheets.size > 1) {
            PickerRow(tr("対象シート"), view.sheets, view.table.sheet, label = { it }, enabled = !busy) {
                if (!draft.saving && it != view.table.sheet) actions.openSheet(it, null)
            }
        } else {
            LabeledContent(tr("シート"), view.table.sheet)
        }
        FieldRow(tr("見出しの行番号"), draft.headerNumber, Modifier.testTag("change-editor-header-row"), numeric = true) {
            if (!draft.saving) draft.headerNumber = it
        }
        ActionRow(tr("指定した行を見出しにする"), enabled = !busy) {
            val row = draft.headerNumber.trim().toIntOrNull()
            if (!draft.saving && row != null && row != view.table.headerRow) actions.openSheet(view.table.sheet, row)
        }
        view.table.headers.forEachIndexed { column, header ->
            val original = view.layout.original.getOrElse(column) { "" }
            val label = if (original.isEmpty()) tr("列%lldの項目名", column + 1) else tr("列%lld（%@）", column + 1, original)
            FieldRow(label, header, Modifier.testTag("change-editor-header-$column")) { draft.setHeader(column, it) }
        }
        if (view.requiresLayoutConfirmation) ActionRow(tr("このシートと見出しを使う")) { draft.confirmLayout() }
    }
}

@Composable
private fun GroupLink(draft: ChangeEditorDraft, group: ChangeIssueGroup, tag: String, open: (EditorPage) -> Unit) {
    NavigationRow(Modifier.testTag(tag + group.id), onClick = { open(EditorPage.Group(group)) }) {
        Text(groupTitle(draft, group))
        CaptionText(tr("%lld行　%@", group.rows.size, ChangeReviewGroup.rangeLabel(group.rows)))
    }
}

@Composable
private fun RowLink(draft: ChangeEditorDraft, row: Int, open: (EditorPage) -> Unit) {
    val edit = draft.edit(row)
    NavigationRow(Modifier.testTag("change-editor-row-$row"), onClick = { open(EditorPage.Row(row)) }) {
        Text(tr(if (edit.excluded) "%lld行目（除外）" else "%lld行目", row))
        CaptionText(draft.view.table.summary(row, edit, draft.year))
        val count = draft.issues[row]?.size ?: 0
        if (count > 0) Text(tr("要確認%lld項目", count), style = MaterialTheme.typography.bodyMedium)
        if (row in draft.view.conflicts) InlineWarning(tr("以前の修正を選んでください。"))
    }
}

@Composable
private fun CaptionText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

internal fun problemLabel(headers: List<String>, issue: ChangeParseError): String {
    val headings = listOfNotNull(issue.column, issue.competingColumn).mapNotNull(headers::getOrNull).joinToString("・")
    // The row is already the title of the page.
    val detail = issue.copy(row = null).errorDescription
    return if (headings.isEmpty()) detail else tr("%@　%@", headings, detail)
}

private fun groupTitle(draft: ChangeEditorDraft, group: ChangeIssueGroup): String {
    val headers = draft.view.table.headers
    return when (val saved = group.saved) {
        ChangeIssueGroup.Saved.Excluded -> tr("除外した行")
        ChangeIssueGroup.Saved.Derived -> tr("曜日を補完した行")
        ChangeIssueGroup.Saved.Printed -> tr("記載の曜日を使う行")
        is ChangeIssueGroup.Saved.Field -> {
            val row = group.rows.firstOrNull()
            val header = headers.getOrNull(group.column)
            if (row == null || header == null) return tr("列")
            val shown = if (saved.value.isEmpty()) tr("空欄") else draft.view.table.displayCell(
                row, group.column, draft.edit(row), draft.year,
                dateFallback = tr("月日を確認"), displayLocale = JapaneseDateDisplay.locale,
            )
            tr("%@　%@", header, shown)
        }
        null -> issueTitle(headers, group)
    }
}

private fun issueTitle(headers: List<String>, group: ChangeIssueGroup): String = when (group.code) {
    ChangeParseError.Code.weekdayOnly ->
        if (group.printed.isEmpty()) tr("曜日の数式だけの行") else tr("「%@」だけの行", group.printed)
    ChangeParseError.Code.weekdayMismatch -> tr("曜日を日付から補完")
    ChangeParseError.Code.formulaCache -> tr("曜日の数式を確認")
    ChangeParseError.Code.year -> tr(if (group.blankField) "学年が空欄の変更" else "学年を確認")
    ChangeParseError.Code.date -> tr("月日を確認")
    ChangeParseError.Code.classes -> tr(if (group.blankField) "学科・クラスが空欄の変更" else "学科・クラスを確認")
    ChangeParseError.Code.unknownAll -> tr("「全」の対象クラスを確認")
    else -> problemLabel(headers, ChangeParseError(code = group.code, column = group.column))
}
