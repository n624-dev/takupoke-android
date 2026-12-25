package jp.n624.takupoke.android.changes

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import jp.n624.takupoke.android.shell.DisclosureGroup
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.status.StatusRow
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.changes.ChangeReviewGroup
import jp.n624.takupoke.core.changes.ChangeUnresolvedTargets
import jp.n624.takupoke.core.changes.RetainedChangeEdition
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.changes.changeDate
import jp.n624.takupoke.core.changes.changePeriod
import jp.n624.takupoke.core.changes.matches
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.ChangePresentation
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.materials.excludedChangeRows
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.status.StatusPresentation

internal data class ChangeAnalysisState(
    val library: MaterialLibraryState,
    val status: StatusPresentation,
    val operation: OperationState = OperationState(),
    /** Why the last operation on the current file failed. */
    val failureMessage: String? = null,
    /** The year typed by the user; empty uses the current school year. */
    val yearText: String = "",
    val currentSchoolYear: Int,
    /** null while [yearText] is not a usable year. */
    val defaultYear: Int?,
    val selectedClass: String = "",
)

internal class ChangeAnalysisActions(
    val analyze: () -> Unit = {},
    val openEditor: () -> Unit = {},
    val refresh: () -> Unit = {},
    val chooseFile: () -> Unit = {},
    val cancel: () -> Unit = {},
    val setYear: (String) -> Unit = {},
    val selectClass: (String) -> Unit = {},
)

@Composable
internal fun ChangeAnalysisContent(
    state: ChangeAnalysisState,
    actions: ChangeAnalysisActions,
    parts: FileCheckParts,
    names: (ScheduleChange) -> ChangePresentation,
    onBack: () -> Unit,
) {
    val source = state.library.record(MaterialKind.changes)
    val analysis = state.library.changeAnalysis
    val canRead = state.operation.idle && state.defaultYear != null && source != null
    val skipped = state.library.excludedChangeRows(state.defaultYear)
    DetailPage(tr("時間割変更"), onBack, actions = { AnalyzeButton(canRead, actions.analyze) }) {
        section(tr("状態"), "material-state-section") { StateRows(state, actions) }
        if (source?.source?.weekdayConsent?.matches(source.digest, state.defaultYear) == true) {
            section { BodyText(tr("曜日は日付から計算しています。更新後も元の行の内容が同じ場合は引き継ぎます。")) }
        }
        if (skipped.isNotEmpty()) {
            section {
                BodyText(
                    tr("%lld行を除外して読み込んでいます。更新後も元の行の内容が同じ場合は引き継ぎます。", skipped.size),
                    Modifier.testTag("change-skipped-count"),
                )
                BodyText(tr("除外した行：%@", ChangeReviewGroup.rangeLabel(skipped)), Modifier.testTag("change-skipped-rows"))
            }
        }
        if (source != null) {
            fileInformation(source.byteCount, source.lastAcquiredAt ?: source.acquiredAt, source.lastCheckedAt, source.sourceModifiedAt, parts)
        }
        section(tr("操作"), "material-actions-section") {
            parts.check(!canRead)
            if (source != null) {
                val canReview = state.operation.idle && state.defaultYear != null
                ActionRow(tr("内容を確認・修正"), Modifier.testTag("change-open-editor"), enabled = canReview, onClick = actions.openEditor)
            }
            ActionRow(tr("同じファイルを再取得"), enabled = canRead, onClick = actions.refresh)
            ActionRow(
                tr("ファイルを選び直す"),
                enabled = state.operation.idle,
                accessibilityLabel = tr("時間割変更のファイルを選び直す"),
                onClick = actions.chooseFile,
            )
        }
        if (analysis == null) {
            section { SecondaryText(tr("まだ正常な解析結果はありません。")) }
        } else {
            val current = source != null && analysis.matches(source, state.defaultYear)
            section(tr("解析結果"), "material-analysis-section") { AnalysisRows(analysis, current) }
            analysisRecords(analysis, state.selectedClass, actions.selectClass, names)
        }
    }
}

@Composable
private fun StateRows(state: ChangeAnalysisState, actions: ChangeAnalysisActions) {
    val source = state.library.record(MaterialKind.changes)
    val attempt = state.library.attempts[MaterialKind.changes.rawValue]
    var year by rememberSaveable { mutableStateOf(state.yearText) }
    FieldRow(
        tr("補完年度（自動：%@年度）", state.currentSchoolYear.toString()),
        year,
        Modifier.testTag("change-school-year"),
        numeric = true,
        enabled = !state.operation.busy,
    ) {
        year = it
        actions.setYear(it)
    }
    if (state.defaultYear == null) WarningRow(tr("西暦1900〜9998の学校年度を入力してください。"))
    if (source != null) {
        StatusRow(
            title = source.originalName,
            status = state.status.omittingRepeatedDetail(state.failureMessage ?: attempt?.userFailure),
            modifier = rowModifier.testTag("change-analysis-status"),
        )
    }
    OperationRows(state.operation, actions.cancel)
    if (state.failureMessage != null) WarningRow(state.failureMessage) else AttemptFailureRow(attempt)
    if (state.operation.lastOperationWasCancelled) SecondaryText(tr("前回の処理を中止しました。"))
    val failure = state.library.changeParseAttempt?.takeIf { source != null && it.matches(source.digest, state.defaultYear) }?.failure
    if (state.failureMessage == null && failure != null) {
        if (failure.code == ChangeParseError.Code.cancelled) SecondaryText(failure.errorDescription) else WarningRow(failure.errorDescription)
    }
}

@Composable
private fun AnalysisRows(analysis: ChangeAnalysis, current: Boolean) {
    BodyText(analysis.sourceName)
    DateRow(tr(if (analysis.isPartial) "部分解析日時" else "最終解析成功"), analysis.parsedAt)
    LabeledContent(tr("年なし日付の補完"), analysis.defaultYear?.let(JapaneseDateDisplay::schoolYear) ?: tr("指定なし"))
    if (!analysis.isPartial || analysis.records.isNotEmpty()) {
        LabeledContent(
            tr(if (analysis.isPartial) "確定済みの件数" else "件数"),
            tr("%lld件", ScheduleChange.distinctSourceRows(analysis.records).size),
        )
    }
    if (analysis.isPartial) LabeledContent(tr("確認が残る行"), tr("%lld行", analysis.pendingTargets.size))
    if (!current) WarningRow(tr("前回の解析結果です。現在のファイルを解析してください。"))
}

private fun LazyListScope.analysisRecords(
    analysis: ChangeAnalysis,
    selectedClass: String,
    selectClass: (String) -> Unit,
    names: (ScheduleChange) -> ChangePresentation,
) {
    fun visible(records: List<ScheduleChange>) =
        ScheduleChange.distinctSourceRows(records.filter { selectedClass.isEmpty() || it.displayClassName == selectedClass })

    val retained = analysis.retainedRecords.flatMap { it.records }
    val classes = ((analysis.records + retained).map { it.displayClassName } + analysis.pendingSelectableClasses).distinct().sorted()
    section { ClassFilter(classes, selectedClass, TimetableDisplayText::className, selectClass) }
    val pending = analysis.pendingTargets(if (selectedClass.isEmpty()) emptyList() else listOf(selectedClass))
    if (pending.isNotEmpty()) {
        section(tr("対象クラスの確認待ち")) { pending.forEach { PendingTarget(it) } }
    }
    val records = visible(analysis.records)
    items(records.size) { index -> SectionBlock { ChangeRecordFields(records[index], names(records[index])) } }
    analysis.retainedRecords.forEach { edition ->
        val rows = visible(edition.records)
        if (rows.isNotEmpty()) section(tr("確認待ちの範囲に残した前回結果")) { RetainedRows(edition, rows, names) }
    }
}

@Composable
private fun PendingTarget(target: ChangeUnresolvedTargets) {
    DisclosureGroup(target.summary) {
        if (target.confirmed.isNotEmpty()) LabeledContent(tr("確定済みの対象"), TimetableDisplayText.classNames(target.confirmed))
        SelectableText(target.readableOriginal)
    }
}

@Composable
private fun RetainedRows(edition: RetainedChangeEdition, rows: List<ScheduleChange>, names: (ScheduleChange) -> ChangePresentation) {
    LabeledContent(tr("資料"), edition.sourceName)
    DateRow(tr("解析日時"), edition.parsedAt)
    rows.forEach { row ->
        DisclosureGroup(tr("%@・%@", TimetableDisplayText.changeDate(row), TimetableDisplayText.changePeriod(row))) {
            ChangeRecordFields(row, names(row))
        }
    }
}
